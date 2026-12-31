@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.yoshisumi.kakushi

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.io.File

private enum class Operation(val title: Int, val save: Boolean, val remote: Boolean) {
    SAVE(R.string.backup_save, true, false),
    OPEN(R.string.backup_open, false, false),
    PUT(R.string.backup_put, true, true),
    GET(R.string.backup_get, false, true),
}

internal class BackupSelection(
    val profiles: List<ProfileInfo>, val appearance: BackupAppearance?, val resources: Boolean,
) {
    fun matches(current: List<ProfileInfo>): Boolean {
        if (profiles.size > MAX_PROFILES || (profiles.isEmpty() && appearance == null)) return false
        val byId = current.associateBy { it.id }
        return profiles.all { byId[it.id] == it }
    }
}

// Picker requests and confirmed jobs live only in memory, across configuration changes.
internal class BackupPicker : ViewModel() {
    var chosen by mutableStateOf(emptySet<String>())
    var style by mutableStateOf(true)
    var files by mutableStateOf(false)
    var pending by mutableStateOf<BackupSelection?>(null)
    var destination by mutableStateOf<Uri?>(null)
    var busy by mutableStateOf(false)
        private set

    fun clearRequest() {
        pending = null
        destination = null
    }

    fun submit(key: CharArray, secret: CharArray, work: suspend () -> Unit) {
        // Take ownership synchronously, including when the scope was just cancelled.
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (busy) return@launch
                ensureActive()
                clearRequest()
                busy = true
                try {
                    work()
                } finally {
                    busy = false
                }
            } finally {
                key.fill('\u0000')
                secret.fill('\u0000')
            }
        }
    }
}

