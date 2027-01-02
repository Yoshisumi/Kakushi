package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject

internal class RemoteProfilePage(json: JSONObject, val offset: Int, expected: String?) {
    val view = json.get("view") as String
    val total = json.get("total") as Int
    val idle = json.get("idle") as Boolean
    val rows: List<ProfileInfo>
    // A partial page cannot establish whether another page has a selection.
    val needsSelection get() = idle && rows.size == total && rows.none { it.active } && rows.any { !it.encrypted }
    val onlyCandidate get() = if (needsSelection) rows.singleOrNull { !it.encrypted } else null
    init {
        require(json.length() == 4 && view.matches(Regex("[0-9a-f]{64}")) && (expected == null || expected == view))
        val items = json.getJSONArray("rows")
        require(offset >= 0 && total >= offset && items.length() == minOf(total - offset, REMOTE_PROFILE_PAGE))
        rows = List(items.length()) { index ->
            val row = items.getJSONObject(index)
            val id = row.get("id") as String
            require(row.length() == 9 && id.matches(Regex("[0-9a-f]{64}")))
            val bytes = row.get("bytes")
            require(bytes is Int || bytes is Long)
            fun flag(key: String) = row.get(key) as Boolean
            // The shared editor only needs subscription presence, never the host or source.
            ProfileInfo(id, controlLabel(row.get("name") as String), view, flag("active"),
                if (flag("subscription")) "" else null, row.get("minutes") as Int, 0L,
                (bytes as Number).toLong(), null, flag("edited"), flag("composite"), flag("encrypted"))
        }
        require(rows.distinctBy { it.id }.size == rows.size && rows.count { it.active } <= 1)
    }
}

internal sealed interface RemoteProfileDialog {
    data object Add : RemoteProfileDialog
    data object Archives : RemoteProfileDialog
    class Local(val profiles: List<ProfileInfo>) : RemoteProfileDialog
    class Send(val local: ProfileInfo?, val uri: Uri?, name: String) : RemoteProfileDialog {
        val label = mutableStateOf(name.takeIf(::validRemoteProfileName).orEmpty())
        var resources by mutableStateOf(false)
    }
    class Link : RemoteProfileDialog {
        val url = TextFieldState()
    }
    class Backup(val plan: RemoteBackupPlan?) : RemoteProfileDialog {
        val save get() = plan != null
        val password = TextFieldState()
        val repeat = TextFieldState()
    }
    class Menu(val profile: ProfileInfo) : RemoteProfileDialog
    class Properties(val profile: ProfileInfo) : RemoteProfileDialog {
        val label = mutableStateOf(profile.name.takeIf(::validRemoteProfileName).orEmpty())
        val subscription = profile.host != null && !profile.encrypted
        var interval by mutableStateOf(if (subscription) profile.minutes.toString() else "0")
    }
    class Confirm(val profile: ProfileInfo, val update: Boolean) : RemoteProfileDialog
}

internal enum class RemotePicker { YAML, RESTORE }

private class PendingProfilePicker(
    val kind: RemotePicker, val view: String, val password: CharArray?,
)

// Scoped to the controller Activity and peer. No state saved to a Bundle.
internal class RemoteProfilesModel : ViewModel() {
    var page by mutableStateOf<RemoteProfilePage?>(null)
        private set
    var dialog by mutableStateOf<RemoteProfileDialog?>(null)
    var editor by mutableStateOf<ProfileTextDraft?>(null)
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var selection by mutableStateOf<RemoteBackupSelection?>(null)
        private set
    private var picker by mutableStateOf<PendingProfilePicker?>(null)
    var destination by mutableStateOf<RemoteBackupDestination<Uri>?>(null)
        private set
    private var running: Job? = null
    val available get() = !busy && picker == null
    private var started = false
    private var router = false

