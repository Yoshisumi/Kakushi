package app.yoshisumi.kakushi

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

private const val ACCESS = "network/access"
private const val ALLOW = "network/allow"
private const val DENY = "network/deny"
private const val SORT = "network/sort"

@Composable
internal fun HomeActivity.TvNetworkSettings(nav: TvNavigation) {
    val snapshot = NetworkEditor.observe()
    val page = nav.settingsPage
    key(page) {
        when {
            snapshot == null -> TvLoading()
            snapshot !is NetworkSnapshot.Ready -> TvNetworkFailure(nav, snapshot == NetworkSnapshot.Damaged)
            page == "network" -> TvRouting(nav, snapshot.settings)
            !snapshot.settings.routeSystemTraffic -> TvList(nav, listOf(
                TvItem("local", getString(R.string.net_tun), getString(R.string.net_local_only), locked = true)
            ), rememberPosition = false)
            page == ACCESS -> TvAccessModes(nav, snapshot.settings)
            page == SORT -> TvAccessSort(nav, snapshot.settings)
            page == ALLOW || page == DENY ->
                TvAccessList(nav, snapshot.settings, if (page == ALLOW) AccessMode.ALLOW else AccessMode.DENY)
            else -> TvRouting(nav, snapshot.settings)
        }
    }
}

internal fun NetworkSettings.tvPortIssue(overrides: JSONObject): Int? = when {
    !routeSystemTraffic && listOf("mixed-port", "port", "socks-port").none {
        overrides.optInt(it) in 1024..65535
    } -> R.string.net_local_only
    useVpn && systemProxy && overrides.optInt("mixed-port") !in 1024..65535 -> R.string.net_port
    else -> null
}

internal fun NetworkSettings.tvEmptyAccess(own: Int, uid: (String) -> Int?) =
    routeSystemTraffic && mode == AccessMode.ALLOW &&
        allowPackages.none { name -> uid(name)?.let { it >= 0 && it != own } == true }

internal fun Context.tvEditWarning(message: Int) {
    Handler(Looper.getMainLooper()).post { automationMessage(message) }
}

private fun HomeActivity.editNetwork(change: (NetworkSettings) -> NetworkSettings) {
    if (!state.canEditSettings || lifecycle.currentState != Lifecycle.State.RESUMED || isFinishing) return
    val app = applicationContext
    NetworkEditor.update(app) { previous ->
        val next = change(previous)
        val routing = next.routeSystemTraffic != previous.routeSystemTraffic
        val access = routing || next.mode != previous.mode || next.allowPackages != previous.allowPackages
        val issue = when {
            access && next.tvEmptyAccess(Process.myUid()) {
                try { app.packageManager.getPackageUid(it, 0) }
                catch (_: PackageManager.NameNotFoundException) { null }
            } -> R.string.net_empty_allow
            routing || next.useVpn && !previous.useVpn -> try { next.tvPortIssue(app.readOverrides()) }
                catch (_: Exception) { R.string.ov_error }
            else -> null
        }
        if (issue != null) {
            app.tvEditWarning(issue)
            previous
        } else next
    }
}

// A paired controller can turn routing off while the local app list is open.
private fun HomeActivity.editRouting(change: (NetworkSettings) -> NetworkSettings) =
    editNetwork { if (it.routeSystemTraffic) change(it) else it }

private fun HomeActivity.canConfirmNetwork(nav: TvNavigation, request: Int) =
    nav.request == request && !nav.inRail && !isFinishing && state.canEditSettings &&
        lifecycle.currentState == Lifecycle.State.RESUMED && state.notice == null && DeviceHost.gate.approval.value == null

@Composable
private fun HomeActivity.TvNetworkFailure(nav: TvNavigation, damaged: Boolean) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val enabled = state.canEditSettings && !busy
    val request = nav.request
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    var confirm by remember(damaged, enabled, request, state.notice, resumed, state.sessionId) { mutableStateOf(false) }
    val rows = mutableListOf(TvItem("retry", getString(R.string.net_retry),
        getString(if (damaged) R.string.net_damaged else R.string.net_io_error), available = !busy) {
        NetworkEditor.update(this)
    })
    if (damaged) rows += TvItem("reset", getString(R.string.net_reset), available = enabled) { confirm = true }
    TvList(nav, rows, rememberPosition = false)
    if (confirm) TvConfirm(getString(R.string.net_reset_hint), getString(R.string.probe_reset)) { accepted ->
        confirm = false
        if (accepted && !busy && canConfirmNetwork(nav, request)) {
            busy = true
            val result = NetworkEditor.reset(this, state)
            scope.launch { result.join(); busy = false }
        }
    }
}

