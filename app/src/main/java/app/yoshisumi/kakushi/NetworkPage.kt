package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.yoshisumi.kakushi.LocalConsent.LanRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

// Activity-bound UI only. Keep just the request state in the ViewModel and use
// a stable result key: TV content has no SaveableStateRegistry, and a lazy row
// may be detached while the permission sheet owns the window.
@RequiresApi(37)
internal class LanAccess(private val host: KakushiActivity) {
    private val draft = host.consent
    private var launcher: ActivityResultLauncher<String>? = null
    var allowed by mutableStateOf(host.hasLanPermission())
        private set
    val pending get() = draft.lanRequest == LanRequest.Pending
    val denied get() = draft.lanRequest == LanRequest.Denied && !allowed
    val summary get() = if (denied) R.string.local_access_denied else R.string.local_access_summary

    fun attach() {
        launcher = host.activityResultRegistry.register("lan.access", ActivityResultContracts.RequestPermission()) {
            refresh()
            draft.lanRequest = if (allowed) LanRequest.Idle else LanRequest.Denied
        }
    }

    fun detach() {
        launcher?.unregister()
        launcher = null
    }

    fun refresh() {
        allowed = host.hasLanPermission()
        if (allowed) draft.lanRequest = LanRequest.Idle
    }

    fun settings() {
        if (pending || launcher == null) return
        try {
            host.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", host.packageName, null)))
        } catch (_: RuntimeException) { host.automationMessage(R.string.no_settings) }
    }

    fun select() {
        val request = launcher ?: return
        if (pending) return
        refresh()
        if (allowed || denied) return settings()
        draft.lanRequest = LanRequest.Pending
        try { request.launch(android.Manifest.permission.ACCESS_LOCAL_NETWORK) }
        catch (_: RuntimeException) {
            draft.lanRequest = LanRequest.Denied
            host.automationMessage(R.string.no_settings)
        }
    }
}

@RequiresApi(37)
@Composable
internal fun KakushiActivity.rememberLanAccess(): LanAccess {
    val access = remember(this) { LanAccess(this) }
    DisposableEffect(access) {
        access.attach()
        onDispose { access.detach() }
    }
    LifecycleResumeEffect(access) {
        access.refresh()
        onPauseOrDispose {}
    }
    // Two visible activities in split screen may both stay RESUMED.
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(access, focused) { if (focused) access.refresh() }
    return access
}

