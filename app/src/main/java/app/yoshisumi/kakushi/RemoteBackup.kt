package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.compose.runtime.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

// Freeze the selected references before asking for a destination. A result
// from the system picker must never rebuild a request from the visible page.
internal class RemoteBackupPlan(val view: String, selected: Collection<String>, val resources: Boolean) {
    private val ids = selected.toList()
    val count get() = ids.size

    init {
        require(count in 1..MAX_PROFILES && ids.distinct().size == count)
    }

    fun args(): JSONObject = JSONObject().put("view", view).put("ids", JSONArray(ids)).put("resources", resources)
}

internal class RemoteBackupSelection(first: RemoteProfilePage, private val router: Boolean = false) {
    val view = first.view
    private val total = first.total
    var resources by mutableStateOf(!router)
    fun eligible(p: ProfileInfo) = !router || p.bytes in 1L..YAML_LIMIT.toLong()
    // Match the single-file records in pair_manage_archive.go, including
    // modified UTF-8 labels, without retaining rows from previous pages.
    private fun recordBytes(p: ProfileInfo): Long {
        if (!router) return 0L
        val out = DataOutputStream(ByteArrayOutputStream())
        out.writeUTF(p.name)
        out.writeInt(0)
        out.writeUTF(CONFIG)
        out.writeInt(p.bytes.toInt())
        out.writeUTF("")
        return p.bytes + out.size()
    }
    private fun records(page: RemoteProfilePage) = page.rows.filter(::eligible).associate { it.id to recordBytes(it) }
    private var selected by mutableStateOf(
        if (first.rows.size == total && total <= MAX_PROFILES) records(first) else emptyMap()
    )
    val ids get() = selected.keys
    // Three header ints; the router checks its reserve before the final empty UTF.
    val overLimit get() = router && 12L + selected.values.sum() - 2 > BACKUP_LIMIT - 64
    val canSave get() = ids.isNotEmpty() && !overLimit

    init { require(first.idle && total > 0) }

    fun accepts(page: RemoteProfilePage) = page.idle && page.view == view && page.total == total

    fun toggle(page: RemoteProfilePage, id: String) {
        if (!accepts(page)) return
        val item = page.rows.firstOrNull { it.id == id && eligible(it) } ?: return
        if (id in ids) selected = selected - id
        else if (ids.size < MAX_PROFILES) selected = selected + (id to recordBytes(item))
    }

    fun togglePage(page: RemoteProfilePage) {
        if (!accepts(page)) return
        val visible = records(page)
        val combined = selected + visible
        if (ids.containsAll(visible.keys)) selected = selected - visible.keys
        else if (combined.size <= MAX_PROFILES) selected = combined
    }

    fun plan(): RemoteBackupPlan {
        require(canSave)
        return RemoteBackupPlan(view, ids, resources && !router)
    }
}

internal suspend fun <T> Context.remoteFiles(block: suspend CoroutineScope.(File) -> T): T =
    withContext(Dispatchers.IO) {
        withRemoteWork(noBackupFilesDir) { dir -> coroutineScope { block(dir) } }
    }

internal suspend fun RemoteDevice.profileCall(
    action: String, args: JSONObject = JSONObject(), input: File? = null, output: File? = null,
): JSONObject = withContext(Dispatchers.Main.immediate) {
    call("profiles.$action", args, input, output)
}

internal class BackupPickerUnavailable : Exception()

// Only the random registry key can outlive the process. A recreated Activity
// reattaches to this request; no launcher or Activity is held by the ViewModel.
internal class RemoteBackupDestination<T : Any> {
    val id = "remote-backup-${UUID.randomUUID()}"
    private val result = CompletableDeferred<T?>()
    private var launched = false
    private var waiting = false

    // Launch and delivery are serialized on the main thread.
    fun launchOnce(): Boolean {
        if (launched || !result.isActive) return false
        launched = true
        return true
    }

    fun deliver(value: T?) = launched && result.complete(value)
    fun unavailable() = result.completeExceptionally(BackupPickerUnavailable())
    fun cancel() = result.cancel()
    suspend fun await(): T? {
        check(!waiting)
        waiting = true
        return try { result.await() } finally { cancel() }
    }
}

// Called inside the IO lease. Failure to remove the private plaintext is a
// preparation failure too: never open the external picker in that case.
internal suspend fun prepareRemoteBackup(
    dir: File, key: CharArray, download: suspend (File) -> Unit,
): File {
    val plain = File(dir, "payload")
    val encrypted = File(dir, "archive")
    try {
        currentCoroutineContext().ensureActive()
        download(plain)
        currentCoroutineContext().ensureActive()
        protectBackup(plain, encrypted, key, true)
    } finally {
        key.fill('\u0000')
    }
    check(plain.delete())
    currentCoroutineContext().ensureActive()
    return encrypted
}

