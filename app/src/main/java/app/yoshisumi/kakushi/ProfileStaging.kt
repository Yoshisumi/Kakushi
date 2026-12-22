package app.yoshisumi.kakushi

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.util.UUID

// Call both entry points on an IO thread with the app's private noBackupFilesDir.
internal object ProfileStaging {
    private const val ID = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
    private val generated = Regex("""\.(?:composite|preview)-($ID)""")
    // File.createTempFile used a decimal random number before operations had IDs.
    private val incoming = Regex("""\.incoming-($ID|[0-9]{1,20})\.tmp""")

    // POSIX may drop ALL process locks on this inode when any descriptor closes.
    // Share one channel, never unlink the lock file, and skip locally owned bytes.
    private class Owners(val channel: FileChannel) {
        val bytes = mutableSetOf<Long>()
    }
    private val owners = mutableMapOf<File, Owners>()

    private fun open(root: File): Owners {
        val file = File(root, ".profile-staging.lock")
        check(file.createNewFile() || (file.isFile && file.canonicalFile == file))
        return Owners(RandomAccessFile(file, "rw").channel)
    }

    private fun closeIfIdle(root: File, local: Owners) {
        if (local.bytes.isEmpty()) {
            owners.remove(root)
            local.channel.close()
        }
    }

    private fun acquire(root: File, id: String): FileLock? = synchronized(owners) {
        // Locks beyond EOF don't grow the file. A collision only defers a sweep
        // or makes a new operation choose a different UUID.
        val position = (id.hashCode() and Int.MAX_VALUE).toLong()
        val local = owners.getOrPut(root) { open(root) }
        if (position in local.bytes) return null
        try {
            local.channel.tryLock(position, 1L, false)?.also { local.bytes.add(position) }
        } finally {
            closeIfIdle(root, local)
        }
    }

    private fun release(root: File, lock: FileLock) = synchronized(owners) {
        val local = owners.getValue(root)
        try {
            lock.release()
        } finally {
            local.bytes.remove(lock.position())
            closeIfIdle(root, local)
        }
    }

    private fun bestEffort(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            // Retry at next startup; preserve the result of an already committed operation.
        }
    }

    private fun File.realDirectory() = isDirectory && canonicalFile == this
    private fun rootOf(base: File): File {
        val root = File(checkNotNull(base.absoluteFile.parentFile).canonicalFile, base.name)
        check(root.realDirectory())
        return root
    }

    private fun File.removeRegular() {
        if (isFile && canonicalFile == this) delete()
    }

    private fun finish(root: File, id: String, lock: FileLock) {
        try {
            bestEffort { File(root, ".composite-$id").removeRegular() }
            bestEffort {
                val preview = File(root, ".preview-$id")
                if (preview.realDirectory()) {
                    File(preview, "config.yaml").removeRegular()
                    preview.delete() // Only if empty. Never descend into other entries.
                }
            }
            bestEffort {
                val profiles = File(root, "profiles")
                if (profiles.realDirectory()) File(profiles, ".incoming-$id.tmp").removeRegular()
            }
        } finally {
            bestEffort { release(root, lock) }
        }
    }

    fun <T> withOperation(base: File, block: (id: String) -> T): T {
        val root = rootOf(base)
        repeat(8) {
            val id = UUID.randomUUID().toString()
            val lock = acquire(root, id) ?: return@repeat
            return try {
                block(id)
            } finally {
                finish(root, id, lock)
            }
        }
        error("Profile staging busy")
    }

    fun cleanup(base: File) = bestEffort {
        val root = rootOf(base)
        val ids = mutableSetOf<String>()
        for (name in root.list().orEmpty()) {
            generated.matchEntire(name)?.let { ids.add(it.groupValues[1]) }
        }
        val profiles = File(root, "profiles")
        bestEffort scan@{
            if (!profiles.realDirectory()) return@scan
            for (name in profiles.list().orEmpty()) {
                val id = incoming.matchEntire(name)?.groupValues?.get(1) ?: continue
                if (id.length == 36) ids.add(id)
                else bestEffort { File(profiles, name).removeRegular() }
            }
        }
        for (id in ids) bestEffort {
            acquire(root, id)?.let { finish(root, id, it) }
        }
    }
}