// Both activities share one serialized writer. Finish commits even when the
// activity closes immediately after a tap; publish only committed snapshots.
internal object NetworkEditor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recovery = NetworkRecovery(routingWrites)

    fun update(context: Context, change: ((NetworkSettings) -> NetworkSettings)? = null) {
        val app = context.applicationContext
        val result = if (change == null) recovery.refresh(app::networkFile)
            else recovery.update(app::profileStore, app::networkFile, change)
        report(app, result)
    }

    fun reset(context: Context, state: Dashboard): Deferred<Unit> {
        val app = context.applicationContext
        val online = state.running
        return recovery.reset(app::profileStore, app::networkFile, online) {
            state.canEditSettings && state.running == online
        }
            .also { report(app, it) }
    }

    private fun report(app: Context, result: Deferred<Unit>) {
        scope.launch {
            try {
                result.await()
            } catch (_: Exception) {
                Toast.makeText(app, R.string.net_io_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Composable
    fun observe(reportFailure: Boolean = false): NetworkSnapshot? {
        val context = LocalContext.current
        LifecycleResumeEffect(context) {
            if (reportFailure) update(context) else recovery.refresh(context.applicationContext::networkFile)
            onPauseOrDispose {}
        }
        return recovery.snapshot.collectAsState().value
    }
}

@Composable
private fun NetworkFailure(state: Dashboard, damaged: Boolean) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var confirming by remember(damaged) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val enabled = state.canEditSettings && !busy
    Text(stringResource(if (damaged) R.string.net_damaged else R.string.net_io_error),
        Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error)
    GroupedRows {
        SettingRow(Icons.Rounded.Refresh, stringResource(R.string.net_retry), last = !damaged, enabled = !busy) {
            haptics.step()
            NetworkEditor.update(context)
        }
        if (damaged) SettingRow(Icons.Rounded.Settings, stringResource(R.string.net_reset), first = false, enabled = enabled) {
            haptics.step()
            confirming = true
        }
    }
    if (!damaged) return
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = CardGap))
    if (confirming) {
        val motion = rememberDialogMotion { confirming = false }
        KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
            title = { Text(stringResource(R.string.net_reset)) },
            text = {
                motion.BackPreview()
                Text(stringResource(R.string.net_reset_hint), Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(enabled = enabled && !motion.closing, onClick = {
                    if (state.canEditSettings && !busy && !motion.closing) {
                        haptics.step()
                        busy = true
                        val result = NetworkEditor.reset(context, state)
                        scope.launch { result.join(); busy = false }
                        motion.close()
                    }
                }) { Text(stringResource(R.string.probe_reset)) }
            },
            dismissButton = {
                TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}

@Composable
internal fun NetworkPage(state: Dashboard, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mixedPort by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(context) {
        val job = scope.launch {
            mixedPort = withContext(Dispatchers.IO) {
                runCatching { context.readOverrides().optInt("mixed-port", 0) }.getOrDefault(0)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    NetworkPage(state, mixedPort, back)
}

@Composable
internal fun NetworkPage(state: Dashboard, mixedPort: Int, back: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val activity = LocalActivity.current as? KakushiActivity ?: return
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    val haptics = LocalHapticFeedback.current
    val snapshot = NetworkEditor.observe()
    val lan = if (Build.VERSION.SDK_INT >= 37) activity.rememberLanAccess() else null
    val editable = state.canEditSettings
    var checking by remember { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf<CaptureMode?>(null) }
    fun edit(change: (NetworkSettings) -> NetworkSettings) {
        if (state.canEditSettings) NetworkEditor.update(context, change)
    }
    fun select(mode: CaptureMode, returning: Boolean = false) {
        if (checking || !state.canEditSettings) return
        if (!mode.requiresRoot) {
            edit { it.copy(captureMode = mode) }
            return
        }
        checking = true
        scope.launch {
            try {
                when (RootAccess.request(activity, openManager = !returning)) {
                    RootResult.GRANTED -> {
                        // An overlay can temporarily unbind every activity.
                        if (state.phase == "checking") withTimeoutOrNull(5000) {
                            snapshotFlow { state.phase }.first { it != "checking" }
                        }
                        if (state.canEditSettings) edit { it.copy(captureMode = mode) }
                        else messages.showSnackbar(resources.getString(R.string.no_service))
                    }
                    RootResult.MANAGER_OPENED -> pending = mode
                    RootResult.DENIED -> {
                        messages.currentSnackbarData?.dismiss()
                        scope.launch { messages.showSnackbar(resources.getString(R.string.net_root_required, mode.label)) }
                    }
                }
            } finally { checking = false }
        }
    }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit, lifecycleOwner = activity) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    // Recheck on the next resume, not while launchManager is dispatching the Intent.
    var left by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(activity) {
        val lifecycle = activity.lifecycle
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE && (pending != null || checking)) left = true
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(pending, resumed, left, editable) {
        if (resumed && left && editable) pending?.let {
            pending = null
            left = false
            select(it, returning = true)
        }
    }
    Page(stringResource(R.string.net_title), back = back, bottom = { NetworkMessage(messages) }) {
        if (snapshot !is NetworkSnapshot.Ready) {
            item {
                if (snapshot == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else NetworkFailure(state, snapshot == NetworkSnapshot.Damaged)
            }
            return@Page
        }
        val s = snapshot.settings
        val modern = Build.VERSION.SDK_INT >= 29 && !s.captureMode.requiresRoot
        val enabled = editable && s.routeSystemTraffic
        val hasPort = mixedPort in 1024..65535
        item {
            Choices(CaptureMode.entries.map { it.label }, s.captureMode.ordinal, editable && !checking && pending == null,
                reselect = s.captureMode.requiresRoot) {
                left = false
                select(CaptureMode.entries[it])
            }
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            SettingRow(Icons.Rounded.Lock, stringResource(R.string.net_tun),
                if (!s.routeSystemTraffic) stringResource(R.string.net_local_only) else null,
                enabled = editable, checked = s.routeSystemTraffic) {
                edit { it.copy(routeSystemTraffic = !it.routeSystemTraffic) }
            }
        }
        if (Build.VERSION.SDK_INT >= 37 && lan != null) item {
            PageCardGap()
            SettingRow(Icons.Rounded.Home, stringResource(R.string.local_access),
                stringResource(lan.summary), enabled = !lan.pending, checked = lan.allowed, onClick = lan::select)
        }
        item {
            VerticalOptions(s.routeSystemTraffic) {
                GroupedRows {
                    Section(stringResource(R.string.net_routing))
                    SettingRow(Icons.Rounded.Home, stringResource(R.string.net_lan),
                        last = false, enabled = enabled, checked = s.bypassLan) {
                        edit { it.copy(bypassLan = !it.bypassLan) }
                    }
                    SettingRow(Icons.Rounded.Share, stringResource(R.string.net_hijack),
                        stringResource(R.string.net_hijack_summary),
                        first = false, last = false, enabled = enabled, checked = s.dnsHijacking) {
                        edit { it.copy(dnsHijacking = !it.dnsHijacking) }
                    }
                    VerticalOptions(!s.captureMode.requiresRoot) {
                        SettingRow(Icons.AutoMirrored.Rounded.ExitToApp, stringResource(R.string.net_bypass),
                            first = false, last = false, enabled = enabled && !s.captureMode.requiresRoot, checked = s.allowBypass) {
                            edit { it.copy(allowBypass = !it.allowBypass) }
                        }
                    }
                    VerticalOptions(s.useRoot) {
                        SettingRow(Icons.Rounded.Call, stringResource(R.string.net_proxy_rcs_vowifi),
                            stringResource(R.string.net_ike_warning),
                            first = false, last = false, enabled = enabled && s.useRoot, checked = s.proxyRcsVoWifi) {
                            edit { if (it.useRoot) it.copy(proxyRcsVoWifi = !it.proxyRcsVoWifi) else it }
                        }
                    }
                    SettingRow(Icons.Rounded.Place, "IPv6", first = false, last = !modern,
                        enabled = enabled, checked = s.ipv6) { edit { it.copy(ipv6 = !it.ipv6) } }
                    VerticalOptions(modern) {
                        GroupedRows {
                            SettingRow(Icons.Rounded.Info, stringResource(R.string.net_metered),
                                first = false, last = false, enabled = enabled && modern, checked = s.metered) {
                                edit { it.copy(metered = !it.metered) }
                            }
                            SettingRow(Icons.Rounded.Settings, stringResource(R.string.net_proxy),
                                if (hasPort) "127.0.0.1:$mixedPort" else stringResource(R.string.net_port),
                                first = false, enabled = enabled && modern && hasPort,
                                checked = s.systemProxy && hasPort) {
                                edit { it.copy(systemProxy = !it.systemProxy) }
                            }
                        }
                    }
                    Section(stringResource(R.string.net_access))
                    Choices(listOf(stringResource(R.string.net_all), stringResource(R.string.net_allow),
                        stringResource(R.string.net_deny)), s.mode.ordinal, enabled) { i ->
                        edit { it.copy(mode = AccessMode.entries[i]) }
                    }
                    Spacer(Modifier.height(6.dp))
                    SettingRow(Icons.AutoMirrored.Rounded.List, stringResource(R.string.net_apps),
                        stringResource(R.string.access_counts, s.allowPackages.size, s.denyPackages.size),
                        enabled = enabled, animateSummary = true) {
                        haptics.step()
                        context.startActivity(Intent(context, AccessActivity::class.java))
                    }
                    VerticalOptions(s.mode == AccessMode.ALLOW && s.packages.isEmpty()) {
                        Text(stringResource(R.string.net_empty_allow), Modifier.padding(8.dp),
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun NetworkMessage(messages: SnackbarHostState) {
    // These are plain permission/error messages with no action.
    val message = messages.currentSnackbarData
    val accessibility = LocalAccessibilityManager.current
    var lastText by remember { mutableStateOf("") }
    LaunchedEffect(message) {
        if (message != null) {
            lastText = message.visuals.message
            delay(accessibility?.calculateRecommendedTimeoutMillis(4000, containsText = true) ?: 4000)
            message.dismiss()
        }
    }
    BottomBarMotion(message != null) {
        Snackbar(Modifier.padding(vertical = 8.dp).semantics {
            liveRegion = LiveRegionMode.Polite
            dismiss { message?.dismiss(); true }
        }) { Text(message?.visuals?.message ?: lastText) }
    }
}
