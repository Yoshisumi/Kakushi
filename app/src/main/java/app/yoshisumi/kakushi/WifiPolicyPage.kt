package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// After process recreation, wait for a confirmed mode before reading identifiers
// or finishing the activity. A failed refresh can be retried with the draft intact.
internal val NetworkSnapshot?.wifiPolicyAllowed: Boolean?
    get() = (this as? NetworkSnapshot.Ready)?.settings?.routeSystemTraffic

// The two Root modes share a file; VPN Service has its own. Never relabel
// an open draft when a different window changes the capture mode.
internal fun NetworkSnapshot?.wifiPolicyModeChanged(vpn: Boolean?): Boolean {
    val settings = (this as? NetworkSnapshot.Ready)?.settings ?: return false
    return vpn != null && settings.routeSystemTraffic && settings.useVpn != vpn
}

// Each activity owns one in-memory draft, including pending prompts and saves.
internal class WifiPolicyEditor : ViewModel() {
    private var draft: WifiPolicyDraft? = null
    var vpn by mutableStateOf<Boolean?>(null)
        private set

    fun attach(app: Context): WifiPolicyDraft =
        draft ?: WifiPolicyDraft(viewModelScope, {
            val routing = app.networkSettings()
            check(routing.routeSystemTraffic)
            val target = vpn ?: routing.useVpn.also { vpn = it }
            app.readWifiPolicy(target)
        }) { policy ->
            val routing = app.networkSettings()
            if (!routing.routeSystemTraffic || routing.useVpn != vpn) false else {
                app.writeWifiPolicy(policy, routing.useVpn)
                true
            }
        }.also { draft = it }
}

internal class WifiEntry(val id: Int, value: String) {
    val input = TextFieldState(value)
    val value get() = input.text.toString()
}

