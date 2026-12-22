@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.yoshisumi.kakushi

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import app.yoshisumi.kakushi.RemoteProfileDialog as Prompt

@Composable
internal fun RemoteProfilesPage(remote: RemoteDevice, back: () -> Unit) {
    val activity = LocalActivity.current as ComponentActivity
    val app = LocalContext.current.applicationContext
    val model = remember(activity, remote.id) {
        ViewModelProvider(activity)["profiles:${remote.id}", RemoteProfilesModel::class.java]
    }
    val haptics = LocalHapticFeedback.current
    val page = model.page
    val selection = model.selection
    val enabled = model.available && model.dialog == null && model.editor == null
    // A different page is a new data set. Its first frame starts at the
    // top, even when the previous page was scrolled to its last item.
    val list = key(page?.offset) { rememberLazyListState() }
    LaunchedEffect(model) { model.start(app, remote) }
    LaunchedEffect(list, selection, model.error) {
        if (page != null && list.canScrollBackward) list.animateScrollToItem(0)
    }
    BackHandler(enabled = selection != null && model.dialog == null) { model.cancelBackup() }
    val title = if (selection == null) stringResource(R.string.p_profiles)
        else stringResource(R.string.backup_count, selection.ids.size)
    Page(title, Modifier.contentEntrance(page?.offset to (selection != null), ready = page != null),
        list, if (selection == null) back else model::cancelBackup, actions = {
        if (selection != null) {
            Action(stringResource(R.string.backup_save), Icons.Rounded.Check,
                enabled && selection.ids.isNotEmpty()) {
                haptics.step()
                if (selection.ids.isNotEmpty()) model.dialog = Prompt.Backup(selection.plan())
            }
        } else HeaderActions(
            HeaderAction(R.string.inspect_refresh, Icons.Rounded.Refresh, enabled) {
                haptics.step()
                model.load(app, remote)
            },
            HeaderAction(R.string.nav_backup, Icons.Rounded.Lock, enabled && page?.idle == true) {
                haptics.step()
                model.dialog = Prompt.Archives
            },
            HeaderAction(R.string.import_profile, Icons.Rounded.Add, enabled && page != null) {
                haptics.step()
                model.dialog = Prompt.Add
            },
        )
    }) {
        item {
            Section(remote.name)
            VerticalOptions(model.busy) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        model.error?.let { message ->
            item {
                if (message == R.string.remote_backup_write_failed || message == R.string.remote_backup_picker_failed) {
                    SettingRow(Icons.Rounded.Warning, stringResource(message))
                } else SettingRow(Icons.Rounded.Warning, stringResource(message), stringResource(R.string.net_retry),
                    enabled = enabled) { model.load(app, remote) }
            }
        }
        if (page != null) {
            if (selection != null) item {
                val remaining = page.rows.count { it.id !in selection.ids }
                SettingRow(Icons.Rounded.Create, stringResource(R.string.backup_files),
                    checked = selection.resources, enabled = enabled, last = false) {
                    selection.resources = !selection.resources
                }
                SettingRow(Icons.Rounded.CheckCircle,
                    stringResource(if (page.total == page.rows.size) R.string.backup_all else R.string.remote_profile_page),
                    checked = remaining == 0, enabled = enabled && selection.ids.size + remaining <= MAX_PROFILES,
                    first = false) { selection.togglePage(page) }
                if (page.total > page.rows.size) Row(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton({ model.load(app, remote, page.offset - REMOTE_PROFILE_PAGE) },
                        enabled = enabled && page.offset > 0) { Text(stringResource(R.string.inspect_prev)) }
                    TextButton({ model.load(app, remote, page.offset + REMOTE_PROFILE_PAGE) },
                        enabled = enabled && page.offset + page.rows.size < page.total) {
                        Text(stringResource(R.string.inspect_next))
                    }
                }
            }
            if (!page.idle) item { Text(stringResource(R.string.remote_profile_running), Modifier.padding(10.dp)) }
            if (selection == null && page.needsSelection) item {
                val candidate = page.onlyCandidate
                val select = stringResource(R.string.p_select)
                Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Text(stringResource(R.string.remote_profile_choose, select))
                    if (candidate != null) {
                        Button(onClick = {
                            haptics.step()
                            model.command(app, remote, candidate, "select")
                        }, enabled = enabled) {
                            Text("$select · ${candidate.name}")
                        }
                    }
                }
            }
            if (page.total == 0) item {
                SettingRow(Icons.Rounded.Add, stringResource(R.string.import_profile), enabled = enabled) {
                    model.dialog = Prompt.Add
                }
            }
            if (selection == null && page.offset > 0) item {
                TextButton({ model.load(app, remote, page.offset - REMOTE_PROFILE_PAGE) }, enabled = enabled) {
                    Text(stringResource(R.string.inspect_prev))
                }
            }
            itemsIndexed(page.rows, key = { _, p -> p.id }) { index, p ->
                val detail = buildList {
                    if (p.active) add(stringResource(R.string.p_selected))
                    if (p.host != null) add(stringResource(R.string.remote_profile_subscription))
                    if (p.edited) add(stringResource(R.string.p_paused))
                    if (p.minutes > 0) add(stringResource(R.string.p_interval, p.minutes))
                }.joinToString(" · ")
                Box(Modifier.animateItem()) {
                    SettingRow(when {
                        p.encrypted -> Icons.Rounded.Lock
                        p.active -> Icons.Rounded.CheckCircle
                        selection != null -> Icons.Rounded.Create
                        else -> Icons.Rounded.MoreVert
                    }, p.name, detail.ifEmpty { null }, first = index == 0, last = index == page.rows.lastIndex,
                        checked = selection?.ids?.contains(p.id),
                        enabled = enabled && page.idle && (selection == null ||
                            selection.ids.size < MAX_PROFILES || p.id in selection.ids)) {
                        if (selection != null) selection.toggle(page, p.id)
                        else {
                            haptics.step()
                            model.dialog = Prompt.Menu(p)
                        }
                    }
                }
            }
            if (page.offset + page.rows.size < page.total) item {
                TextButton({ model.load(app, remote, page.offset + REMOTE_PROFILE_PAGE) }, enabled = enabled) {
                    Text(stringResource(R.string.inspect_next))
                }
            }
        }
    }

    val yaml = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        model.picked(app, remote, RemotePicker.YAML, it)
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        model.picked(app, remote, RemotePicker.RESTORE, it)
    }
    model.destination?.let { RemoteBackupPicker(activity, it) }
    model.dialog?.let { prompt ->
        key(prompt) {
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                RemoteProfilePrompt(remote, model, prompt) { kind, secret ->
                    model.pick(kind, secret) {
                        when (kind) {
                            RemotePicker.YAML -> yaml.launch(arrayOf("*/*"))
                            RemotePicker.RESTORE -> restore.launch(arrayOf("*/*"))
                        }
                    }
                }
            }
        }
    }
    model.editor?.let { draft ->
        ProfileTextEditor(draft, true, model.busy, { model.editor = null }) {
            model.save(app, remote, draft, it)
        }
    }
}

