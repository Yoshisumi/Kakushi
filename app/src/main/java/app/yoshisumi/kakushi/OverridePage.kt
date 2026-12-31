@file:OptIn(ExperimentalMaterial3Api::class)

package app.yoshisumi.kakushi

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class OverrideKind { Toggle, Select, Port, List, Map, Country, Yaml, Reset }
private typealias Kind = OverrideKind
private typealias Field = OverrideField

internal data class OverrideField(
    val path: String,
    val label: Int,
    val kind: OverrideKind = Kind.Toggle,
    val options: List<Any> = emptyList(),
    val protocol: String = "",
) {
    val values: List<Any?> = when (kind) {
        Kind.Toggle -> listOf(null, true, false)
        Kind.Select -> listOf(null) + options
        else -> emptyList()
    }

    @Composable
    fun title() = if (protocol.isEmpty()) stringResource(label) else stringResource(label, protocol)

    @Composable
    fun summary(value: Any?): String = when {
        kind == Kind.Reset -> stringResource(R.string.ov_reset_hint)
        kind == Kind.Port -> if (value == null) stringResource(R.string.ov_off) else "127.0.0.1:$value"
        path == "log-level" && value == null -> "info"
        path == "log-level" && value == "silent" -> stringResource(R.string.ov_silent)
        value == null -> stringResource(R.string.ov_inherit)
        path == "dns.enable" -> stringResource(if (value == true) R.string.ov_force else R.string.ov_builtin)
        value == true -> stringResource(R.string.ov_on)
        value == false -> stringResource(R.string.ov_off)
        value is JSONArray -> stringResource(R.string.ov_count, value.length())
        value is JSONObject -> stringResource(R.string.ov_count, value.length())
        kind == Kind.Yaml -> stringResource(R.string.ov_custom)
        value == "rule" -> stringResource(R.string.rule)
        value == "global" -> stringResource(R.string.global)
        value == "direct" -> stringResource(R.string.direct)
        value == "off" -> stringResource(R.string.ov_off)
        else -> value.toString()
    }
}