private fun KakushiApp.commitBackup(
    picker: BackupPicker, op: Operation, file: Uri?, snapshot: BackupSelection,
    key: CharArray, url: String, user: String, secret: CharArray,
) {
    picker.submit(key, secret) {
        val text = try {
            val dav = if (op.remote) BackupDav(url, user, secret) else null
            val result = execute(op, file, dav, key, snapshot)
            result.appearance?.let { mergeAppearance(it) }
            getString(if (op.save) R.string.backup_saved else R.string.backup_merged, result.count)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ProfileBusy) {
            getString(R.string.p_disconnect)
        } catch (_: ProfileConflict) {
            getString(R.string.p_changed)
        } catch (_: BackupPathException) {
            getString(R.string.backup_path_error)
        } catch (_: LinkageError) {
            getString(R.string.library_failed)
        } catch (_: Exception) {
            getString(if (op.remote) R.string.backup_dav_error else R.string.backup_error)
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}

private suspend fun KakushiApp.execute(
    op: Operation, uri: Uri?, dav: BackupDav?, key: CharArray, selection: BackupSelection,
): BackupResult = withContext(Dispatchers.IO) {
    require(if (op.remote) dav != null && uri == null else dav == null && uri?.scheme == "content")
    withBackupWork(noBackupFilesDir) { work ->
        val store = profileStore()
        val plain = File(work, "data")
        val encrypted = File(work, "archive")
        if (op.save) {
            store.writeBackup(plain, selection.profiles, selection.appearance, selection.resources,
                this@execute::generateComposite)
            ensureActive()
            protectBackup(plain, encrypted, key, true)
            ensureActive()
            if (dav != null) dav.transfer(encrypted, true) { ensureActive() }
            else requireNotNull(contentResolver.openOutputStream(requireNotNull(uri), "wt")).use { out ->
                encrypted.inputStream().use { it.copyTo(out, 32768) }
            }
            BackupResult(selection.profiles.size, null)
        } else {
            if (dav != null) dav.transfer(encrypted, false) { ensureActive() }
            else requireNotNull(contentResolver.openInputStream(requireNotNull(uri))).use { input ->
                encrypted.outputStream().use { input.copyBounded(it, BACKUP_LIMIT) }
            }
            ensureActive()
            protectBackup(encrypted, plain, key, false)
            store.mergeBackup(plain, work) { ensureActive() }
        }
    }
}

private fun KakushiApp.mergeAppearance(saved: BackupAppearance) {
    val options = appearance
    val prefs = getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE)
    if (!prefs.contains("theme")) options.changeTheme(saved.theme)
    if (!prefs.contains("dynamic") && options.supportsDynamic && saved.dynamic != options.dynamic)
        options.changeDynamic()
    if (!prefs.contains("nothing") && options.eligible && saved.nothing != options.nothing)
        options.changeNothing()
}

class BackupActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { BackupPage(it) } }
    }

    @Composable
    private fun BackupPage(options: Appearance) {
        val version by ProfileStore.changes.collectAsState()
        var profiles by remember { mutableStateOf(emptyList<ProfileInfo>()) }
        val picker = remember { ViewModelProvider(this@BackupActivity)[BackupPicker::class.java] }
        var chosen by picker::chosen
        var style by picker::style
        var files by picker::files
        val busy = picker.busy
        var dialog by remember { mutableStateOf<Operation?>(null) }
        var uri by remember { mutableStateOf<Uri?>(null) }
        var selection by remember { mutableStateOf(BackupSelection(emptyList(), null, false)) }
        fun message(text: String) = Toast.makeText(this@BackupActivity, text, Toast.LENGTH_LONG).show()
        LaunchedEffect(version) {
            try {
                profiles = withContext(Dispatchers.IO) { profileStore().list() }
                chosen = chosen.intersect(profiles.map { it.id }.toSet())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message(getString(R.string.read_failed))
            }
        }
        val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
            if (it == null) picker.clearRequest() else picker.destination = it
        }
        LaunchedEffect(picker.destination) {
            val target = picker.destination ?: return@LaunchedEffect
            val snapshot = picker.pending
            try {
                if (snapshot == null || !withContext(Dispatchers.IO) { snapshot.matches(profileStore().list()) }) {
                    picker.clearRequest()
                    message(getString(R.string.backup_selection_expired))
                } else {
                    selection = snapshot
                    uri = target
                    dialog = Operation.SAVE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                picker.clearRequest()
                message(getString(R.string.read_failed))
            }
        }
        val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            if (it != null) { uri = it; dialog = Operation.OPEN }
        }
        fun start(op: Operation) {
            uri = null
            val selected = profiles.filter { it.id in chosen }
            if (op.save && selected.size != chosen.size) {
                message(getString(R.string.backup_selection_expired))
                return
            }
            val snapshot = BackupSelection(selected,
                if (style) BackupAppearance(options.theme, options.dynamic, options.nothing) else null, files)
            try {
                when (op) {
                    Operation.SAVE -> {
                        picker.pending = snapshot
                        create.launch("Kakushi-${System.currentTimeMillis()}.kakushi")
                    }
                    Operation.OPEN -> open.launch(arrayOf("*/*"))
                    else -> {
                        selection = snapshot
                        dialog = op
                    }
                }
            } catch (_: ActivityNotFoundException) {
                picker.clearRequest()
                message(getString(R.string.no_file))
            }
        }
        val waiting = (picker.pending != null || picker.destination != null) && dialog == null
        val ready = state.idle && !busy && !waiting
        val canSave = ready && (style || chosen.isNotEmpty())
        Page(stringResource(R.string.nav_backup), back = ::finish) {
            if (busy || waiting) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (!state.idle) item { BackupNote(R.string.p_disconnect) }
            item { Section(stringResource(R.string.backup_local)) }
            item {
                SettingRow(Icons.Rounded.Lock, stringResource(R.string.backup_save), last = false,
                    enabled = canSave) { start(Operation.SAVE) }
            }
            item {
                SettingRow(Icons.Rounded.Refresh, stringResource(R.string.backup_open), first = false,
                    enabled = ready) { start(Operation.OPEN) }
            }
            item { Section("WebDAV · HTTPS") }
            item {
                SettingRow(Icons.Rounded.Lock, stringResource(R.string.backup_put), last = false,
                    enabled = canSave) { start(Operation.PUT) }
            }
            item {
                SettingRow(Icons.Rounded.Refresh, stringResource(R.string.backup_get), first = false,
                    enabled = ready) { start(Operation.GET) }
            }
            item { Section(stringResource(R.string.backup_contents)) }
            item {
                SettingRow(Icons.Rounded.Settings, stringResource(R.string.appearance), checked = style,
                    last = profiles.isEmpty(), enabled = !busy && !waiting) { style = !style }
            }
            if (profiles.isNotEmpty()) {
                item {
                    SettingRow(Icons.Rounded.Check, stringResource(R.string.backup_all),
                        checked = chosen.size == profiles.size, first = false, last = false, enabled = !busy && !waiting) {
                        chosen = if (chosen.size == profiles.size) emptySet() else profiles.map { it.id }.toSet()
                    }
                }
                item {
                    SettingRow(Icons.Rounded.Add, stringResource(R.string.backup_files),
                        "YAML · YML · MRS · LIST · TXT · JSON", checked = files, first = false,
                        enabled = chosen.isNotEmpty() && !busy && !waiting) { files = !files }
                }
            }
            item { BackupNote(R.string.backup_warning) }
            itemsIndexed(profiles, key = { _, p -> p.id }) { index, p ->
                if (index > 0) PageCardGap()
                SettingRow(Icons.Rounded.Lock, p.name, checked = p.id in chosen, enabled = !busy && !waiting) {
                    chosen = if (p.id in chosen) chosen - p.id else chosen + p.id
                }
            }
        }
        dialog?.let { op ->
            val snapshot = selection
            val file = uri
            BackupDialog(op, snapshot, ready, dismiss = {
                picker.clearRequest()
                selection = BackupSelection(emptyList(), null, false)
                uri = null
                dialog = null
            }) { key, url, user, secret ->
                (application as KakushiApp).commitBackup(picker, op, file, snapshot, key, url, user, secret)
            }
        }
    }
}