@Composable
private fun RemoteBackupPicker(activity: ComponentActivity, request: RemoteBackupDestination<Uri>) {
    DisposableEffect(activity, request) {
        val launcher = try {
            activity.activityResultRegistry.register(request.id,
                ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
                request.deliver(uri)
            }
        } catch (_: Exception) {
            request.unavailable()
            null
        }
        // Re-register even while paused to collect a pending result. Only the
        // first resumed owner of this specific request can open the picker.
        val lifecycle = activity.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && lifecycle.currentState == Lifecycle.State.RESUMED &&
                !activity.isFinishing && !activity.isDestroyed && launcher != null && request.launchOnce()) {
                try {
                    launcher.launch("Kakushi-remote.kakushi")
                } catch (_: Exception) {
                    request.unavailable()
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            launcher?.unregister()
        }
    }
}

@Composable
private fun RemoteProfilePrompt(
    remote: RemoteDevice, model: RemoteProfilesModel, prompt: Prompt, pick: (RemotePicker, CharArray?) -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val haptics = LocalHapticFeedback.current
    val dismiss = { model.dialog = null }
    fun DialogMotion.next(action: () -> Unit) {
        haptics.step()
        close(action)
    }
    when (prompt) {
        Prompt.Add -> ProfileDialog(remote.name, dismiss) { motion ->
            SettingRow(Icons.Rounded.Share, stringResource(R.string.remote_profile_send)) {
                motion.next { model.local(app) }
            }
            SettingRow(Icons.Rounded.Create, stringResource(R.string.choose)) {
                motion.next { pick(RemotePicker.YAML, null) }
            }
            SettingRow(Icons.Rounded.Add, stringResource(R.string.remote_profile_subscription)) {
                motion.next { model.dialog = Prompt.Link }
            }
        }
        Prompt.Archives -> ProfileDialog(remote.name, dismiss) { motion ->
            Text(stringResource(R.string.remote_profile_limits))
            RemoteGeoNote()
            SettingRow(Icons.Rounded.Lock, stringResource(R.string.backup_save),
                enabled = (model.page?.total ?: 0) > 0) {
                motion.next { model.beginBackup() }
            }
            SettingRow(Icons.Rounded.Add, stringResource(R.string.backup_open)) {
                motion.next { model.dialog = Prompt.Backup(null) }
            }
        }
        is Prompt.Local -> ProfileDialog(stringResource(R.string.remote_profile_send), dismiss) { motion ->
            if (prompt.profiles.isEmpty()) Text(stringResource(R.string.cp_empty))
            prompt.profiles.forEach { p ->
                SettingRow(if (p.encrypted) Icons.Rounded.Lock else Icons.Rounded.Share, p.name,
                    enabled = !p.encrypted) {
                    motion.next { model.dialog = Prompt.Send(p, null, p.name) }
                }
            }
        }
        is Prompt.Menu -> {
            val p = prompt.profile
            ProfileDialog(p.name, dismiss) { motion ->
                if (!p.active && !p.encrypted) SettingRow(Icons.Rounded.Check, stringResource(R.string.p_select)) {
                    motion.next { model.command(app, remote, p, "select") }
                }
                SettingRow(Icons.Rounded.Info, stringResource(R.string.p_properties)) {
                    motion.next { model.dialog = Prompt.Properties(p) }
                }
                if (!p.encrypted) {
                    val editable = p.bytes in 1L..EDIT_LIMIT.toLong()
                    SettingRow(Icons.Rounded.Edit, stringResource(R.string.p_yaml),
                        if (!editable) stringResource(R.string.editor_limit) else null, enabled = editable) {
                        motion.next { model.open(app, remote, p) }
                    }
                    if (p.host != null) SettingRow(Icons.Rounded.Refresh, stringResource(R.string.p_update)) {
                        motion.next { model.dialog = Prompt.Confirm(p, true) }
                    }
                }
                SettingRow(Icons.Rounded.Delete, stringResource(R.string.p_delete)) {
                    motion.next { model.dialog = Prompt.Confirm(p, false) }
                }
            }
        }
        is Prompt.Confirm -> {
            val p = prompt.profile
            ProfileDialog(p.name, dismiss, if (prompt.update) R.string.p_update else R.string.p_delete,
                confirm = { model.command(app, remote, p, if (prompt.update) "update" else "delete") }) {
                Text(remote.name)
                Text(stringResource(if (prompt.update) R.string.p_replace else R.string.p_confirm))
            }
        }
        is Prompt.Properties, is Prompt.Send -> {
            val p = (prompt as? Prompt.Properties)?.profile
            val source = prompt as? Prompt.Send
            val subscription = p?.host != null && !p.encrypted
            val resources = source?.resources == true
            var name by remember { source?.label ?: mutableStateOf(p?.name?.takeIf(::validRemoteProfileName).orEmpty()) }
            var interval by remember { mutableStateOf(if (subscription) p.minutes.toString() else "0") }
            val minutes = interval.toIntOrNull()
            val valid = validRemoteProfileName(name.trim()) && minutes != null &&
                (minutes == 0 || minutes in 15..525600)
            ProfileDialog(remote.name, dismiss, if (p != null) R.string.p_save else R.string.import_profile,
                enabled = valid || resources, confirm = {
                    if (p == null) model.send(app, remote, source!!, name.trim(), resources)
                    else model.command(app, remote, p, "properties", name.trim(), minutes)
                }) {
                if (source?.local != null && model.page?.idle == true) {
                    SettingRow(Icons.Rounded.Create, stringResource(R.string.backup_files), checked = resources) {
                        source.resources = !source.resources
                    }
                }
                if (resources) Text(checkNotNull(source.local).name)
                else OutlinedTextField(name, { if (it.length <= 100) name = it }, singleLine = true,
                    label = { Text(stringResource(R.string.p_name)) },
                    isError = name.isNotEmpty() && !validRemoteProfileName(name.trim()))
                if (subscription) {
                    OutlinedTextField(interval, { if (it.length <= 6 && it.all(Char::isDigit)) interval = it },
                        singleLine = true, label = { Text(stringResource(R.string.p_minutes)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Text(stringResource(R.string.p_minimum))
                }
                if (source != null) {
                    if (resources) {
                        Text(stringResource(R.string.remote_profile_limits))
                        Text(stringResource(R.string.backup_warning))
                    } else Text(stringResource(R.string.remote_profile_snapshot))
                    RemoteGeoNote()
                }
            }
        }
        Prompt.Link -> {
            val url = remember { TextFieldState() }
            val source = url.text.toString().trim()
            ProfileDialog(remote.name, dismiss, R.string.import_profile,
                enabled = validRemoteSubscription(source), confirm = { model.subscribe(app, remote, source) }) {
                RemoteSecret(url, R.string.remote_profile_subscription, 8192)
                Text(stringResource(R.string.remote_profile_link))
            }
        }
        is Prompt.Backup -> {
            val password = prompt.password
            val repeat = prompt.repeat
            ProfileDialog(remote.name, dismiss, if (prompt.save) R.string.backup_save else R.string.backup_open,
                enabled = password.text.length in 12..256 && password.text.isNotBlank() &&
                    (!prompt.save || password.text.contentEquals(repeat.text)),
                confirm = {
                    val text = password.text
                    if (text.length in 12..256 && text.isNotBlank() && (!prompt.save || text.contentEquals(repeat.text))) {
                        val key = CharArray(text.length) { text[it] }
                        password.edit { replace(0, length, "") }
                        repeat.edit { replace(0, length, "") }
                        if (prompt.plan != null) model.saveBackup(app, remote, prompt.plan, key)
                        else pick(RemotePicker.RESTORE, key)
                    }
                }) {
                if (prompt.plan != null) {
                    Text(stringResource(R.string.backup_count, prompt.plan.count))
                    if (prompt.plan.resources) Text(stringResource(R.string.backup_files))
                    Text(stringResource(R.string.backup_warning))
                } else Text(stringResource(R.string.remote_profile_merge))
                RemoteGeoNote()
                RemoteSecret(password, R.string.backup_key)
                if (prompt.save) RemoteSecret(repeat, R.string.backup_repeat)
                Text(stringResource(R.string.backup_hint))
            }
        }
    }
}

@Composable
private fun RemoteGeoNote() {
    Text(stringResource(R.string.remote_profile_geo, stringResource(R.string.settings),
        stringResource(R.string.nav_resources)), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RemoteSecret(text: TextFieldState, label: Int, limit: Int = 256) {
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedSecureTextField(state = text, label = { Text(stringResource(label)) },
            textObfuscationMode = TextObfuscationMode.Hidden,
            inputTransformation = remember(limit) { InputTransformation.maxLengthReject(limit) })
    }
}
