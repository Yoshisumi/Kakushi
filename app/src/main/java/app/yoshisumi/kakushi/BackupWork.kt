package app.yoshisumi.kakushi

import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val workName = Regex("""\.backup-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}""")
private val activeWork = mutableSetOf<File>()

// Serialize discovery and lease creation across app processes. Never hold this lock for a transfer.
private fun <T> coordinated(base: File, block: (File) -> T): T = synchronized(activeWork) {
    val root = base.canonicalFile
    val lock = File(root, ".backup-work.lock")
    check(root.isDirectory && lock.canonicalFile == lock.absoluteFile)
    RandomAccessFile(lock, "rw").channel.use { channel ->
        val held = channel.lock()
        try { block(root) } finally { held.release() }
    }
}

private fun removeWork(node: File) {
    if (node.canonicalFile == node.absoluteFile && node.isDirectory) {
        node.listFiles()?.forEach(::removeWork)
    }
    node.delete()
}

private fun sweep(root: File) {
    for (dir in root.listFiles().orEmpty()) {
        if (dir in activeWork || !workName.matches(dir.name)) continue
        try {
            if (dir.canonicalFile != dir.absoluteFile || !dir.isDirectory) continue
            val lease = File(dir, ".lease")
            if (!lease.exists()) {
                removeWork(dir) // Older builds and interrupted directory creation.
            } else if (lease.isFile && lease.canonicalFile == lease.absoluteFile) {
                RandomAccessFile(lease, "rw").channel.use { channel ->
                    val held = channel.tryLock() ?: return@use
                    try { removeWork(dir) } finally { held.release() }
                }
            }
        } catch (_: Exception) {
            // Leave an inaccessible or locked directory for the next sweep.
        }
    }
}

// Call on an IO thread with noBackupFilesDir. A failed startup sweep is retried on the next operation.
internal fun cleanupBackupWork(base: File) {
    try {
        coordinated(base, ::sweep)
    } catch (_: Exception) {
        // Startup must also work when private storage is temporarily unavailable.
    }
}

internal fun <T> withBackupWork(base: File, block: (File) -> T): T = leasedWork(base, block)

internal suspend fun <T> withRemoteWork(base: File, block: suspend (File) -> T): T =
    withContext(Dispatchers.IO) { leasedWork(base) { block(it) } }

private inline fun <T> leasedWork(base: File, block: (File) -> T): T {
    val (dir, channel) = coordinated(base) { root ->
        sweep(root)
        val work = File(root, ".backup-${UUID.randomUUID()}")
        check(work.mkdir())
        val opened = RandomAccessFile(File(work, ".lease"), "rw").channel
        try {
            opened.lock()
            activeWork.add(work)
            work to opened
        } catch (e: Exception) {
            opened.close()
            removeWork(work)
            throw e
        }
    }
    return try {
        block(dir)
    } finally {
        try {
            coordinated(base) { removeWork(dir) }
        } catch (_: Exception) {
            // Do not report a committed import or upload as failed because cleanup was interrupted.
        } finally {
            synchronized(activeWork) {
                activeWork.remove(dir)
                channel.close()
            }
        }
    }
}