@Composable
private fun HomeActivity.TvRouting(nav: TvNavigation, s: NetworkSettings) {
    val scope = rememberCoroutineScope()
    val resumed = lifecycle.currentStateAsState()
    val request = nav.request
    val info by rememberUpdatedState(rememberTvInfo(request))
    var checking by remember { mutableStateOf<CaptureMode?>(null) }
    val enabled = state.canEditSettings && checking == null
    val rows = mutableListOf<TvItem>()
    for (mode in CaptureMode.entries) {
        rows += TvItem("capture:$mode", mode.label, if (checking == mode) getString(R.string.checking) else null,
            selected = s.captureMode == mode, available = enabled) {
            if (!state.canEditSettings || checking != null) return@TvItem
            if (!mode.requiresRoot) {
                if (s.captureMode != mode) editNetwork { it.copy(captureMode = mode) }
                return@TvItem
            }
            checking = mode
            scope.launch {
                try {
                    // A third-party manager's launcher may require touch. Only
                    // request su here; reselecting a Root mode checks it again.
                    val granted = RootAccess.request(this@TvRouting, openManager = false) == RootResult.GRANTED
                    // A permission overlay can pause us and unbind the service.
                    withTimeoutOrNull(5_000) {
                        snapshotFlow { resumed.value == Lifecycle.State.RESUMED && state.phase != "checking" }
                            .first { it }
                    }
                    if (nav.request != request || lifecycle.currentState != Lifecycle.State.RESUMED ||
                        isFinishing || state.notice != null || DeviceHost.gate.approval.value != null) return@launch
                    when {
                        !granted -> info(getString(R.string.net_root_required, mode.label))
                        !state.canEditSettings -> state.error = R.string.no_service
                        else -> editNetwork { if (it.captureMode == s.captureMode) it.copy(captureMode = mode) else it }
                    }
                } finally { checking = null }
            }
        }
    }
    rows += TvItem("route", getString(R.string.net_tun),
        if (s.routeSystemTraffic) null else getString(R.string.net_local_only),
        selected = s.routeSystemTraffic, available = enabled) {
        editNetwork { it.copy(routeSystemTraffic = !s.routeSystemTraffic) }
    }
    if (Build.VERSION.SDK_INT >= 37) {
        var allowed by remember { mutableStateOf(hasLanPermission()) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            allowed = hasLanPermission()
        }
        LifecycleResumeEffect(Unit) {
            allowed = hasLanPermission()
            onPauseOrDispose {}
        }
        rows += TvItem("lan-permission", getString(R.string.local_access), getString(R.string.local_access_summary),
            selected = allowed, available = checking == null) {
            try {
                if (hasLanPermission()) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)))
                else permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            } catch (_: RuntimeException) { state.error = R.string.no_settings }
        }
    }
    if (s.routeSystemTraffic) {
        rows += TvItem("lan", getString(R.string.net_lan), selected = s.bypassLan, available = enabled) {
            editRouting { it.copy(bypassLan = !s.bypassLan) }
        }
        rows += TvItem("dns", getString(R.string.net_hijack), getString(R.string.net_hijack_summary),
            selected = s.dnsHijacking, available = enabled) {
            editRouting { it.copy(dnsHijacking = !s.dnsHijacking) }
        }
        if (s.useVpn) rows += TvItem("bypass", getString(R.string.net_bypass),
            selected = s.allowBypass, available = enabled) {
            editRouting { if (it.useVpn) it.copy(allowBypass = !s.allowBypass) else it }
        }
        if (s.useRoot) rows += TvItem("proxy-rcs-vowifi", getString(R.string.net_proxy_rcs_vowifi),
            getString(R.string.net_ike_warning),
            selected = s.proxyRcsVoWifi, available = enabled) {
            editRouting { if (it.useRoot) it.copy(proxyRcsVoWifi = !s.proxyRcsVoWifi) else it }
        }
        rows += TvItem("ipv6", getString(R.string.ov_ipv6), selected = s.ipv6, available = enabled) {
            editRouting { it.copy(ipv6 = !s.ipv6) }
        }
        if (s.useVpn && Build.VERSION.SDK_INT >= 29) {
            rows += TvItem("metered", getString(R.string.net_metered), selected = s.metered, available = enabled) {
                editRouting { if (it.useVpn) it.copy(metered = !s.metered) else it }
            }
            val app = applicationContext
            LifecycleResumeEffect(app) {
                overrideQueue.refresh(app::readOverrides)
                onPauseOrDispose {}
            }
            val overrides by overrideQueue.state.collectAsStateWithLifecycle()
            val port = overrides.values?.optInt("mixed-port")?.takeIf { overrides.issue == null && it in 1024..65535 }
            rows += TvItem("proxy", getString(R.string.net_proxy),
                if (port == null) getString(R.string.net_port) else "127.0.0.1:$port",
                selected = s.systemProxy && port != null, available = enabled, locked = port == null) {
                editRouting {
                    if (it.useVpn && port != null && runCatching { app.readOverrides().optInt("mixed-port") }.getOrNull() == port)
                        it.copy(systemProxy = !s.systemProxy) else it
                }
            }
        }
        val mode = getString(s.mode.tvModeLabel())
        val summary = if (s.mode == AccessMode.ALLOW && s.packages.isEmpty()) getString(R.string.net_empty_allow)
            else getString(R.string.access_counts, s.allowPackages.size, s.denyPackages.size)
        rows += TvItem(ACCESS, getString(R.string.net_access), "$mode · $summary", available = enabled) {
            if (state.canEditSettings) nav.settingsOpen(ACCESS)
        }
    }
    TvList(nav, rows, animateChanges = true)
}

