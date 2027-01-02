package app.yoshisumi.kakushi

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class TvCoreInput(val limit: Int, val keys: String = "1234567890") {
    Mtu(4), Port(5), Country(2, "ABCDEFGHIJKLMNOPQRSTUVWXYZ");

    // Zero is a valid port action. Only convert it to removal after validation.
    fun parse(text: String): Any? {
        if (text.length !in 1..limit || !text.all { it in keys }) return null
        return when (this) {
            Mtu -> text.toIntOrNull()?.takeIf { it in 1280..9000 }
            Port -> overridePort(text, emptySet())
            Country -> text.takeIf { it.length == limit }
        }
    }
}

internal data class TvOverrideGroup(val id: String, val label: Int, val fields: List<OverrideField>)

internal val OverrideField.tvEditable get() =
    values.isNotEmpty() || kind == OverrideKind.Port || kind == OverrideKind.Country

internal fun tvOverrideGroups(values: JSONObject, changedOnly: Boolean = false): List<TvOverrideGroup> {
    val filter = OverrideFilter(values, if (changedOnly) "" else null, changedOnly)
    return overrideSections.mapNotNull { (section, fields) ->
        // The changed-only view also accounts for text settings affected by
        // Reset. Show only entry counts and the custom YAML indicator.
        val visible = fields.filter {
            (it.tvEditable || changedOnly) && filter.matches(it.path, "", "")
        }
        if (visible.isEmpty()) null else TvOverrideGroup("core/group/${fields.first().path}", section, visible)
    }
}

// A malformed or future setting must not turn an arbitrary string into TV text.
internal fun OverrideField.tvKnownValue(value: Any?): Boolean = when (kind) {
    OverrideKind.Port -> value == null || value is Int && value in 1024..65535
    OverrideKind.Country -> value == null || value is String && TvCoreInput.Country.parse(value) != null
    OverrideKind.List -> value is JSONArray
    OverrideKind.Map -> value is JSONObject
    OverrideKind.Yaml -> value is String
    else -> value in values
}

private val controllerNames = listOf("CUBIC", "Reno", "BBR")

// Both editors submit synchronously to routingWrites, which also drives the
// existing restart reminder. Only leave a picker if it still owns the request.
internal class TvCoreEdits : ViewModel() {
    val core = CoreEditor(routingWrites)
    var busy by mutableStateOf(false)
        private set

    fun submit(
        nav: TvNavigation, state: Dashboard, error: Int, back: Boolean = true,
        reportInvalid: Boolean = back, rejection: Int = R.string.ov_invalid, action: () -> Deferred<*>,
    ) {
        if (busy || !state.canEditSettings || nav.inRail || nav.section != TvSection.Settings) return
        val request = nav.request
        busy = true
        val pending = action()
        viewModelScope.launch {
            try {
                // A false reset means its snapshot expired. The queue has
                // already published the new document or read error.
                val accepted = pending.await() != false
                if (reportInvalid && !accepted) state.error = rejection
                if (accepted && back && request == nav.request) nav.settingsBack()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state.error = error
            } finally {
                busy = false
            }
        }
    }
}

private class CoreConfirmation(val message: String, val positive: String, val apply: () -> Unit)