private val repairField = Field("repair", R.string.ov_reset, Kind.Reset)
internal val overrideSections: List<Pair<Int, List<OverrideField>>> = listOf(
    R.string.ov_general to listOf(
        Field("mode", R.string.ov_mode, Kind.Select, listOf("rule", "global", "direct")),
        Field("log-level", R.string.ov_log, Kind.Select, listOf("error", "warning", "debug", "silent")),
        Field("ipv6", R.string.ov_ipv6),
        Field("unified-delay", R.string.ov_delay),
        Field("tcp-concurrent", R.string.ov_tcp),
        Field("find-process-mode", R.string.ov_process, Kind.Select, listOf("off", "strict", "always")),
        Field("hosts", R.string.ov_hosts, Kind.Map),
    ),
    R.string.ov_ports to listOf(
        Field("mixed-port", R.string.ov_mixed, Kind.Port),
        Field("port", R.string.ov_http, Kind.Port),
        Field("socks-port", R.string.ov_socks, Kind.Port),
    ),
    R.string.ov_dns to listOf(
        Field("dns.enable", R.string.ov_strategy),
        Field("dns.enhanced-mode", R.string.ov_enhanced, Kind.Select, listOf("normal", "redir-host", "fake-ip")),
        Field("dns.ipv6", R.string.ov_ipv6),
        Field("dns.prefer-h3", R.string.ov_h3),
        Field("dns.use-hosts", R.string.ov_use_hosts),
        Field("dns.use-system-hosts", R.string.ov_system_hosts),
        Field("clash-for-android.append-system-dns", R.string.ov_append),
        Field("dns.nameserver", R.string.ov_ns, Kind.List),
        Field("dns.default-nameserver", R.string.ov_default, Kind.List),
        Field("dns.nameserver-policy", R.string.ov_policy, Kind.Map),
        Field("dns.proxy-server-nameserver", R.string.ov_proxy_ns, Kind.List),
        Field("dns.proxy-server-nameserver-policy", R.string.ov_proxy_policy, Kind.Map),
        Field("dns.direct-nameserver", R.string.ov_direct_ns, Kind.List),
        Field("dns.direct-nameserver-follow-policy", R.string.ov_direct_policy),
        Field("dns.respect-rules", R.string.ov_rules),
    ),
    R.string.ov_fake to listOf(
        Field("dns.fake-ip-filter-mode", R.string.ov_filter_mode, Kind.Select, listOf("blacklist", "whitelist", "rule")),
        Field("dns.fake-ip-filter", R.string.ov_filter, Kind.List),
        Field("profile.store-fake-ip", R.string.ov_store),
    ),
    R.string.ov_fallback to listOf(
        Field("dns.fallback", R.string.ov_fallback_ns, Kind.List),
        Field("dns.fallback-filter.geoip", R.string.ov_geoip),
        Field("dns.fallback-filter.geoip-code", R.string.ov_country, Kind.Country),
        Field("dns.fallback-filter.domain", R.string.ov_domains, Kind.List),
        Field("dns.fallback-filter.ipcidr", R.string.ov_cidr, Kind.List),
        Field("dns.fallback-lazy-query", R.string.ov_lazy),
    ),
    R.string.ov_sniffer to buildList {
        add(Field("sniffer.enable", R.string.ov_sniffer))
        add(Field("sniffer.force-dns-mapping", R.string.ov_mapping))
        add(Field("sniffer.parse-pure-ip", R.string.ov_pure_ip))
        add(Field("sniffer.override-destination", R.string.ov_dest))
        for (name in listOf("HTTP", "TLS", "QUIC")) {
            add(Field("sniffer.sniff.$name.ports", R.string.ov_sniff_ports, Kind.List, protocol = name))
            add(Field("sniffer.sniff.$name.override-destination", R.string.ov_sniff_dest, protocol = name))
        }
        add(Field("sniffer.force-domain", R.string.ov_force_domain, Kind.List))
        add(Field("sniffer.skip-domain", R.string.ov_skip_domain, Kind.List))
        add(Field("sniffer.skip-src-address", R.string.ov_skip_src, Kind.List))
        add(Field("sniffer.skip-dst-address", R.string.ov_skip_dst, Kind.List))
    },
    R.string.ov_advanced to listOf(
        Field("yaml", R.string.ov_yaml, Kind.Yaml),
        Field("reset", R.string.ov_reset, Kind.Reset),
    ),
)

// Never put editor contents in saved state. A confirmed write also survives rotation.
internal class OverrideEditor : ViewModel() {
    var query by mutableStateOf<String?>(null)
    var changedOnly by mutableStateOf(false)
    var path by mutableStateOf<String?>(null)
    var resetTarget: OverrideState? = null
    var text by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableIntStateOf(0)
    var committed by mutableStateOf(false)
    var toggle: Boolean? = null

    fun dismiss() {
        path = null
        resetTarget = null
        text = ""
        error = 0
        committed = false
        toggle = null
    }

