package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject

internal class RemotePrompt(
    val field: RemoteField, val previous: Any, val pkg: String? = null, val uri: Uri? = null,
    val source: RemoteGeoSource? = null,
) {
    val geo get() = uri != null || source != null
    var selected by mutableStateOf(previous)
    var clearConfirmed by mutableStateOf(false)
    var text by mutableStateOf(if (field.blind || previous === JSONObject.NULL) "" else previous.toString())
}

// Keep an open form or document request bound to exactly the snapshot that
// was displayed. This belongs to ManagementTarget's Activity and is never
// serialized. Requests stay with this model across window recreation.
internal class RemoteSettingsDraft : ViewModel() {
    var busy by mutableStateOf(false)
    var error by mutableIntStateOf(0)
    var section by mutableStateOf(RemoteSection.NETWORK)
    var choosing by mutableStateOf(false)
    var data by mutableStateOf<JSONObject?>(null)
    var restart by mutableStateOf(false)
    var prompt by mutableStateOf<RemotePrompt?>(null)
    var picker by mutableStateOf<RemoteField?>(null)
    var geoField by mutableStateOf<RemoteField?>(null)
    var allow by mutableStateOf(true)
    var offset by mutableIntStateOf(0)
    var search by mutableStateOf("")

    fun documentResult(uri: Uri?) {
        val target = picker ?: return
        picker = null
        if (uri?.scheme != "content" || section != RemoteSection.GEO || target.kind != RemoteKind.GEO ||
            prompt != null || geoField != null || choosing) return
        val values = data?.getJSONObject("values") ?: return
        prompt = RemotePrompt(target, values.getString("profile"), uri = uri)
    }
}

private class GeoSourceFailure : Exception()

