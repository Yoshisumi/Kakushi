package app.yoshisumi.kakushi

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.*
import org.json.JSONObject

// Separate request type: never send a new envelope (let alone a file) to a
// legacy command handler. One authenticated socket, one action, no replay.
internal const val MANAGE_DEVICE = 0x4b500103
internal const val MANAGEMENT_FRAME = 384 * 1024
internal const val MANAGEMENT_TIMEOUT = 10 * 60_000L
private const val MAX_TRANSFER = 256 * 1024 * 1024
private val remoteErrors = setOf("busy", "stale", "local", "profile", "timeout", "offline", "invalid", "denied", "failed")

// These imports can spend a long time validating a complete upload. A controller
// that has already left the screen must not cause a merge or a replacement.
private fun requiresCommit(op: String) = op == "profiles.restore" || op == "settings.install"

internal fun canManage(original: DevicePeer?, current: DevicePeer?) =
    original != null && original === current && original.endpoint == null && original.fullAccess

private fun uploadLimit(op: String): Int = when (op) {
    "profiles.add" -> YAML_LIMIT
    "profiles.write" -> EDIT_LIMIT
    "profiles.subscribe" -> 32 * 1024
    "profiles.restore" -> BACKUP_LIMIT
    "settings.install" -> REMOTE_GEO_LIMIT
    else -> 0
}

private fun downloadLimit(op: String) = when (op) {
    "profiles.read" -> EDIT_LIMIT
    "profiles.backup" -> BACKUP_LIMIT
    else -> 0
}

internal fun remoteSize(size: Long, limit: Int): Int {
    controlCheck(if (limit == 0) size == 0L else size in 1L..minOf(limit, MAX_TRANSFER).toLong(), "invalid")
    return size.toInt()
}

private fun File?.sizeFor(limit: Int): Int {
    if (this != null) controlCheck(limit > 0 && isFile && canonicalFile == absoluteFile, "invalid")
    return remoteSize(this?.length() ?: 0L, limit)
}

private fun JSONObject.sizeFor(limit: Int): Int {
    val size = opt("bytes") as? Int ?: throw DeviceControlFailure("invalid")
    return remoteSize(size.toLong(), limit)
}

private suspend fun streamPayload(
    source: InputStream, sink: OutputStream, size: Int, current: () -> Boolean,
) {
    val context = currentCoroutineContext()
    var left = size
    val buffer = ByteArray(minOf(32 * 1024, size))
    while (left > 0) {
        context.ensureActive()
        controlCheck(current(), "denied")
        val count = source.read(buffer, 0, minOf(left, buffer.size))
        if (count <= 0) throw EOFException()
        context.ensureActive()
        controlCheck(current(), "denied")
        sink.write(buffer, 0, count)
        left -= count
    }
    sink.flush()
}

private suspend fun File.receive(source: InputStream, size: Int, current: () -> Boolean) {
    // Both endpoints supply fresh paths in their own leased private directory.
    // Never truncate or delete a caller's pre-existing file on an error.
    controlCheck(absoluteFile == canonicalFile && createNewFile(), "invalid")
    try {
        outputStream().use { streamPayload(source, it, size, current) }
        currentCoroutineContext().ensureActive()
        controlCheck(current(), "denied")
    } catch (e: Exception) {
        delete()
        throw e
    }
}

internal fun DataOutputStream.remoteFailure(reason: String) =
    deviceFrame(JSONObject().put("error", reason.takeIf { it in remoteErrors } ?: "failed"))

private fun DataInputStream.managementReply(afterCommit: Boolean = false): JSONObject {
    val reply = deviceFrame(MANAGEMENT_FRAME)
    if (reply.has("error")) {
        val reason = (reply.opt("error") as? String)?.takeIf { it in remoteErrors && reply.length() == 1 }
        if (afterCommit && (reason == null || reason == "timeout")) throw DeviceControlFailure("unconfirmed")
        throw DeviceControlFailure(reason ?: "failed")
    }
    return reply
}

private fun JSONObject.isReceiptFor(op: String): Boolean {
    if (length() != 2 || opt("bytes") != 0) return false
    val data = optJSONObject("data") ?: return false
    if (data.length() != 1) return false
    return when (op) {
        "profiles.restore" -> (data.opt("count") as? Int ?: 0) in 1..MAX_PROFILES
        "settings.install" -> data.opt("restart") is Boolean
        else -> false
    }
}