internal class WifiPolicyDraft(
    private val scope: CoroutineScope,
    private val read: () -> WifiPolicy,
    private val write: (WifiPolicy) -> Boolean,
) {
    private var original: WifiPolicy? = null
    private var loading = false
    private var sequence = 0
    var options by mutableStateOf<WifiPolicy?>(null)
        private set
    val ssids = mutableStateListOf<WifiEntry>()
    val bssids = mutableStateListOf<WifiEntry>()
    var focus by mutableStateOf<Int?>(null)
    var readError by mutableStateOf<Int?>(null)
        private set
    var prompt by mutableStateOf<Int?>(null)
    var saving by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    var discarded by mutableStateOf(false)
        private set
    // A cancelled automatic Back must not run again just because the window rotated.
    var handledRoutingOff = false
    val editable get() = !saving && !saved && !discarded && prompt == null
    val listEnabled get() = editable && options?.enabled == true
    private fun snapshot() = options?.copy(ssids = ssids.map { it.value }, bssids = bssids.map { it.value })
    val dirty by derivedStateOf { snapshot() != original }
    val interceptBack get() = !editable || dirty

    fun load() {
        if (loading || original != null || !editable) return
        loading = true
        readError = null
        scope.launch {
            try {
                val initial = routingWrites.read(read).await()
                original = initial
                initial.ssids.forEach { ssids.add(WifiEntry(sequence++, it)) }
                initial.bssids.forEach { bssids.add(WifiEntry(sequence++, it)) }
                options = initial
            } catch (e: CancellationException) { throw e }
            catch (_: InvalidWifiPolicy) { readError = R.string.wifi_damaged }
            catch (_: Exception) { readError = R.string.net_io_error }
            finally { loading = false }
        }
    }

    fun edit(change: (WifiPolicy) -> WifiPolicy) {
        val current = options ?: return
        if (!editable) return
        val next = change(current)
        if (current.enabled || next.enabled) options = next
    }

    fun add(bssid: Boolean) {
        val list = if (bssid) bssids else ssids
        if (!listEnabled || list.size >= WIFI_LIST_LIMIT) return
        val entry = WifiEntry(sequence++, "")
        list.add(entry)
        focus = entry.id
    }

    // A newly added, invalid entry would otherwise prevent saving "off"
    // while its remove button was also disabled.
    fun canRemove(valid: Boolean) = editable && (listEnabled || !valid)

    fun requestBack(): Boolean {
        if (!editable) return false
        if (!dirty) return true
        prompt = R.string.discard_changes
        return false
    }

    fun answer(message: Int, confirm: Boolean) {
        if (prompt != message) return
        prompt = null // save() requires an editable draft.
        if (!confirm) return
        when (message) {
            R.string.discard_changes -> discarded = true
            R.string.wifi_reset_hint -> save(reset = true)
        }
    }

    fun save(reset: Boolean = false) {
        if (!editable || loading) return
        val before = original
        val next = if (reset) {
            if (before != null || readError != R.string.wifi_damaged) return
            WifiPolicy()
        } else snapshot() ?: return
        if (next == before) return
        if (!next.valid()) {
            prompt = if (next.ssids.any { !validWifiSsid(it) }) R.string.wifi_invalid_ssid
                else R.string.wifi_invalid_bssid
            return
        }
        saving = true
        scope.launch {
            try {
                // Recheck mode and the original snapshot inside the shared queue.
                // A reset may only replace a file that is still damaged.
                saved = routingWrites.submit {
                    val current = try { read() } catch (_: InvalidWifiPolicy) { null }
                    current == before && write(next)
                }.await()
                if (!saved) prompt = R.string.wifi_changed
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { prompt = R.string.net_io_error }
            finally { saving = false }
        }
    }
}

class WifiPolicyActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val editor = ViewModelProvider(this)[WifiPolicyEditor::class.java]
        val draft = editor.attach(applicationContext)
        setContent { KakushiTheme {
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) { Editor(draft, editor.vpn) }
        } }
    }

    @Composable
    private fun Editor(draft: WifiPolicyDraft, vpn: Boolean?) {
        val haptics = LocalHapticFeedback.current
        // observe() refreshes the shared snapshot on every resume.
        val network = NetworkEditor.observe()
        val changed = network.wifiPolicyModeChanged(vpn)
        val allowed = if (changed) false else network.wifiPolicyAllowed
        fun back() { if (draft.requestBack()) finish() }
        BackHandler(enabled = draft.interceptBack, onBack = ::back)
        var exiting by remember { mutableStateOf<Int?>(null) }
        val finishReady = exiting == null && (draft.saved || draft.discarded)
        LaunchedEffect(allowed, changed, draft.saving, draft.saved, draft.discarded, finishReady) {
            if (allowed == true) draft.handledRoutingOff = false
            when {
                finishReady -> {
                    if (draft.saved) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    finish()
                }
                draft.saving || draft.saved || draft.discarded -> Unit
                allowed == false && !changed && !draft.handledRoutingOff -> {
                    draft.handledRoutingOff = true
                    back()
                }
                allowed == true && draft.readError == null -> draft.load()
            }
        }

        val settings = if (allowed == true) draft.options else null
        val error = when (network) {
            NetworkSnapshot.Damaged -> R.string.net_damaged
            NetworkSnapshot.Unavailable -> R.string.net_io_error
            else -> when (allowed) {
                true -> draft.readError
                false -> R.string.wifi_changed
                null -> null
            }
        }
        val editable = draft.editable && exiting == null
        val enabled = editable && settings?.enabled == true
        Page(stringResource(R.string.wifi_title), back = ::back, actions = {
            Action(stringResource(R.string.p_save), ImageVector.vectorResource(R.drawable.wifi_save),
                settings != null && editable && draft.dirty) { draft.save() }
        }) {
            if (draft.saving || settings == null && error == null) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
            if (settings == null) {
                if (error != null) item {
                    Text(stringResource(error), Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error)
                    if (changed) return@item
                    val damaged = error == R.string.wifi_damaged
                    GroupedRows {
                        SettingRow(Icons.Rounded.Refresh, stringResource(R.string.net_retry),
                            last = !damaged, enabled = editable) {
                            haptics.step()
                            if (allowed == true) draft.load() else NetworkEditor.update(this@WifiPolicyActivity)
                        }
                        if (damaged) SettingRow(Icons.Rounded.Settings, stringResource(R.string.wifi_reset),
                            first = false, enabled = editable) {
                            haptics.step()
                            draft.prompt = R.string.wifi_reset_hint
                        }
                    }
                }
                return@Page
            }
            item {
                SettingRow(Icons.Rounded.Settings, stringResource(R.string.wifi_enabled),
                    enabled = editable, checked = settings.enabled) {
                    draft.edit { it.copy(enabled = !it.enabled) }
                }
                Spacer(Modifier.height(12.dp))
            }
            item {
                SettingRow(Icons.Rounded.Close, stringResource(R.string.wifi_disconnected),
                    last = false, enabled = enabled, checked = settings.disconnected) {
                    draft.edit { it.copy(disconnected = !it.disconnected) }
                }
            }
            item {
                SettingRow(Icons.Rounded.Check, stringResource(R.string.wifi_connected),
                    first = false, last = false, enabled = enabled, checked = settings.connected) {
                    draft.edit { it.copy(connected = !it.connected) }
                }
            }
            item {
                SettingRow(Icons.Rounded.Search, stringResource(R.string.wifi_match),
                    first = false, last = false, enabled = enabled, checked = settings.match) {
                    draft.edit { it.copy(match = !it.match) }
                }
            }
            if ((network as? NetworkSnapshot.Ready)?.settings?.useVpn == true &&
                enabled && settings.connected && settings.match) {
                item { IdentityAccess(editable) }
            }
            item {
                SettingRow(Icons.AutoMirrored.Rounded.List, stringResource(R.string.wifi_logging),
                    first = false, enabled = enabled, checked = settings.logging) {
                    draft.edit { it.copy(logging = !it.logging) }
                }
            }
            item {
                Box(Modifier.alpha(if (enabled) 1f else .6f)) {
                    Choices(listOf(stringResource(R.string.access_deny), stringResource(R.string.access_allow)),
                        if (settings.allowList) 1 else 0, enabled) { index ->
                        draft.edit { it.copy(allowList = index == 1) }
                    }
                }
                VerticalOptions(enabled && settings.connected && settings.match && settings.allowList &&
                    draft.ssids.isEmpty() && draft.bssids.isEmpty()) {
                    Text(stringResource(R.string.wifi_empty_allow), Modifier.padding(8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
            wifiList(draft, bssid = false, enabled = enabled)
            wifiList(draft, bssid = true, enabled = enabled)
        }
        (exiting ?: draft.prompt)?.let { message -> key(message) {
            val prompt = rememberDialogMotion { exiting = null }
            fun answer(confirm: Boolean) {
                if (prompt.closing || draft.prompt != message) return
                prompt.close()
                exiting = message
                draft.answer(message, confirm)
            }
            val discard = message == R.string.discard_changes
            val reset = message == R.string.wifi_reset_hint
            KakushiAlertDialog(scrollBody = true, modifier = prompt.modifier, onDismissRequest = { answer(false) },
                text = { prompt.BackPreview { answer(false); true }; Text(stringResource(message)) },
                confirmButton = {
                    TextButton(enabled = !prompt.closing && (!reset || allowed == true),
                        onClick = { answer(true) }) { Text(stringResource(android.R.string.ok)) }
                },
                dismissButton = {
                    if (discard || reset) {
                        TextButton({ answer(false) }) { Text(stringResource(android.R.string.cancel)) }
                    }
                })
        } }
    }

    @Composable
    private fun IdentityAccess(editable: Boolean) {
        var granted by remember { mutableStateOf(hasWifiPrecision()) }
        var location by remember { mutableStateOf(wifiLocationEnabled()) }
        var denied by remember { mutableStateOf(false) }
        val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            granted = hasWifiPrecision()
            denied = !granted
        }
        LifecycleResumeEffect(Unit) {
            granted = hasWifiPrecision()
            location = wifiLocationEnabled()
            onPauseOrDispose {}
        }
        SettingRow(Icons.Rounded.LocationOn, stringResource(R.string.wifi_precision),
            stringResource(if (granted && !location) R.string.wifi_location_off else R.string.wifi_identity_hint),
            first = false, last = false, enabled = editable, checked = granted && location) {
            try {
                when {
                    !granted && !denied -> request.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION,
                        android.Manifest.permission.ACCESS_FINE_LOCATION))
                    granted && !location -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    else -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)))
                }
            } catch (_: android.content.ActivityNotFoundException) {
                android.widget.Toast.makeText(this, R.string.no_settings, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}

private fun LazyListScope.wifiList(draft: WifiPolicyDraft, bssid: Boolean, enabled: Boolean) {
    val list = if (bssid) draft.bssids else draft.ssids
    item { Section(stringResource(if (bssid) R.string.wifi_bssids else R.string.wifi_ssids)) }
    items(list.toList(), key = { it.id }) { entry ->
        val haptics = LocalHapticFeedback.current
        val focus = remember { FocusRequester() }
        val valid = if (bssid) validWifiBssid(entry.value) else validWifiSsid(entry.value)
        val error = if (bssid) R.string.wifi_invalid_bssid else R.string.wifi_invalid_ssid
        if (enabled && entry.id == draft.focus) LaunchedEffect(entry) {
            draft.focus = null
            focus.requestFocus()
        }
        OutlinedTextField(state = entry.input, modifier = Modifier.animateItem().fillMaxWidth().focusRequester(focus),
            label = { Text(if (bssid) "BSSID" else "SSID") }, enabled = enabled,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            inputTransformation = InputTransformation {
                if (!draft.listEnabled || length > 128) revertAllChanges()
            },
            lineLimits = TextFieldLineLimits.SingleLine, isError = !valid,
            supportingText = if (valid) null else ({ Text(stringResource(error)) }),
            trailingIcon = {
                Action(stringResource(R.string.p_delete), Icons.Rounded.Delete, draft.canRemove(valid)) {
                    if (draft.canRemove(valid) && list.remove(entry)) haptics.step()
                }
            })
    }
    item {
        val haptics = LocalHapticFeedback.current
        TextButton(onClick = { haptics.step(); draft.add(bssid) }, modifier = Modifier.fillMaxWidth(),
            enabled = enabled && list.size < WIFI_LIST_LIMIT) {
            Icon(Icons.Rounded.Add, null)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.wifi_add))
        }
    }
}