internal fun copyRemoteBackup(
    archive: File, destinationSize: Long, out: OutputStream, checkActive: () -> Unit,
) {
    require(destinationSize == 0L)
    var left = archive.length()
    require(left in 1L..BACKUP_LIMIT.toLong())
    val buffer = ByteArray(32 * 1024)
    archive.inputStream().use { input ->
        while (left > 0) {
            checkActive()
            val count = input.read(buffer, 0, minOf(left.toInt(), buffer.size))
            check(count > 0)
            checkActive()
            out.write(buffer, 0, count)
            left -= count
        }
        checkActive()
        check(input.read() == -1)
        out.flush()
        checkActive()
    }
}

// CancellationSignal only covers opening the descriptor. While a provider
// blocks in write/flush/sync, notify it of the incomplete write from another
// IO worker. Leave the scope (and close the stream) only after that worker exits.
internal suspend fun withBackupOutput(abort: () -> Unit, write: () -> Unit) = coroutineScope {
    val owner = coroutineContext.job
    val failed = AtomicBoolean()
    fun incomplete() {
        if (failed.compareAndSet(false, true)) runCatching(abort)
    }
    val guard = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { if (owner.isCancelled) incomplete() }
    }
    try {
        ensureActive()
        write()
        ensureActive()
    } catch (e: Exception) {
        incomplete()
        ensureActive()
        throw e
    } finally {
        guard.cancel()
    }
}

// ACTION_CREATE_DOCUMENT normally returns a new file. Refuse a nonempty
// or unverifiable destination even if a provider returns one unexpectedly.
internal suspend fun Context.writeRemoteBackup(archive: File, uri: Uri) = coroutineScope {
    require(uri.scheme == "content" && DocumentsContract.isDocumentUri(this@writeRemoteBackup, uri))
    val signal = CancellationSignal()
    val owner = coroutineContext.job
    val guard = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { if (owner.isCancelled) signal.cancel() }
    }
    try {
        ensureActive()
        // "rw" opens without truncation. Never retry in a destructive mode.
        requireNotNull(contentResolver.openFileDescriptor(uri, "rw", signal)).use { descriptor ->
            val size = descriptor.statSize
            require(size == 0L)
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                // Never resolve a path or delete the returned document.
                withBackupOutput({ descriptor.closeWithError("Backup incomplete") }) {
                    copyRemoteBackup(archive, size, output) { ensureActive() }
                    descriptor.fileDescriptor.sync()
                }
            }
        }
    } finally {
        guard.cancel()
    }
}

internal suspend fun Context.restoreRemoteBackup(
    remote: RemoteDevice, view: String, uri: Uri, key: CharArray,
): Int = remoteFiles { dir ->
    require(uri.scheme == "content")
    val plain = File(dir, "payload")
    val encrypted = File(dir, "archive")
    try {
        requireNotNull(contentResolver.openInputStream(uri)).use { stream ->
            encrypted.outputStream().use { stream.copyBounded(it, BACKUP_LIMIT) { ensureActive() } }
        }
        protectBackup(encrypted, plain, key, false)
        ensureActive()
        remote.profileCall("restore", JSONObject().put("view", view), input = plain).getInt("count")
    } finally {
        key.fill('\u0000')
    }
}

internal suspend fun Context.sendRemoteYaml(
    remote: RemoteDevice, profile: ProfileInfo?, uri: Uri?, name: String,
) = remoteFiles { dir ->
    val yaml = File(dir, CONFIG)
    val limit = if (remote.router) OPENWRT_YAML_LIMIT else YAML_LIMIT
    fun copy(stream: java.io.InputStream) {
        stream.use { yaml.outputStream().use { out -> stream.copyBounded(out, limit) { ensureActive() } } }
    }
    if (profile != null) {
        val store = profileStore()
        store.snapshot {
            val metadata = store.composite(profile)
            if (metadata == null) copy(store.openForExport(profile, CONFIG))
            else {
                val plan = ComposeProfilePlan.decode(metadata)
                store.checkCompositeSources(plan.sources, profile)
                generateComposite(plan.encode()) { copy(it.inputStream()) }
            }
        }
    } else {
        require(uri != null && uri.scheme == "content")
        copy(requireNotNull(contentResolver.openInputStream(uri)))
    }
    checkProfile(yaml)
    ensureActive()
    remote.profileCall("add", JSONObject().put("name", name), input = yaml)
}

// A full single-profile copy uses the same bounded records and validation as
// restore. Both stores must grant their normal offline leases.
internal suspend fun Context.sendRemoteCopy(remote: RemoteDevice, view: String, profile: ProfileInfo) =
    remoteFiles { dir ->
        val file = File(dir, "payload")
        profileStore().writeBackup(file, listOf(profile), null, true, this@sendRemoteCopy::generateComposite)
        ensureActive()
        remote.profileCall("restore", JSONObject().put("view", view), input = file)
    }
