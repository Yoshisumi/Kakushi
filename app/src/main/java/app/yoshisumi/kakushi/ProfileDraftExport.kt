package app.yoshisumi.kakushi

import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// One immutable snapshot per confirmation. Only the opaque registry key may
// survive process death; a new draft never registers for an old result.
internal class ProfileDraftExport(private val contents: String) {
    val key = "draft-export-${UUID.randomUUID()}"
    private var launched = false
    private var consumed = false

    fun launchOnce(): Boolean {
        if (launched) return false
        launched = true
        return true
    }

    fun consume(): Boolean {
        if (!launched || consumed) return false
        consumed = true
        return true
    }

    suspend fun write(open: () -> OutputStream) = withContext(Dispatchers.IO) {
        val bytes = contents.encodeToByteArray(throwOnInvalidSequence = true)
        ensureActive()
        open().use {
            ensureActive()
            it.write(bytes)
        }
    }
}