private fun AccessMode.tvModeLabel() = when (this) {
    AccessMode.ALL -> R.string.net_all
    AccessMode.ALLOW -> R.string.net_allow
    AccessMode.DENY -> R.string.net_deny
}

private fun AccessSort.tvSortLabel() = when (this) {
    AccessSort.NAME -> R.string.net_name
    AccessSort.PACKAGE -> R.string.net_package
    AccessSort.INSTALLED -> R.string.net_installed
    AccessSort.UPDATED -> R.string.net_updated
}

@Composable
private fun HomeActivity.TvAccessModes(nav: TvNavigation, s: NetworkSettings) {
    val enabled = state.canEditSettings
    val rows = AccessMode.entries.mapTo(mutableListOf()) { mode ->
        val warning = mode == AccessMode.ALLOW && s.allowPackages.isEmpty()
        TvItem("mode:$mode", getString(mode.tvModeLabel()), if (warning) getString(R.string.net_empty_allow) else null,
            selected = s.mode == mode, available = enabled) {
            if (s.mode != mode) editRouting { it.copy(mode = mode) }
        }
    }
    // Editing an inactive list must never activate it.
    rows += TvItem(ALLOW, getString(R.string.access_allow), getString(R.string.net_count, s.allowPackages.size),
        available = enabled) { if (state.canEditSettings) nav.settingsOpen(ALLOW) }
    rows += TvItem(DENY, getString(R.string.access_deny), getString(R.string.net_count, s.denyPackages.size),
        available = enabled) { if (state.canEditSettings) nav.settingsOpen(DENY) }
    rows += TvItem(SORT, getString(R.string.net_sort), getString(s.sort.tvSortLabel()),
        available = enabled) { if (state.canEditSettings) nav.settingsOpen(SORT) }
    TvList(nav, rows) {
        Text(getString(R.string.net_access), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun HomeActivity.TvAccessSort(nav: TvNavigation, s: NetworkSettings) {
    val enabled = state.canEditSettings
    val rows = AccessSort.entries.mapTo(mutableListOf()) { order ->
        TvItem("sort:$order", getString(order.tvSortLabel()), selected = s.sort == order, available = enabled) {
            if (s.sort != order) editRouting { it.copy(sort = order) }
        }
    }
    rows += TvItem("reverse", getString(R.string.net_reverse), selected = s.reverse, available = enabled) {
        editRouting { it.copy(reverse = !s.reverse) }
    }
    rows += TvItem("system", getString(R.string.net_system), selected = s.showSystem, available = enabled) {
        editRouting { it.copy(showSystem = !s.showSystem) }
    }
    rows += TvItem("offline", getString(R.string.access_offline), selected = s.showOffline, available = enabled) {
        editRouting { it.copy(showOffline = !s.showOffline) }
    }
    TvList(nav, rows) {
        Text(getString(R.string.net_sort), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
    }
}

@Suppress("DEPRECATION")
private suspend fun Context.tvInstalledApps(): List<RemoteAccessApp> {
    val pm = packageManager
    val task = currentCoroutineContext()
    return pm.getInstalledPackages(PackageManager.GET_PERMISSIONS).mapNotNull { pkg ->
        task.ensureActive()
        val info = pkg.applicationInfo ?: return@mapNotNull null
        val name = info.packageName
        if (info.uid < 0 || info.uid == Process.myUid() || name == packageName) return@mapNotNull null
        val rule = AccessPackage(name, info.uid, info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            info.uid < Process.FIRST_APPLICATION_UID || pkg.requestedPermissions?.contains(Manifest.permission.INTERNET) == true)
        val label = runCatching { info.loadLabel(pm).toString().lineSequence().first().trim() }.getOrNull()
        RemoteAccessApp(rule, label?.takeIf { it.isNotBlank() } ?: name, pkg.firstInstallTime, pkg.lastUpdateTime)
    }
}

internal fun List<RemoteAccessApp>.tvAccessOrder(
    sort: AccessSort, reverse: Boolean, showSystem: Boolean, showOffline: Boolean,
): List<RemoteAccessApp> {
    val order = when (sort) {
        AccessSort.NAME -> compareBy<RemoteAccessApp> { it.sortLabel }
        AccessSort.PACKAGE -> compareBy<RemoteAccessApp> { it.rule.name }
        AccessSort.INSTALLED -> compareBy<RemoteAccessApp> { it.installed }
        AccessSort.UPDATED -> compareBy<RemoteAccessApp> { it.updated }
    }.thenBy { it.rule.name }
    return filter { it.rule.visible(showSystem, showOffline) }.sortedWith(if (reverse) order.reversed() else order)
}

@Composable
private fun HomeActivity.TvAccessList(nav: TvNavigation, s: NetworkSettings, target: AccessMode) {
    val scope = rememberCoroutineScope()
    var retry by remember { mutableIntStateOf(0) }
    var apps by remember { mutableStateOf<List<RemoteAccessApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var onlySelected by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    LifecycleResumeEffect(retry) {
        apps = null
        failed = false
        val job = scope.launch {
            try {
                apps = withContext(Dispatchers.IO) { applicationContext.tvInstalledApps() }
            } catch (_: RuntimeException) {
                ensureActive()
                failed = true
            }
        }
        onPauseOrDispose { job.cancel(); apps = null }
    }
    val all = apps
    if (all == null) {
        if (failed) TvList(nav, listOf(TvItem("retry", getString(R.string.net_retry),
            getString(R.string.net_io_error)) { retry++ }), rememberPosition = false)
        else TvLoading()
        return
    }
    val saved = s.listFor(target)
    val index = remember(all) { AccessIndex(all.map { it.rule }) }
    val selected = remember(index, saved) { index.expand(saved) }
    val ordered = remember(all, s.sort, s.reverse, s.showSystem, s.showOffline) {
        all.tvAccessOrder(s.sort, s.reverse, s.showSystem, s.showOffline)
    }
    val filter = selected.takeIf { onlySelected }
    val visible = remember(ordered, filter) { if (filter == null) ordered else ordered.filter { it.rule.name in filter } }
    val enabled = state.canEditSettings
    val title = getString(if (target == AccessMode.ALLOW) R.string.access_allow else R.string.access_deny)
    val active = getString(R.string.access_active, getString(s.mode.tvModeLabel()))
    val warning = target == AccessMode.ALLOW && s.mode == target && selected.isEmpty()
    fun edit(change: (Set<String>) -> Set<String>) {
        if (apps === all && !failed) editRouting { it.editList(target, change) }
    }
    val rows = mutableListOf(TvItem("selected", getString(R.string.net_count, selected.size),
        if (warning) getString(R.string.net_empty_allow) else null, selected = onlySelected) {
        onlySelected = !onlySelected
    })
    rows += TvItem("manage", getString(R.string.net_manage), selected = manage, available = enabled) {
        manage = !manage
    }
    if (manage) {
        val shown = remember(visible) { visible.map { it.rule.name } }
        val empty = shown.isEmpty()
        rows += TvItem("suggest", getString(R.string.access_suggest), available = enabled, locked = empty) {
            edit { index.addSuggestions(target, shown, it) }
        }
        for ((action, label) in listOf(AccessBatch.SELECT to R.string.net_choose_all,
            AccessBatch.REMOVE to R.string.net_choose_none, AccessBatch.INVERT to R.string.net_invert)) {
            rows += TvItem("batch:$action", getString(label), available = enabled, locked = empty) {
                edit { if (action == AccessBatch.INVERT && it != saved) it else index.batch(it, shown, action) }
            }
        }
        val request = nav.request
        var clear by remember(saved, enabled, request, state.notice, state.sessionId) { mutableStateOf(false) }
        rows += TvItem("clear", getString(R.string.net_clear_all), available = enabled, locked = saved.isEmpty()) {
            clear = true
        }
        if (clear) {
            val message = remember(saved, title) { "$title · −${saved.size}\n" + saved.sorted().joinToString("\n") { "− $it" } }
            TvConfirm(message, getString(R.string.net_clear_all)) { yes ->
                clear = false
                if (yes && canConfirmNetwork(nav, request)) edit { current ->
                    if (current == saved) emptySet() else current
                }
            }
        }
    }
    if (visible.isEmpty()) rows += TvItem("empty", getString(R.string.net_no_match), locked = true)
    for (app in visible) {
        val name = app.rule.name
        rows += TvItem("app:$name", app.label, name, selected = name in selected, available = enabled) {
            val action = if (name in selected) AccessBatch.REMOVE else AccessBatch.SELECT
            edit { index.batch(it, listOf(name), action) }
        }
    }
    // Deselecting the focused app can remove the entire UID group. Start
    // from the saved row's successor instead of leaving the column unfocused.
    key(if (onlySelected) visible.size else null) {
        TvList(nav, rows, preferSelection = false) {
            Text("$title · $active", Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
        }
    }
}
