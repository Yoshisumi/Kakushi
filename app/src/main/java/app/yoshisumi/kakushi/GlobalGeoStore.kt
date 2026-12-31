package app.yoshisumi.kakushi

import java.io.DataInputStream
import java.io.File
import org.json.JSONObject

internal fun readGeoSource(base: File) = GlobalGeoStore(base).selectedSource()
internal fun saveGeoSource(base: File, source: GeoSource) = GlobalGeoStore(base).select(source)

// The service holds ProfileStore.snapshot while Go materializes its private
// copies. Use the same cross-process lock only for publication and reads.
internal class GlobalGeoStore(base: File) {
    private val basePath = base.absoluteFile
    private val root = base.canonicalFile
    internal val directory = root.resolve("global-geo")
    private val profiles by lazy { ProfileStore(root) { CONFIG } }
    private val sources = GeoSource.entries.map { it.id }
    private val selection = root.resolve("geo-source")

    private data class Pointer(val slot: Int, val source: String)

    // A dangling link may report both !exists() and an unchanged canonical
    // path. Check directory membership before treating a leaf as absent.
    private fun regular(file: File): Boolean {
        check(file.canonicalFile == file)
        if (file.name !in checkNotNull(file.parentFile?.list())) return false
        check(file.isFile)
        return true
    }

    private fun pointer(name: String): Pointer? {
        require(name in geoFiles)
        check(directory.canonicalFile == directory)
        if (!directory.exists()) {
            check(directory.name !in checkNotNull(root.list()))
            return null
        }
        val marker = directory.resolve("$name.current")
        if (!regular(marker) || marker.length() != 8L) return null
        val data = marker.readText()
        if (data.length != 8 || data[0] !in '0'..'1' || data[1] != ':' || data.substring(2) !in sources) return null
        return Pointer(data[0] - '0', data.substring(2))
    }

    private fun Pointer.database(name: String): File? {
        val file = directory.resolve("$slot-$name")
        return file.takeIf { regular(it) && it.length() in 1L..LIMIT.toLong() }
    }

    // A selection is a six-byte ID, never a URL. Stage it *before* changing
    // the database pointer. The pointer rename commits both: if the process
    // stops before the second rename, the exact slot and ID decide which
    // selection is live. Settle any such intent before a slot can be reused.
    private fun intent(name: String, slot: Int) = root.resolve("geo-source.$slot-$name")

    private fun File.choice(): GeoSource? {
        if (!regular(this) || length() != 6L) return null
        val id = readText()
        return GeoSource.entries.singleOrNull { it.id == id }
    }

    private fun resolveSelection(settle: Boolean): GeoSource? {
        val entries = checkNotNull(root.list())
        val pending = buildList {
            for (name in geoFiles) for (slot in 0..1) {
                if (intent(name, slot).name in entries) add(name to slot)
            }
        }
        check(pending.size <= 1)
        pending.singleOrNull()?.let { (name, slot) ->
            val file = intent(name, slot)
            val proposed = checkNotNull(file.choice())
            if (pointer(name) == Pointer(slot, proposed.id)) {
                if (settle) check(file.renameTo(selection))
                return proposed
            }
            if (settle) check(file.delete())
        }
        return selection.choice()
    }

    fun selectedSource(): GeoSource? = profiles.snapshot { resolveSelection(settle = false) }

    fun select(source: GeoSource) = profiles.snapshot {
        if (resolveSelection(settle = true) != source) writeChoice(selection, source.id) {}
    }

    private fun writeChoice(target: File, id: String, checkActive: () -> Unit) = withStagingFile { tmp ->
        tmp.outputStream().use { out ->
            out.write(id.encodeToByteArray())
            out.fd.sync()
        }
        checkActive()
        check(tmp.renameTo(target))
    }

    fun installed(): Map<String, GeoFile> = profiles.snapshot {
        buildMap {
            for (name in geoFiles) {
                val file = pointer(name)?.database(name) ?: continue
                put(name, GeoFile(name, file.length(), file.lastModified(), global = true))
            }
        }
    }

    fun source(name: String): String? = profiles.snapshot {
        pointer(name)?.takeIf { it.database(name) != null }?.source
    }