@Composable
internal fun HomeActivity.TvCoreSettings(nav: TvNavigation) {
    val app = applicationContext
    val dashboard = state
    val edits = remember(this) { ViewModelProvider(this)[TvCoreEdits::class.java] }
    val core = edits.core
    // Remote core edits use the same disk queue but have no local editor.
    val revision by routingWrites.changes.collectAsStateWithLifecycle()
    LifecycleResumeEffect(app, revision) {
        core.refresh(app::coreFile)
        onPauseOrDispose {}
    }
    LifecycleResumeEffect(app) {
        overrideQueue.refresh(app::readOverrides)
        onPauseOrDispose {}
    }
    val snapshot by core.snapshot.collectAsStateWithLifecycle()
    val options = snapshot?.options
    // Capture the actual instance shown when requesting a destructive reset.
    val displayed = overrideQueue.state.collectAsStateWithLifecycle().value
    val values = displayed.values?.takeIf { displayed.issue == null }
    val page = nav.settingsPage
    val writable = state.canEditSettings && !edits.busy
    val switchable = state.canSwitchKernel && !edits.busy
    val locked = state.kernelLocked
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val approval by DeviceHost.gate.approval.collectAsStateWithLifecycle()
    val active = resumed && state.notice == null && approval == null && !nav.inRail
    val request = nav.request
    var confirm by remember(request, active, writable, switchable, state.sessionId, snapshot, displayed) {
        mutableStateOf<CoreConfirmation?>(null)
    }
    fun saveCore(back: Boolean = true, change: (CoreOptions) -> CoreOptions) {
        edits.submit(nav, state, R.string.core_save_error, back) {
            core.update(app::profileStore, app::coreFile, change)
        }
    }
    fun validPorts(next: JSONObject): Boolean {
        val issue = app.networkSettings().tvPortIssue(next) ?: return true
        app.tvEditWarning(issue)
        return false
    }
    fun resetOverrides() {
        confirm = CoreConfirmation(getString(R.string.ov_confirm_reset), getString(R.string.ov_reset)) {
            edits.submit(nav, state, R.string.ov_error, back = false) {
                overrideQueue.resetChecked(displayed, app::readOverrides, app::writeOverrides, ::validPorts)
            }
        }
    }
    val groups = remember(values) { values?.let { tvOverrideGroups(it) }.orEmpty() }
    val field = groups.firstNotNullOfOrNull { group ->
        group.fields.find { page == "core/value/${it.path}" }
    }
    val rows = mutableListOf<TvItem>()
    var title = stringResource(R.string.nav_overrides)
    var preferSelection = false
    key(page) {
        when {
            snapshot == null || displayed.issue == null && values == null -> TvLoading()
            page == "core" -> {
                if (options == null) {
                    rows += TvItem("core-read", stringResource(R.string.net_retry),
                        stringResource(R.string.core_read_error), available = !edits.busy) {
                        core.refresh(app::coreFile)
                    }
                    if (snapshot?.damaged == true) {
                        rows += TvItem("core-reset", stringResource(R.string.core_reset),
                            if (locked) stringResource(R.string.kernel_disconnect) else null,
                            available = switchable, fullText = true, locked = locked) {
                            val session = state.sessionId
                            confirm = CoreConfirmation(getString(R.string.core_reset_hint, CoreOptions().kernel.displayName),
                                getString(R.string.probe_reset)) {
                                if (dashboard.canSwitchKernel) edits.submit(nav, state, R.string.core_save_error, back = false) {
                                    core.reset(app::profileStore, canReset = {
                                        dashboard.canSwitchKernel && dashboard.sessionId == session
                                    }, file = app::coreFile)
                                }
                            }
                        }
                    }
                } else {
                    val kernel = options.kernel
                    rows += TvItem("kernel", stringResource(R.string.kernel_title),
                        "${kernel.displayName} · ${kernel.displayVersion}",
                        available = switchable, fullText = true, locked = locked) {
                        if (dashboard.canSwitchKernel) nav.settingsOpen("core/kernel")
                    }
                    rows += TvItem("congestion", stringResource(R.string.core_congestion),
                        controllerNames[controllers.indexOf(options.congestion)], available = writable) {
                        nav.settingsOpen("core/congestion")
                    }
                    rows += TvItem("mtu", "MTU", options.mtu.toString(), available = writable) {
                        nav.settingsOpen("core/mtu")
                    }
                    rows += TvItem("close", stringResource(R.string.core_close_switch),
                        stringResource(if (options.closeOnSwitch) R.string.ov_on else R.string.ov_off),
                        selected = options.closeOnSwitch, available = writable) {
                        saveCore(back = false) { it.copy(closeOnSwitch = !options.closeOnSwitch) }
                    }
                    rows += TvItem("probe", stringResource(R.string.probe_title)) { nav.settingsOpen("core/probe") }
                }
                if (values == null) {
                    rows += TvItem("override-read", stringResource(R.string.inspect_refresh),
                        stringResource(R.string.ov_error), available = !edits.busy) {
                        overrideQueue.refresh(app::readOverrides)
                    }
                } else {
                    for (group in groups) {
                        rows += TvItem(group.id, stringResource(group.label)) { nav.settingsOpen(group.id) }
                    }
                    rows += TvItem("changed", stringResource(R.string.ov_changed_only)) {
                        nav.settingsOpen("core/changed")
                    }
                }
                if (values != null || displayed.issue == OverrideIssue.CORRUPT) {
                    rows += TvItem("override-reset", stringResource(R.string.ov_reset),
                        stringResource(R.string.ov_reset_hint),
                        available = writable, locked = values?.length() == 0, click = ::resetOverrides)
                }
            }
            page == "core/probe" -> TvProbeOptions(nav, writable && active)
            page == "core/kernel" && options != null -> {
                title = stringResource(R.string.kernel_title)
                preferSelection = true
                for (kernel in Kernel.entries) {
                    val selected = kernel == options.kernel
                    rows += TvItem(kernel.id, kernel.displayName, kernel.displayVersion, selected = selected,
                        available = switchable, locked = locked, fullText = true) {
                        if (active && request == nav.request && dashboard.canSwitchKernel) {
                            if (selected) nav.settingsBack()
                            else edits.submit(nav, dashboard, R.string.core_save_error, rejection = R.string.kernel_disconnect) {
                                core.switchKernel(app::profileStore, app::coreFile, kernel) { dashboard.canCommitKernel }
                            }
                        }
                    }
                }
            }
            page == "core/congestion" && options != null -> {
                title = stringResource(R.string.core_congestion)
                preferSelection = true
                controllers.forEachIndexed { index, value ->
                    val selected = options.congestion == value
                    rows += TvItem(value, controllerNames[index], selected = selected, available = writable) {
                        if (selected) nav.settingsBack() else saveCore { it.copy(congestion = value) }
                    }
                }
            }
            page == "core/mtu" && options != null -> {
                TvCoreKeypad(nav, TvCoreInput.Mtu, "MTU", options.mtu.toString(), writable) { mtu ->
                    if (mtu == options.mtu) nav.settingsBack() else saveCore { it.copy(mtu = mtu as Int) }
                }
            }
            field != null && values != null -> {
                val current = values.overrideValue(field.path)
                title = field.title()
                fun save(value: Any?) {
                    if (value == current) {
                        nav.settingsBack()
                        return
                    }
                    fun write() {
                        val removal = field.kind == OverrideKind.Port && value == null
                        edits.submit(nav, state, R.string.ov_error, reportInvalid = !removal) {
                            if (removal)
                                overrideQueue.submitChecked(field.path, null, app::readOverrides, app::writeOverrides, ::validPorts)
                            else overrideQueue.submit(field.path, value, app::readOverrides, app::writeOverrides)
                        }
                    }
                    if (field.kind == OverrideKind.Port && value != null) {
                        confirm = CoreConfirmation("${getString(field.label)} · 127.0.0.1:$value\n" +
                            getString(R.string.ov_port_hint), getString(R.string.ov_save), ::write)
                    } else write()
                }
                if (field.values.isNotEmpty()) {
                    preferSelection = true
                    field.values.forEachIndexed { index, value ->
                        rows += TvItem("${field.path}:$index", field.summary(value),
                            selected = value == current, available = writable) { save(value) }
                    }
                } else {
                    val type = if (field.kind == OverrideKind.Port) TvCoreInput.Port else TvCoreInput.Country
                    val summary = if (field.tvKnownValue(current)) field.summary(current) else stringResource(R.string.ov_invalid)
                    TvCoreKeypad(nav, type, title, summary, writable) { save(it?.takeUnless { input -> input == 0 }) }
                }
            }
            else -> {
                val changed = page == "core/changed"
                val listed = if (changed && values != null) tvOverrideGroups(values, changedOnly = true)
                    else groups.filter { it.id == page }
                if (changed) title = stringResource(R.string.ov_changed_only)
                for (group in listed) {
                    val heading = stringResource(group.label)
                    if (!changed) title = heading
                    for (item in group.fields) {
                        val current = values?.overrideValue(item.path)
                        val label = if (changed) "$heading · ${item.title()}" else item.title()
                        val detail = if (item.tvKnownValue(current)) item.summary(current) else stringResource(R.string.ov_invalid)
                        rows += TvItem(item.path, label, detail, available = writable, locked = !item.tvEditable) {
                            nav.settingsOpen("core/value/${item.path}")
                        }
                    }
                }
                if (rows.isEmpty()) rows += TvItem("back", stringResource(R.string.back), stringResource(when {
                    values == null -> R.string.ov_error
                    options == null && page in setOf("core/kernel", "core/mtu", "core/congestion") -> R.string.core_read_error
                    else -> R.string.inspect_empty
                })) { nav.settingsBack() }
            }
        }
        if (rows.isNotEmpty()) TvList(nav, rows, preferSelection,
            animateChanges = page.startsWith("core/group/") || page == "core/changed") {
            Text(title, Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
            // Keep the explanation readable at full contrast even when TV
            // Material dims a locked row. Its height moves the list with it.
            if ((page == "core" || page == "core/kernel") && options != null) {
                Text(stringResource(R.string.kernel_naive_hint), Modifier.padding(bottom = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                VerticalOptions(locked) {
                    Text(stringResource(R.string.kernel_disconnect), Modifier.padding(bottom = 8.dp),
                        color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
    confirm?.let { target ->
        if (active && writable) TvConfirm(target.message, target.positive) { accepted ->
            if (confirm === target) {
                confirm = null
                if (accepted && state.canEditSettings && nav.request == request &&
                    lifecycle.currentState == Lifecycle.State.RESUMED && !isFinishing && state.notice == null)
                    target.apply()
            }
        }
    }
}

@Composable
private fun TvCoreKeypad(
    nav: TvNavigation, input: TvCoreInput, label: String, original: String, writable: Boolean, save: (Any?) -> Unit,
) {
    var draft by remember(input, original) { mutableStateOf("") }
    val value = input.parse(draft)
    val keys = mutableListOf<TvItem>()
    val erase = TvItem("erase", "⌫  " + stringResource(R.string.p_delete), available = writable, locked = draft.isEmpty()) {
        draft = draft.dropLast(1)
    }
    for (char in input.keys) {
        if (char == '0') keys += erase
        keys += TvItem("key:$char", char.toString(), available = writable, locked = draft.length >= input.limit) {
            if (draft.length < input.limit) draft += char
        }
    }
    if (input == TvCoreInput.Country) keys += erase
    keys += TvItem("save", stringResource(R.string.ov_save), available = writable, locked = value == null) {
        if (value != null) save(value)
    }
    if (input != TvCoreInput.Mtu) {
        keys += TvItem("unset", stringResource(if (input == TvCoreInput.Port) R.string.ov_off else R.string.ov_inherit),
            available = writable, locked = draft.isNotEmpty()) { save(null) }
    }
    BoxWithConstraints {
        val width = maxWidth.value / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = if (input == TvCoreInput.Country && width >= 540f) 6 else if (width >= 270f) 3 else 2
        val headerLimit = ((maxHeight - LocalTvEnd.current) / 2 - 8.dp).coerceAtLeast(1.dp)
        val hint = when (input) {
            TvCoreInput.Mtu -> "1280–9000"
            TvCoreInput.Port -> "0 / 1024–65535"
            TvCoreInput.Country -> stringResource(R.string.ov_code_hint)
        }
        val invalid = value == null && draft.length == input.limit
        val status = if (invalid) stringResource(R.string.ov_invalid) else original
        // Show the error end first. From the top keypad row the remote can
        // page back through the entire message without losing the active key.
        val scroll = remember(invalid) { ScrollState(if (invalid) Int.MAX_VALUE else 0) }
        val reader = remember(scroll) { TvReader() }
        val scope = rememberCoroutineScope()
        DisposableEffect(reader) { onDispose { reader.cancel() } }
        Column(Modifier.onPreviewKeyEvent {
            val down = it.key == Key.DirectionDown
            if (!invalid || it.type != KeyEventType.KeyDown || !down && it.key != Key.DirectionUp ||
                nav.target(keys.map { key -> key.id }, 0) !in 0 until columns) return@onPreviewKeyEvent false
            reader.move(scope, scroll, scroll.value) { position ->
                tvReadingStep(-position, scroll.maxValue + scroll.viewportSize, scroll.viewportSize, down)
            }
        }) {
            val header = Modifier.padding(bottom = 8.dp).heightIn(max = headerLimit)
            Box(if (invalid) header.verticalScroll(scroll) else header) {
                Text("${draft.padEnd(input.limit, '_')}   $label · $hint · $status",
                    color = if (invalid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    maxLines = if (invalid) Int.MAX_VALUE else 1,
                    overflow = if (invalid) TextOverflow.Clip else TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
            }
            Box(Modifier.weight(1f)) {
                TvGrid(nav, keys, columns, preferSelection = false, rememberPosition = true)
            }
        }
    }
}

@Composable
private fun HomeActivity.TvProbeOptions(nav: TvNavigation, writable: Boolean) {
    val app = applicationContext
    val editor = rememberProbeEditor()
    val request = nav.request
    var reset by remember(request, writable) { mutableStateOf(false) }
    var savingRequest by remember { mutableStateOf<Int?>(null) }
    DisposableEffect(editor) {
        editor.show()
        onDispose { editor.dismiss() }
    }
    val loading = editor.loading
    LaunchedEffect(loading) {
        if (loading) editor.loaded(app.readProbeSettings())
    }
    LaunchedEffect(editor.committed) {
        if (editor.committed) {
            editor.dismiss()
            if (savingRequest == nav.request) nav.settingsBack() else editor.show()
        }
    }
    if (!editor.open || editor.loading || editor.committed) {
        TvLoading()
        return
    }
    fun save(next: ProbeSettings) {
        if (!state.canEditSettings || editor.saving || nav.request != request || nav.inRail ||
            lifecycle.currentState != Lifecycle.State.RESUMED || state.notice != null || isFinishing) return
        savingRequest = request
        editor.fill(next)
        editor.save(app)
    }
    val rows = mutableListOf<TvItem>()
    val enabled = writable && !editor.saving
    if (editor.failed) {
        rows += TvItem("probe-read", stringResource(R.string.net_retry), stringResource(R.string.probe_error)) {
            editor.dismiss()
            editor.show()
        }
    } else {
        for (seconds in 1..15) {
            val selected = seconds == editor.seconds
            rows += TvItem("timeout:$seconds", stringResource(R.string.probe_timeout, seconds),
                selected = selected, available = enabled) {
                if (selected) nav.settingsBack() else ProbeSettings.create(editor.url, seconds)?.let(::save)
            }
        }
    }
    rows += TvItem("probe-reset", stringResource(R.string.probe_reset), available = enabled) { reset = true }
    TvList(nav, rows) {
        Text(stringResource(R.string.probe_title), Modifier.padding(bottom = 8.dp),
            style = MaterialTheme.typography.titleMedium)
    }
    if (reset && enabled) {
        val message = stringResource(R.string.probe_title) + "\n" + stringResource(R.string.probe_url) +
            " · " + ProbeSettings.default.url + "\n" + stringResource(R.string.probe_timeout, ProbeSettings.default.seconds)
        TvConfirm(message, stringResource(R.string.probe_reset)) { accepted ->
            reset = false
            if (accepted) save(ProbeSettings.default)
        }
    }
}