@Composable
private fun BackupNote(id: Int) {
    Text(stringResource(id), Modifier.padding(16.dp, 10.dp), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun BackupDialog(
    op: Operation, selection: BackupSelection, ready: Boolean, dismiss: () -> Unit,
    confirm: (CharArray, String, String, CharArray) -> Unit,
) {
    val motion = rememberDraftMotion(dismiss)
    val key = remember { TextFieldState() }
    val repeat = remember { TextFieldState() }
    val secret = remember { TextFieldState() }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    val validUrl = remember(url) { runCatching { backupUrl(url) }.isSuccess }
    fun valid() = key.text.length in 12..256 && key.text.isNotBlank() &&
        (!op.save || key.text.contentEquals(repeat.text)) &&
        (!op.remote || validUrl && user.isNotBlank() && ':' !in user && secret.text.length in 1..1024 &&
            !key.text.contentEquals(secret.text))
    KakushiAlertDialog(
        modifier = motion.modifier,
        onDismissRequest = { motion.close() },
        title = { Text(stringResource(op.title)) },
        text = {
            motion.BackPreview()
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (op.save) {
                    Text(stringResource(R.string.backup_count, selection.profiles.size))
                    if (selection.appearance != null) Text(stringResource(R.string.appearance))
                    if (selection.profiles.isNotEmpty()) {
                        if (selection.resources) Text(stringResource(R.string.backup_files))
                        Text(stringResource(R.string.backup_warning))
                    }
                } else Text(stringResource(R.string.backup_merge))
                if (op.remote) {
                    Text(stringResource(R.string.backup_dav))
                    OutlinedTextField(url, { if (it.length <= 2048) url = it }, singleLine = true,
                        label = { Text("https://…/file.kakushi") }, isError = url.isNotEmpty() && !validUrl)
                    OutlinedTextField(user, { if (it.length <= 256) user = it }, singleLine = true,
                        label = { Text(stringResource(R.string.backup_user)) })
                    BackupPassword(secret, R.string.backup_secret)
                }
                Text(stringResource(R.string.backup_hint))
                BackupPassword(key, R.string.backup_key)
                if (op.save) BackupPassword(repeat, R.string.backup_repeat)
            }
        },
        dismissButton = {
            TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            TextButton({
                if (!motion.closing && ready && valid()) {
                    motion.close()
                    val pass = CharArray(key.text.length) { key.text[it] }
                    val auth = CharArray(secret.text.length) { secret.text[it] }
                    confirm(pass, url, user, auth)
                    key.edit { replace(0, length, "") }
                    repeat.edit { replace(0, length, "") }
                    secret.edit { replace(0, length, "") }
                }
            }, enabled = ready && valid() && !motion.closing) { Text(stringResource(op.title)) }
        },
    )
}

@Composable
private fun BackupPassword(value: TextFieldState, label: Int) {
    OutlinedSecureTextField(state = value, textObfuscationMode = TextObfuscationMode.Hidden,
        label = { Text(stringResource(label)) })
}