    private fun submit(app: Context, operation: suspend () -> Unit) {
        if (!available) return
        busy = true
        error = null
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            running = coroutineContext.job
            try {
                operation()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                ensureActive()
                if (selection != null && e is DeviceControlFailure && e.code == "stale") {
                    selection = null
                    page = null
                }
                val message = when (e) {
                    is ProfileConflict -> R.string.p_changed
                    is ProfileBusy -> R.string.p_disconnect
                    is BackupPathException -> R.string.backup_path_error
                    is EncryptedProfile -> R.string.concord_encrypted
                    is DeviceControlFailure -> when (e.code) {
                        "local" -> R.string.remote_profile_local
                        "invalid" -> if (router) R.string.openwrt_profile_error else R.string.p_failed
                        else -> remoteError(e)
                    }
                    else -> remoteError(e)
                }
                error = message
                if (editor != null) Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } finally {
                running = null
                busy = false
            }
        }
    }

    fun start(app: Context, remote: RemoteDevice) {
        if (!started) {
            started = true
            router = remote.router
            load(app, remote)
        }
    }

    private suspend fun fetch(remote: RemoteDevice, offset: Int = 0) {
        val args = JSONObject()
        val session = selection
        val view = session?.view ?: if (offset == 0) null else requireNotNull(page).view
        // The initial list operation takes no arguments. Validate its returned
        // view too when paging back to zero during an existing selection.
        if (offset > 0) args.put("offset", offset).put("view", view)
        val json = remote.profileCall("list", args)
        if (view != null) controlCheck(json.opt("view") == view)
        val next = withContext(Dispatchers.Default) { RemoteProfilePage(json, offset, view) }
        controlCheck(session == null || session.accepts(next))
        page = next
    }

    fun load(app: Context, remote: RemoteDevice, offset: Int = 0) = submit(app) { fetch(remote, offset) }

    fun beginBackup() {
        val first = page ?: return
        if (available && first.idle && first.total > 0) {
            error = null
            selection = RemoteBackupSelection(first, router)
        }
    }

    fun cancelBackup() {
        if (selection == null || dialog != null) return
        selection = null
        destination?.cancel()
        running?.cancel()
    }

    private suspend fun changed(app: Context, remote: RemoteDevice, message: String) {
        // A subsequent list failure must never prompt a replay of a successful mutation.
        page = null
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        fetch(remote)
    }

    fun local(app: Context) = submit(app) {
        val profiles = withContext(Dispatchers.IO) { app.profileStore().displayOrder.load().rows }
        dialog = RemoteProfileDialog.Local(profiles)
    }

    override fun onCleared() {
        destination?.cancel()
        picker?.password?.fill('\u0000')
        picker = null
    }

    fun pick(kind: RemotePicker, secret: CharArray?, launch: () -> Unit) {
        val current = page
        if (!available || current == null || selection != null || (kind == RemotePicker.YAML) != (secret == null)) {
            secret?.fill('\u0000')
            return
        }
        picker = PendingProfilePicker(kind, current.view, secret)
        try {
            launch()
        } catch (_: Exception) {
            secret?.fill('\u0000')
            picker = null
            error = R.string.no_file
        }
    }

    fun picked(app: Context, remote: RemoteDevice, kind: RemotePicker, uri: Uri?) {
        val request = picker ?: return
        if (kind != request.kind) return
        val secret = request.password
        picker = null
        if (uri == null || uri.scheme != "content") {
            secret?.fill('\u0000')
            return
        }
        submit(app) {
            if (kind == RemotePicker.YAML) {
                val name = withContext(Dispatchers.IO) { app.documentName(uri) ?: CONFIG }
                dialog = RemoteProfileDialog.Send(null, uri, name)
                return@submit
            }
            val count = try {
                controlCheck(page?.view == request.view)
                app.restoreRemoteBackup(remote, request.view, uri, requireNotNull(secret))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceControlFailure) {
                if (e.code != "invalid") throw e
                error = R.string.backup_error
                return@submit
            } catch (_: Exception) {
                error = R.string.backup_error
                return@submit
            } finally {
                secret?.fill('\u0000')
            }
            changed(app, remote, app.getString(R.string.backup_merged, count))
        }
    }

    fun saveBackup(app: Context, remote: RemoteDevice, plan: RemoteBackupPlan, key: CharArray) {
        val current = page
        if (!available || current == null || plan.view != current.view || selection?.accepts(current) != true) {
            key.fill('\u0000')
            return
        }
        submit(app) {
            var writing = false
            try {
                val saved = app.remoteFiles {
                    val archive = prepareRemoteBackup(it, key) { output ->
                        remote.profileCall("backup", plan.args(), output = output)
                    }
                    // Keep only the encrypted archive in the lease while SAF is open.
                    val uri = withContext(Dispatchers.Main.immediate) {
                        ensureActive()
                        val request = RemoteBackupDestination<Uri>()
                        destination = request
                        try {
                            request.await()?.also { writing = true }
                        } finally {
                            destination = null
                        }
                    } ?: return@remoteFiles false
                    app.writeRemoteBackup(archive, uri)
                    true
                }
                if (!saved) return@submit
                selection = null
                Toast.makeText(app, app.getString(R.string.backup_saved, plan.count), Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                if (writing) error = R.string.remote_backup_write_failed
                throw e
            } catch (_: BackupPickerUnavailable) {
                error = R.string.remote_backup_picker_failed
            } catch (e: DeviceControlFailure) {
                currentCoroutineContext().ensureActive()
                if (e.code != "invalid") throw e
                error = R.string.backup_error
            } catch (_: Exception) {
                if (writing) error = R.string.remote_backup_write_failed
                else {
                    currentCoroutineContext().ensureActive()
                    error = R.string.backup_error
                }
            } finally {
                key.fill('\u0000')
            }
        }
    }

    fun send(app: Context, remote: RemoteDevice, source: RemoteProfileDialog.Send,
             name: String, resources: Boolean) = submit(app) {
        try {
            controlCheck(!remote.router || !resources && validOpenWrtName(name), "invalid")
            if (resources) app.sendRemoteCopy(remote, requireNotNull(page).view, requireNotNull(source.local))
            else app.sendRemoteYaml(remote, source.local, source.uri, name)
        } catch (e: DeviceControlFailure) {
            if (e.code != "invalid") throw e
            error = if (remote.router) R.string.openwrt_profile_error
                else if (resources) R.string.backup_error else R.string.import_failed
            return@submit
        } catch (e: IllegalArgumentException) {
            error = when (e) {
                is EncryptedProfile -> R.string.concord_encrypted
                is BackupPathException -> R.string.backup_path_error
                else -> if (remote.router) R.string.openwrt_profile_error
                    else if (resources) R.string.backup_error else R.string.import_failed
            }
            return@submit
        }
        changed(app, remote, app.getString(R.string.remote_profile_added))
    }

    fun subscribe(app: Context, remote: RemoteDevice, url: String) = submit(app) {
        controlCheck(!remote.router, "openwrt")
        app.remoteFiles { dir ->
            val source = File(dir, "source")
            source.writeBytes(url.encodeToByteArray(throwOnInvalidSequence = true))
            remote.profileCall("subscribe", input = source)
        }
        changed(app, remote, app.getString(R.string.remote_profile_added))
    }

    private fun ProfileInfo.target() = JSONObject().put("view", revision).put("id", id)

    fun command(app: Context, remote: RemoteDevice, p: ProfileInfo, action: String,
                name: String? = null, minutes: Int? = null) = submit(app) {
        if (remote.router && (action == "properties" || action == "delete")) {
            controlCheck(p.host == null && !p.active, "openwrt")
            if (action == "properties") controlCheck(name != null && validOpenWrtName(name) && minutes == 0, "invalid")
        }
        val args = p.target()
        if (name != null) args.put("name", name).put("minutes", minutes)
        remote.profileCall(action, args)
        changed(app, remote, app.getString(R.string.remote_profile_done))
    }

    fun open(app: Context, remote: RemoteDevice, p: ProfileInfo) = submit(app) {
        val text = app.remoteFiles { dir ->
            val file = File(dir, CONFIG)
            remote.profileCall("read", p.target(), output = file)
            remoteProfileText(file)
        }
        editor = ProfileTextDraft(p, if (remote.router && p.host != null) "subscription.yaml" else CONFIG, text)
    }

    fun save(app: Context, remote: RemoteDevice, draft: ProfileTextDraft, detach: Boolean): Boolean {
        if (!available || editor !== draft || remote.router && draft.profile.host != null ||
            !draft.acceptSave(detach)) return false
        draft.saving = true
        submit(app) {
            try {
                val contents = draft.text.text.toString()
                app.remoteFiles { dir ->
                    val file = File(dir, CONFIG)
                    file.writeBytes(contents.encodeToByteArray(throwOnInvalidSequence = true))
                    remoteProfileText(file)
                    remote.profileCall("write", draft.profile.target(), input = file)
                }
                draft.committed(draft.profile, contents)
            } catch (e: DeviceControlFailure) {
                if (e.code == "stale") draft.markConflict()
                throw e
            } finally {
                draft.saving = false
            }
            page = null
            fetch(remote)
        }
        return true
    }
}