    fun commit(context: Context, field: String, value: Any?) {
        if (busy || committed || path != field) return
        busy = true
        val target = resetTarget
        val result = if (target != null) {
            overrideQueue.reset(target, context::readOverrides, context::writeOverrides)
        } else overrideQueue.submit(field, value, context::readOverrides, context::writeOverrides)
        viewModelScope.launch {
            try {
                if (result.await()) {
                    toggle = value as? Boolean
                    committed = true
                } else if (target == null) error = R.string.ov_invalid
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.ov_error
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun OverridePage(state: Dashboard, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val activity = LocalActivity.current as OverrideActivity
    val editor = remember(activity) { ViewModelProvider(activity)[OverrideEditor::class.java] }
    LifecycleResumeEffect(context) {
        overrideQueue.refresh(context::readOverrides)
        onPauseOrDispose {}
    }
    val displayed = overrideQueue.state.collectAsState().value
    val issue = displayed.issue
    val current = displayed.values
    val resources = LocalResources.current
    val query = editor.query
    val changedOnly = editor.changedOnly
    val list = rememberLazyListState()
    val results = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    val searchIndex = if (LocalNothing.current) 1 else 0
    var focusOnOpen by remember { mutableStateOf(false) }
    fun toggleSearch() {
        focusOnOpen = query == null
        editor.changedOnly = false
        editor.query = if (query == null) "" else null
        if (query == null) results.requestScrollToItem(searchIndex)
    }
    val visible = remember(current, resources, LocalConfiguration.current, query, changedOnly) {
        if (current == null) return@remember emptyList()
        val filter = OverrideFilter(current, query, changedOnly)
        overrideSections.mapNotNull { (section, fields) ->
            val heading = if (query == null) "" else resources.getString(section)
            val rows = fields.filter { field ->
                val title = when {
                    query == null -> ""
                    field.protocol.isEmpty() -> resources.getString(field.label)
                    else -> resources.getString(field.label, field.protocol)
                }
                filter.matches(field.path, heading, title)
            }
            if (rows.isEmpty()) null else section to rows
        }
    }
    BackHandler(enabled = query != null && editor.path == null) { toggleSearch() }
    Page(stringResource(R.string.nav_overrides), list = if (query == null) list else results,
        back = { if (query == null) back() else toggleSearch() }, actions = {
            if (query != null || current != null && issue == null) {
                Action(stringResource(if (query == null) R.string.ov_search else R.string.back),
                    if (query == null) Icons.Rounded.Search else Icons.Rounded.Close) {
                    haptics.step()
                    toggleSearch()
                }
            }
        }) {
        if (query == null) item(key = "core") { Column { CoreSettings(state) } }
        if (issue != null) {
            item(key = "error") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.ov_error), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                    Action(stringResource(R.string.inspect_refresh), Icons.Rounded.Refresh) {
                        haptics.step()
                        overrideQueue.refresh(context::readOverrides)
                    }
                }
            }
            if (issue == OverrideIssue.CORRUPT) item(key = "repair") {
                SettingRow(Icons.Rounded.Refresh, repairField.title(), stringResource(R.string.ov_reset_hint)) {
                    editor.resetTarget = displayed
                    editor.path = repairField.path
                }
            }
            return@Page
        }
        if (current == null) {
            item {
                if (query == null) PageCardGap()
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            return@Page
        }
        if (query != null) item(key = "query") {
            val focus = remember { FocusRequester() }
            Column(Modifier.animateItem()) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    InspectSearch(query, Modifier.focusRequester(focus)) {
                        editor.query = it
                        results.requestScrollToItem(searchIndex)
                    }
                }
                FilterChip(changedOnly, {
                    haptics.toggle(!changedOnly)
                    editor.changedOnly = !changedOnly
                    results.requestScrollToItem(searchIndex)
                }, { Text(stringResource(R.string.ov_changed_only)) },
                    leadingIcon = if (!changedOnly) null else {
                        { Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
                    })
            }
            LaunchedEffect(focusOnOpen) {
                if (focusOnOpen) {
                    focusOnOpen = false
                    focus.requestFocus()
                }
            }
        }
        if (visible.isEmpty()) item { SectionNote(stringResource(R.string.inspect_empty)) }
        for ((section, rows) in visible) {
            item(key = section, contentType = "section") { Section(stringResource(section)) }
            rows.forEachIndexed { index, field ->
                item(key = field.path, contentType = "field") {
                    val icon = when (field.kind) {
                        Kind.Toggle -> Icons.Rounded.Settings
                        Kind.Reset -> Icons.Rounded.Refresh
                        Kind.Select -> Icons.Rounded.Menu
                        else -> Icons.Rounded.Edit
                    }
                    Box(Modifier.animateItem()) {
                        SettingRow(icon, field.title(), field.summary(current.overrideValue(field.path)),
                            first = index == 0, last = index == rows.lastIndex,
                            enabled = field.kind != Kind.Reset || current.length() > 0,
                        ) {
                            if (field.kind == Kind.Reset) editor.resetTarget = displayed
                            else editor.text = overrideText(current.overrideValue(field.path))
                            editor.path = field.path
                        }
                    }
                }
            }
        }
    }
    val field = editor.path?.let { path -> if (path == repairField.path) repairField else overrideSections.firstNotNullOfOrNull { (_, fields) ->
        fields.find { it.path == path }
    } }
    if (field != null && (current != null || field == repairField)) {
        OverrideDialog(field, displayed, editor)
    }
}

private fun Field.parse(text: String): Any? {
    val input = text.trim()
    if (input.isEmpty()) return null
    require(input.encodeToByteArray().size <= 32768)
    val lines = input.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return when (kind) {
        Kind.Port -> requireNotNull(overridePort(input, emptySet())).takeUnless { it == 0 }
        Kind.Country -> input.also { require(it.matches(Regex("[a-zA-Z]{2}"))) }.uppercase()
        Kind.List -> {
            if (input == "[]") {
                require(path != "dns.nameserver" && path != "dns.default-nameserver" && protocol.isEmpty())
                JSONArray()
            } else {
                if (protocol.isNotEmpty()) require(lines.all(::validSniffPort))
                JSONArray(lines)
            }
        }
        Kind.Map -> overrideMapping(lines)
        Kind.Yaml -> input.also { require(validOverrideHeader(it)) }
        else -> null
    }
}

@Composable
private fun OverrideDialog(field: Field, displayed: OverrideState, editor: OverrideEditor) {
    val context = LocalContext.current
    val motion = rememberDraftMotion(editor::dismiss)
    val haptics = LocalHapticFeedback.current
    val original = displayed.values?.overrideValue(field.path)
    val busy = editor.busy || editor.committed
    val error = editor.error
    val choice = field.values.isNotEmpty()
    val single = field.kind == Kind.Port || field.kind == Kind.Country
    val reset = field.kind == Kind.Reset
    val stale = reset && editor.resetTarget !== displayed
    LaunchedEffect(stale, busy, error) {
        if (stale && !busy && error == 0) motion.close()
    }
    fun commit(value: Any?) {
        if (busy || motion.closing) return
        editor.commit(context.applicationContext, field.path, value)
    }
    LaunchedEffect(editor.committed) {
        if (editor.committed) {
            editor.toggle?.let { haptics.toggle(it) } ?: haptics.step()
            motion.close()
        }
    }
    KakushiAlertDialog(
        modifier = motion.modifier,
        onDismissRequest = { if (!busy) motion.close() },
        title = { Text(field.title()) },
        text = {
            if (!busy) motion.BackPreview()
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    reset -> Text(stringResource(R.string.ov_confirm_reset))
                    choice -> Column(Modifier.selectableGroup()) {
                        field.values.forEach { option ->
                            val selected = option == original
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput()
                                .selectable(selected, enabled = !busy, role = Role.RadioButton) {
                                    if (selected) motion.close() else commit(option)
                                }, verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected, onClick = null)
                                Text(field.summary(option), Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                    else -> {
                        val hint = when {
                            field.kind == Kind.Port -> R.string.ov_port_hint
                            field.kind == Kind.Yaml -> R.string.ov_yaml_hint
                            field.kind == Kind.Map -> R.string.ov_map_hint
                            field.kind == Kind.Country -> R.string.ov_code_hint
                            field.protocol.isNotEmpty() -> R.string.ov_range_hint
                            else -> R.string.ov_list_hint
                        }
                        Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium)
                        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                            OutlinedTextField(value = editor.text, onValueChange = { editor.text = it; editor.error = 0 },
                                modifier = Modifier.fillMaxWidth(), enabled = !busy,
                                label = { Text(field.path) }, isError = error != 0,
                                singleLine = single, minLines = if (single) 1 else 4, maxLines = if (single) 1 else 10,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                                    keyboardType = if (field.kind == Kind.Port) KeyboardType.Number else KeyboardType.Text),
                            )
                        }
                        if (original != null) TextButton(enabled = !busy, onClick = { commit(null) }) {
                            Text(stringResource(if (field.kind == Kind.Port) R.string.ov_off else R.string.ov_inherit))
                        }
                    }
                }
                if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { motion.close() }) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            if (!choice) Button(enabled = !busy && !stale, onClick = {
                try {
                    commit(field.parse(editor.text))
                } catch (_: IllegalArgumentException) {
                    editor.error = R.string.ov_invalid
                }
            }) { Text(stringResource(if (reset) R.string.ov_reset else R.string.ov_save)) }
        },
    )
}
