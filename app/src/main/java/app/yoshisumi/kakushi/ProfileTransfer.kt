package app.yoshisumi.kakushi

import java.io.InputStream
import java.io.OutputStream

// A picker may outlive the Activity. Keep the document contents, subscription
// metadata, URI and editor draft out of the saved state.
internal data class ProfileTransfer(
    val id: String, val revision: String, val path: String, val kind: Kind,
) {
    // Keep existing picker state compatible. History never names a browsable file.
    enum class Kind(val tag: String) { UPLOAD("true"), EXPORT("false"), PREVIOUS("previous") }

    constructor(p: ProfileInfo, path: String, upload: Boolean) :
        this(p.id, p.revision, path, if (upload) Kind.UPLOAD else Kind.EXPORT)

    val exportName get() = if (kind == Kind.PREVIOUS) "config-previous.bin" else path.substringAfterLast('/')

    fun save() = listOf(id, revision, path, kind.tag)

    fun resolve(store: ProfileStore, uploading: Boolean): ProfileInfo {
        if ((kind == Kind.UPLOAD) != uploading || (kind == Kind.PREVIOUS && path.isNotEmpty()))
            throw ProfileConflict()
        return store.revision(id, revision)
    }

    fun export(store: ProfileStore, destination: () -> OutputStream) =
        export(store, {}, destination)

    fun export(store: ProfileStore, checkActive: () -> Unit, destination: () -> OutputStream) {
        checkActive()
        val original = resolve(store, uploading = false)
        checkActive()
        val source = if (kind == Kind.PREVIOUS) store.openPreviousForExport(original)
            else store.openForExport(original, path)
        source.use { input ->
            // Both snapshots can block. Opening "wt" may already truncate the document.
            checkActive()
            destination().use { output ->
                val buffer = ByteArray(32768)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    checkActive()
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    fun upload(store: ProfileStore, name: () -> String, source: () -> InputStream) =
        upload(store, name, {}, source)

    fun upload(store: ProfileStore, name: () -> String, checkActive: () -> Unit, source: () -> InputStream) {
        checkActive()
        val original = resolve(store, uploading = true)
        checkActive()
        val leaf = name()
        checkActive()
        require(validLeaf(leaf))
        val target = if (path.isEmpty()) leaf else "$path/$leaf"
        source().use {
            checkActive()
            store.write(original, target, it, create = true, checkActive = checkActive)
        }
    }

    companion object {
        fun previous(p: ProfileInfo) = ProfileTransfer(p.id, p.revision, "", Kind.PREVIOUS)

        fun restore(saved: List<String>): ProfileTransfer? {
            if (saved.size != 4) return null
            val kind = Kind.entries.find { it.tag == saved[3] } ?: return null
            val path = saved[2]
            if (path.isEmpty()) {
                if (kind == Kind.EXPORT) return null
            } else if (kind == Kind.PREVIOUS || !path.split('/').all(::validLeaf)) return null
            return ProfileTransfer(saved[0], saved[1], path, kind)
        }
    }
}