internal suspend fun DeviceChannel.requestRemote(
    op: String, args: JSONObject, upload: File?, download: File?, current: () -> Boolean,
): JSONObject {
    val size = upload.sizeFor(uploadLimit(op))
    val limit = downloadLimit(op)
    controlCheck((download != null) == (limit > 0) && download?.exists() != true, "invalid")
    val source = DataInputStream(input)
    val sink = DataOutputStream(output)
    currentCoroutineContext().ensureActive()
    controlCheck(current(), "denied")
    sink.writeInt(MANAGE_DEVICE)
    sink.deviceFrame(JSONObject().put("op", op).put("args", args).put("bytes", size), MANAGEMENT_FRAME)
    if (upload != null) {
        // Do not transmit a profile or database until the authenticated peer
        // has explicitly accepted THIS operation and its declared size.
        val ready = source.managementReply()
        controlCheck(ready.length() == 1 && ready.opt("ready") == true, "invalid")
        upload.inputStream().use { streamPayload(it, sink, size, current) }
    }
    val reply = if (requiresCommit(op)) {
        val prepared = source.managementReply()
        controlCheck(prepared.length() == 1 && prepared.opt("validated") == true, "invalid")
        currentCoroutineContext().ensureActive()
        controlCheck(current(), "denied")
        // This acknowledgement is the point of no return. Never retry the
        // operation when the following final receipt is ambiguous.
        try {
            sink.writeBoolean(true)
            sink.flush()
            source.managementReply(afterCommit = true).also { controlCheck(it.isReceiptFor(op), "unconfirmed") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DeviceControlFailure) {
            throw e
        } catch (_: Exception) {
            throw DeviceControlFailure("unconfirmed")
        }
    } else source.managementReply()
    val bytes = reply.sizeFor(limit)
    val data = reply.optJSONObject("data")
    controlCheck(reply.length() == 2 && data != null, "invalid")
    currentCoroutineContext().ensureActive()
    controlCheck(current(), "denied")
    download?.receive(source, bytes, current)
    return checkNotNull(data)
}

// Called after the TLS identity, inbound direction and non-legacy grant have
// all been checked. The command mutex is held only by perform(), so an upload
// never stops the local user from revoking the grant.
internal suspend fun DeviceChannel.serveRemote(
    base: File, current: () -> Boolean, ready: () -> Unit, abort: () -> Unit = input::close,
    commandTimeout: Long = 145_000L,
    perform: suspend (String, JSONObject, File?, File, () -> Unit) -> JSONObject,
) {
    val source = DataInputStream(input)
    val sink = DataOutputStream(output)
    var responding = false
    try {
        controlCheck(current(), "denied")
        val request = source.deviceFrame(MANAGEMENT_FRAME)
        val op = request.opt("op") as? String ?: throw DeviceControlFailure("invalid")
        val args = request.optJSONObject("args") ?: throw DeviceControlFailure("invalid")
        controlCheck(request.length() == 3 && op.length <= 40, "invalid")
        val size = request.sizeFor(uploadLimit(op))
        withRemoteWork(base) { dir ->
            val upload = File(dir, "input").takeIf { size > 0 }
            val download = File(dir, "output")
            when {
                op.startsWith("profiles.") -> RemoteProfileRequest(op, args, upload)
                op.startsWith("settings.") -> remoteEdit(op, args, upload != null)
                else -> controlCheck(validToolRequest(op, args), "invalid")
            }
            controlCheck(current(), "denied")
            ready()
            if (upload != null) {
                sink.deviceFrame(JSONObject().put("ready", true))
                upload.receive(source, size, current)
            }
            currentCoroutineContext().ensureActive()
            controlCheck(current(), "denied")
            var acknowledged = false
            val data = withTimeoutOrNull(commandTimeout) {
                val command = coroutineContext.job
                perform(op, args, upload, download) {
                    // On IO, after validation but before taking a publication lock.
                    // The command deadline is shorter than the transport deadline.
                    // Closing the raw socket unblocks even a partial TLS record.
                    check(requiresCommit(op) && !acknowledged)
                    val guard = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { if (command.isCancelled) runCatching(abort) }
                    }
                    try {
                        command.ensureActive()
                        controlCheck(current(), "denied")
                        sink.deviceFrame(JSONObject().put("validated", true))
                        controlCheck(source.readUnsignedByte() == 1, "denied")
                    } finally {
                        guard.cancel()
                        command.ensureActive()
                    }
                    controlCheck(current(), "denied")
                    acknowledged = true
                }
            } ?: throw DeviceControlFailure("timeout")
            check(acknowledged == requiresCommit(op))
            val body = download.takeIf { it.exists() }
            val bytes = body.sizeFor(downloadLimit(op))
            val reply = JSONObject().put("data", data).put("bytes", bytes)
            controlCheck(reply.toString().encodeToByteArray().size <= MANAGEMENT_FRAME, "failed")
            currentCoroutineContext().ensureActive()
            controlCheck(current(), "denied")
            responding = true
            sink.deviceFrame(reply, MANAGEMENT_FRAME)
            body?.inputStream()?.use { streamPayload(it, sink, bytes, current) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Never append a JSON error to an incomplete file or return exception
        // text (which could contain a URL, address or config fragment).
        if (responding || !current()) throw e
        sink.remoteFailure(when (e) {
            is DeviceControlFailure -> e.code
            is ProfileBusy -> "busy"
            is ProfileConflict -> "stale"
            is IllegalArgumentException -> "invalid"
            else -> "failed"
        })
    }
}