@Composable
private fun GeoSourcePicker(field: RemoteField, dismiss: () -> Unit, choose: (RemoteGeoSource?) -> Unit) {
    val context = LocalContext.current.applicationContext
    val motion = rememberDraftMotion(dismiss)
    var loading by remember { mutableStateOf(true) }
    var source by remember { mutableStateOf<RemoteGeoSource?>(null) }
    var error by remember { mutableIntStateOf(0) }
    LaunchedEffect(field) {
        try {
            source = withContext(Dispatchers.IO) { RemoteGeoSource.selected(context.profileStore(), field.key) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = R.string.geo_error
        } finally { loading = false }
    }
    FormDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
        title = { Text(geoTitle(field.key)) },
        text = {
            motion.BackPreview()
            GroupedRows {
                val local = source
                val summary = when {
                    loading -> stringResource(R.string.loading)
                    error != 0 -> stringResource(error)
                    local == null -> stringResource(R.string.geo_no_manual)
                    else -> "${local.label} · ${Formatter.formatShortFileSize(context, local.metadata.bytes)}"
                }
                SettingRow(Icons.Rounded.Share, stringResource(R.string.rs_geo_source), summary,
                    enabled = local != null && !motion.closing, last = false) {
                    if (local != null) motion.close { choose(local) }
                }
                SettingRow(Icons.Rounded.Add, stringResource(R.string.p_local), first = false,
                    enabled = !motion.closing) { motion.close { choose(null) } }
            }
        },
        confirmButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun RemoteField.title() = when {
    kind == RemoteKind.GEO -> geoTitle(key)
    protocol.isNotEmpty() -> stringResource(label, protocol)
    else -> stringResource(label)
}

@Composable
private fun RemoteField.describe(value: Any): String {
    if (kind == RemoteKind.GEO) {
        if (value !is JSONObject) return stringResource(R.string.geo_missing)
        return geoSummary(value.getLong("size"), value.getLong("time"), value.opt("cached") == true,
            value.opt("global") == true)
    }
    if (value === JSONObject.NULL) return when {
        kind == RemoteKind.PORT -> stringResource(R.string.ov_off)
        key == "log-level" -> "info"
        else -> stringResource(R.string.ov_inherit)
    }
    if (kind == RemoteKind.RULES) return stringResource(R.string.ov_count, value as Int)
    if (blind) return stringResource(if (value == true) R.string.ov_custom else R.string.ov_off)
    if (kind == RemoteKind.PORT) return "127.0.0.1:$value"
    if (key == "nodeColumns") return stringResource(nodeColumnsTitle(value.toString().toInt()))
    if (key == "dns.enable") return stringResource(if (value == true) R.string.ov_force else R.string.ov_builtin)
    val id = when (value) {
        true -> R.string.ov_on
        false, "off" -> R.string.ov_off
        "rule" -> R.string.rule
        "global" -> R.string.global
        "direct" -> R.string.direct
        "silent" -> R.string.ov_silent
        "ALL" -> R.string.net_all
        "ALLOW" -> R.string.net_allow
        "DENY" -> R.string.net_deny
        "NAME" -> R.string.net_name
        "PACKAGE" -> R.string.net_package
        "INSTALLED" -> R.string.net_installed
        "UPDATED" -> R.string.net_updated
        "system" -> R.string.system
        "light" -> R.string.light
        "dark" -> R.string.dark
        "original" -> R.string.inspect_original
        "name" -> R.string.inspect_name
        "delay" -> R.string.inspect_delay
        else -> return value.toString()
    }
    return stringResource(id)
}

@Composable
private fun RemoteSectionPicker(current: RemoteSection, dismiss: () -> Unit, choose: (RemoteSection) -> Unit) {
    val motion = rememberDraftMotion(dismiss)
    FormDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
        title = { Text(stringResource(R.string.settings)) },
        text = {
            motion.BackPreview()
            Column {
                for (section in RemoteSection.entries) {
                    SettingsRadioOption(stringResource(section.title), section == current) { motion.close { choose(section) } }
                }
            }
        },
        confirmButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun EditRemoteSetting(
    device: String, section: RemoteSection, prompt: RemotePrompt, dismiss: () -> Unit, save: (Any) -> Unit,
) {
    val motion = rememberDraftMotion(dismiss)
    val field = prompt.field
    val previous = prompt.previous
    val options = remember(prompt) {
        buildList<Any> {
            if (field.kind == RemoteKind.CHOICE || field.kind == RemoteKind.FLAG) {
                if (section.isOverride) add(JSONObject.NULL)
                if (field.kind == RemoteKind.FLAG) addAll(listOf(true, false)) else addAll(field.choices)
            }
        }
    }
    var selected by prompt::selected
    var clearConfirmed by prompt::clearConfirmed
    var text by prompt::text
    val proposed = when {
        prompt.pkg != null -> prompt.pkg
        prompt.geo -> JSONObject.NULL
        options.isNotEmpty() -> selected
        section.isOverride && (text.isBlank() || field.kind == RemoteKind.PORT && text == "0") -> JSONObject.NULL
        field.kind == RemoteKind.PORT || field.kind == RemoteKind.NUMBER -> text.toIntOrNull()
        else -> text
    }
    val clearing = field.blind && text.isBlank()
    val hasEntries = previous == true || previous is Int && previous > 0
    val draft = text
    val choice = selected
    val valid = remember(proposed, clearing, clearConfirmed, draft) {
        when {
            prompt.geo || prompt.pkg != null -> true
            clearing -> hasEntries && clearConfirmed && text.isEmpty()
            proposed == null || proposed == previous -> false
            proposed === JSONObject.NULL -> section.isOverride
            else -> runCatching { field.parseRemote(proposed) }.isSuccess
        }
    }
    FormDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
        title = { Text(field.title()) },
        text = {
            motion.BackPreview()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(device, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                when {
                    prompt.geo -> {
                        Text(stringResource(R.string.rs_geo_target, prompt.previous as String))
                        val local = prompt.source
                        if (local == null) Text(stringResource(R.string.p_local))
                        else {
                            Text(stringResource(R.string.rs_geo_source))
                            Text("${local.label} · ${Formatter.formatShortFileSize(LocalContext.current, local.metadata.bytes)}")
                        }
                        Text(stringResource(R.string.rs_geo))
                    }
                    prompt.pkg != null -> {
                        Text(prompt.pkg)
                        Text(stringResource(if (previous == true) R.string.rs_remove else R.string.rs_add))
                    }
                    options.isNotEmpty() -> for (value in options) {
                        SettingsRadioOption(field.describe(value), selected == value) { selected = value }
                    }
                    else -> {
                        val hint = when (field.kind) {
                            RemoteKind.NUMBER -> "1280 – 9000"
                            RemoteKind.PORT -> stringResource(R.string.ov_port_hint)
                            RemoteKind.COUNTRY -> stringResource(R.string.ov_code_hint)
                            RemoteKind.MAP -> stringResource(R.string.ov_map_hint)
                            RemoteKind.WIFI -> stringResource(R.string.rs_wifi)
                            RemoteKind.RULES -> stringResource(R.string.profile_extra_hint)
                            else -> stringResource(if (field.protocol.isEmpty()) R.string.ov_list_hint else R.string.ov_range_hint)
                        }
                        if (field.blind) Text(stringResource(R.string.rs_replace))
                        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                            val limit = if (field.kind == RemoteKind.RULES) 65536 else 32768
                            OutlinedTextField(text, {
                                clearConfirmed = false
                                if (it.length <= limit) text = it
                            },
                                modifier = Modifier.fillMaxWidth(), minLines = if (field.blind) 3 else 1,
                                maxLines = if (field.blind) 6 else 1, singleLine = !field.blind,
                                isError = !valid && text.isNotEmpty() && proposed != previous,
                                supportingText = { Text(hint) })
                        }
                        if (clearing && hasEntries && text.isEmpty()) {
                            Row(Modifier.fillMaxWidth().roundedInput().toggleable(
                                clearConfirmed, role = Role.Checkbox, onValueChange = { clearConfirmed = it }
                            ).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(clearConfirmed, onCheckedChange = null)
                                Text(stringResource(R.string.rs_clear), Modifier.padding(horizontal = 12.dp),
                                    color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = valid && !motion.closing, onClick = {
                if (valid && proposed != null && !motion.closing && draft == text && choice == selected &&
                    (!clearing || clearConfirmed)) {
                    // Disposal may interrupt the exit animation at any frame.
                    motion.close()
                    save(proposed)
                }
            }) { Text(stringResource(if (prompt.geo) R.string.batch_import else R.string.p_save)) }
        },
        dismissButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
}

private fun LazyListScope.remoteApps(
    view: JSONObject, direction: RemoteField, choose: (Boolean) -> Unit, enabled: Boolean,
    offset: Int, search: String, request: (Int, String) -> Unit, edit: (RemotePrompt) -> Unit,
) {
    val rows = view.getJSONArray("apps")
    val total = view.getInt("total")
    item {
        SectionNote(stringResource(R.string.access_counts, view.getInt("ALLOW"), view.getInt("DENY")))
        Choices(listOf(stringResource(R.string.access_allow), stringResource(R.string.access_deny)),
            if (direction.key == "ALLOW") 0 else 1, enabled) { choose(it == 0) }
        var query by remember(search) { mutableStateOf(search) }
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            OutlinedTextField(query, { query = it.take(128) }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
                enabled = enabled, singleLine = true, label = { Text(stringResource(R.string.net_search)) },
                trailingIcon = {
                    Action(stringResource(R.string.inspect_search), Icons.Rounded.Search, enabled) { request(0, query) }
                })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (rows.length() == 0) stringResource(R.string.net_no_match) else
                "${offset + 1}–${offset + rows.length()} / $total", Modifier.weight(1f))
            Action(stringResource(R.string.inspect_prev), Icons.Rounded.KeyboardArrowUp, enabled && offset > 0) {
                request((offset - REMOTE_APP_PAGE).coerceAtLeast(0), search)
            }
            Action(stringResource(R.string.inspect_next), Icons.Rounded.KeyboardArrowDown,
                enabled && offset + rows.length() < total) { request(offset + rows.length(), search) }
        }
    }
    items(rows.length(), key = { "package:${direction.key}:${rows.getJSONObject(it).getString("package")}" }) { index ->
        val row = rows.getJSONObject(index)
        val pkg = row.getString("package")
        val checked = row.getBoolean(direction.key)
        SettingRow(Icons.Rounded.Settings, row.getString("label"), pkg, first = index == 0,
            last = index == rows.length() - 1, enabled = enabled, checked = checked) {
            edit(RemotePrompt(direction, checked, pkg = pkg))
        }
    }
}

@Composable
internal fun RemoteSettingsPage(remote: RemoteDevice, back: () -> Unit) = key(remote.id) {
    val activity = LocalActivity.current as ComponentActivity
    val draft = remember(activity, remote.id) {
        ViewModelProvider(activity)["settings:${remote.id}", RemoteSettingsDraft::class.java]
    }
    draft.Content(remote.name, back, remote::settingsCall)
}

private suspend fun RemoteDevice.settingsCall(op: String, args: JSONObject, input: File?) =
    call(op, args, input = input)

// Capture only the approved transport and request parameters, never a UI
// callback or the editable prompt. The caller passes the application context.
private fun RemoteSettingsDraft.request(
    context: Context, call: suspend (String, JSONObject, File?) -> JSONObject,
    edit: RemotePrompt?, proposed: Any?,
) {
    val requestSection = section
    val base = JSONObject().put("section", requestSection.name)
    if (requestSection == RemoteSection.ACCESS) base.put("offset", offset).put("search", search)
    val source = edit?.source
    val uri = edit?.uri
    val key = edit?.field?.key
    val args = edit?.let {
        JSONObject(base.toString()).put("version", checkNotNull(data).getString("version"))
            .put("key", key).put("confirm", true).apply { if (!it.geo) put("value", proposed) }
    }
    busy = true
    error = 0
    viewModelScope.launch {
        try {
            if (args != null && key != null) {
                val result = if (source == null && uri == null) {
                    try { call("settings.write", args, null) }
                    finally { args.remove("value") }
                } else context.remoteFiles { dir ->
                    val file = File(dir, "geo")
                    val task = currentCoroutineContext()
                    try {
                        if (source != null) {
                            source.stage(context.profileStore(), key, file, { task.ensureActive() })
                        } else {
                            check(file.canonicalFile == file && file.createNewFile())
                            requireNotNull(context.contentResolver.openInputStream(checkNotNull(uri))).use { stream ->
                                file.outputStream().use { stream.copyBounded(it, REMOTE_GEO_LIMIT) { task.ensureActive() } }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: ProfileConflict) {
                        throw DeviceControlFailure("stale")
                    } catch (_: Exception) {
                        throw GeoSourceFailure()
                    }
                    task.ensureActive()
                    require(file.length() > 0)
                    call("settings.install", args, file)
                }
                ensureActive()
                restart = result.getBoolean("restart")
                if (requestSection == RemoteSection.ACCESS && key in setOf("sort", "reverse", "system", "offline")) {
                    offset = 0
                    base.put("offset", 0)
                }
            }
            ensureActive()
            val result = call("settings.read", base, null)
            ensureActive()
            requestSection.checkSettingsReply(result)
            restart = result.getBoolean("restart")
            data = result
        } catch (e: CancellationException) {
            throw e
        } catch (_: GeoSourceFailure) {
            error = R.string.geo_error
        } catch (e: Exception) {
            ensureActive()
            data = null
            error = remoteError(e)
        } finally { busy = false }
    }
}

@Composable
private fun RemoteSettingsDraft.Content(
    name: String, back: () -> Unit, call: suspend (String, JSONObject, File?) -> JSONObject,
) {
    val context = LocalContext.current.applicationContext
    val haptics = LocalHapticFeedback.current
    val list = rememberLazyListState()
    val rendered = data
    val category = section
    val fields = remember(category) { category.fields() }
    val values = rendered?.getJSONObject("values")
    // Touch callbacks can run twice before the next frame disables the row.
    fun ready(current: RemotePrompt? = null) = !busy && picker == null && geoField == null && prompt === current && !choosing &&
        category == section && rendered === data
    val enabled = ready()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!busy && rendered === data && section == category) documentResult(uri)
        else picker = null
    }
    fun run(edit: RemotePrompt? = null, proposed: Any? = null) {
        if (busy || picker != null || geoField != null || prompt != null || choosing || edit != null && !ready()) return
        request(context, call, edit, proposed)
    }
    LaunchedEffect(Unit) { if (data == null && error == 0) run() }
    Page(name, Modifier.contentEntrance(Triple(category, offset, allow), ready = !busy), list, back, actions = {
        HeaderActions(
            HeaderAction(R.string.settings, Icons.Rounded.Settings, enabled) { if (ready()) choosing = true },
            HeaderAction(R.string.inspect_refresh, Icons.Rounded.Refresh, enabled) { if (ready()) run() },
        )
    }, bottom = {
        Column(Modifier.fillMaxWidth()) {
            VerticalOptions(busy) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            VerticalOptions(restart) {
                Text(stringResource(R.string.rs_restart), Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
    }) {
        item {
            SettingRow(Icons.Rounded.Settings, stringResource(category.title), stringResource(R.string.rs_category),
                enabled = enabled, animateSummary = true) { if (ready()) { haptics.step(); choosing = true } }
            if (category == RemoteSection.LOOK || category == RemoteSection.WIDGETS) {
                Text(stringResource(R.string.rs_phone_only), Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (error != 0) {
                Text(stringResource(error), Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
                TextButton({ run() }, enabled = enabled) { Text(stringResource(R.string.net_retry)) }
            }
            if (values != null && values.has("profile")) Section(values.getString("profile"))
            else Spacer(Modifier.height(10.dp))
        }
        if (values == null) return@Page
        val visible = fields.filter {
            if (category == RemoteSection.NETWORK && it.key == "proxy") values.showRemoteProxy()
            else values.has(it.key) && it.kind != RemoteKind.APP
        }
        if (visible.isEmpty()) item { Text(stringResource(R.string.rs_hidden), Modifier.padding(12.dp)) }
        itemsIndexed(visible, key = { _, f -> "${category.name}:${f.key}" }) { index, f ->
            val missingPort = f.key == "proxy" && !values.has(f.key)
            val old = if (missingPort) false else values.get(f.key)
            val toggle = !category.isOverride && f.kind == RemoteKind.FLAG
            val summary = when {
                f.key == "boot" -> stringResource(R.string.automation_boot_summary)
                f.key == "route" && old == false -> stringResource(R.string.net_local_only)
                f.key == "proxyRcsVoWifi" -> stringResource(R.string.net_ike_warning)
                missingPort -> stringResource(R.string.net_port)
                toggle -> null
                else -> f.describe(old)
            }
            SettingRow(if (f.kind == RemoteKind.GEO) Icons.Rounded.LocationOn else Icons.Rounded.Edit,
                f.title(), summary, first = index == 0, last = index == visible.lastIndex,
                multilineSummary = toggle || f.kind == RemoteKind.GEO,
                enabled = enabled && !missingPort, checked = if (toggle) old as Boolean else null, animateSummary = true) {
                if (missingPort || !ready()) return@SettingRow
                if (!toggle) haptics.step()
                when {
                    f.kind == RemoteKind.GEO -> geoField = f
                    toggle && category.preference && category != RemoteSection.BOOT -> run(RemotePrompt(f, old), !(old as Boolean))
                    else -> prompt = RemotePrompt(f, old)
                }
            }
        }
        if (category == RemoteSection.ACCESS) remoteApps(values,
            fields.single { it.key == if (allow) "ALLOW" else "DENY" }, { if (ready()) allow = it }, enabled, offset, search,
            request = { start, query ->
                if (ready()) {
                    offset = start
                    search = query
                    run()
                }
            }, edit = { if (ready() && (it.field.key == "ALLOW") == allow) prompt = it })
    }
    if (choosing) RemoteSectionPicker(section, { choosing = false }) {
        if (section != it) {
            data = null
            offset = 0
            search = ""
            section = it
            list.requestScrollToItem(0)
            run()
        }
    }
    geoField?.let { field ->
        GeoSourcePicker(field, { if (geoField === field) geoField = null }) { source ->
            if (ready() && category == RemoteSection.GEO && values != null) {
                if (source != null) prompt = RemotePrompt(field, values.getString("profile"), source = source)
                else {
                    picker = field
                    try { launcher.launch(arrayOf("*/*")) }
                    catch (_: android.content.ActivityNotFoundException) { picker = null; error = R.string.no_file }
                }
            }
        }
    }
    prompt?.let { current ->
        EditRemoteSetting(name, section, current, {
            if (prompt === current) {
                prompt = null
                current.text = ""
            }
        }) {
            if (ready(current)) request(context, call, current, it)
        }
    }
}