    fun open(name: String) = profiles.snapshot { checkNotNull(pointer(name)?.database(name)).inputStream() }

    private fun identical(a: File, b: File, checkActive: () -> Unit): Boolean {
        var remaining = a.length()
        if (remaining != b.length()) return false
        DataInputStream(a.inputStream()).use { left ->
            DataInputStream(b.inputStream()).use { right ->
                val x = ByteArray(32768)
                val y = ByteArray(x.size)
                while (remaining > 0) {
                    checkActive()
                    val n = minOf(remaining, x.size.toLong()).toInt()
                    left.readFully(x, 0, n)
                    right.readFully(y, 0, n)
                    if (!x.contentEquals(y)) return false
                    remaining -= n
                }
            }
        }
        return true
    }

    fun install(
        name: String, staged: File, source: String, selectSource: Boolean = false, checkActive: () -> Unit = {},
    ) {
        checkActive()
        require(name in geoFiles && source in sources)
        // Android may alias the app's private base. Resolve that alias only;
        // reject a linked leaf or a linked subdirectory.
        val input = if (staged.absoluteFile.parentFile == basePath) root.resolve(staged.name) else staged.absoluteFile
        require(input.parentFile == root && input.canonicalFile == input && input.isFile && input.length() in 1L..LIMIT.toLong())
        // Verify our own bounded copy. The caller retains its staging file.
        withStagingFile { candidate ->
            input.inputStream().use { bytes ->
                candidate.outputStream().use { out -> bytes.copyBounded(out, LIMIT, checkActive); out.fd.sync() }
            }
            checkActive()
            val result = ProfileBridge.query("verifyGeo", JSONObject().put("directory", candidate.path)
                .put("operation", name))
            checkActive()
            require(!result.has("error"))
            profiles.snapshot {
                checkActive()
                check(directory.canonicalFile == directory && (directory.isDirectory || directory.mkdir()))
                val selected = resolveSelection(settle = true)
                val changeSource = selectSource && selected?.id != source
                val current = pointer(name)
                val previous = current?.database(name)
                val same = previous != null && identical(candidate, previous, checkActive)
                checkActive()
                if (same && current?.source == source) {
                    if (changeSource) writeChoice(selection, source, checkActive)
                    return@snapshot
                }
                if (!same && previous != null && candidate.lastModified() <= previous.lastModified()) {
                    check(candidate.setLastModified(previous.lastModified() + 1))
                }
                publish(name, source, current, candidate.takeUnless { same }, changeSource, checkActive)
            }
        }
    }

    private fun withStagingFile(block: (File) -> Unit) = ProfileStaging.withOperation(root) { id ->
        val file = root.resolve(".composite-$id")
        check(file.canonicalFile == file && file.createNewFile())
        block(file)
    }

    // The outer snapshot pins the comparison until the marker is committed.
    // A source-only change keeps the current inode and modification time.
    private fun publish(
        name: String, source: String, current: Pointer?, replacement: File?, changeSource: Boolean,
        checkActive: () -> Unit,
    ) = profiles.publishSnapshot {
        checkActive()
        // Never write the referenced slot, even when it is empty or missing:
        // a cancelled repair must stay invisible.
        val slot = when {
            replacement == null -> checkNotNull(current).slot
            current?.slot == 0 -> 1
            else -> 0
        }
        val next = directory.resolve("$slot-$name")
        regular(next)
        withStagingFile { marker ->
            marker.outputStream().use { out ->
                out.write("$slot:$source".encodeToByteArray())
                out.fd.sync()
            }
            checkActive()
            if (replacement != null) check(replacement.renameTo(next))
            val pending = if (changeSource) intent(name, slot) else null
            var committed = false
            try {
                if (pending != null) writeChoice(pending, source, checkActive)
                checkActive()
                committed = marker.renameTo(directory.resolve("$name.current"))
                check(committed)
            } finally {
                if (!committed) {
                    pending?.delete()
                    if (replacement != null) next.delete()
                }
            }
            // A failed cleanup is recoverable, not a failed installation.
            pending?.renameTo(selection)
            if (replacement != null && current != null) directory.resolve("${current.slot}-$name").delete()
        }
    }

    private companion object { const val LIMIT = 128 shl 20 }
}
