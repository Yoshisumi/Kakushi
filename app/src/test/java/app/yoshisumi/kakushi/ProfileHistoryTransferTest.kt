package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileHistoryTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }
    private val age = "age-encryption.org/v1\n".encodeToByteArray() + byteArrayOf(0, -1, 42)
    private val plain = "mode: rule\r\n".encodeToByteArray()

    private fun install(current: ByteArray, previous: ByteArray): ProfileInfo {
        store.stage(plain.inputStream(), true) { store.install(it, "Local") }
        val p = store.list().single()
        store.resolve(p, CONFIG).writeBytes(current)
        temp.root.resolve("profiles/${p.id}.previous").writeBytes(previous)
        return store.list().single()
    }

    private fun checkExport(current: ByteArray, previous: ByteArray) {
        val p = install(current, previous)
        assertEquals(ProfileHistory.EXPORT, store.history(p))
        val saved = ProfileTransfer.previous(p).save()
        assertEquals(listOf(p.id, p.revision, "", "previous"), saved)
        val restored = requireNotNull(ProfileTransfer.restore(saved))
        assertThrows(ProfileConflict::class.java) { restored.resolve(store, uploading = true) }
        val main = ProfileTransfer(p, CONFIG, upload = false)
        assertNotEquals(main.exportName, restored.exportName)
        val output = ByteArrayOutputStream()
        restored.export(store) { output }
        assertArrayEquals(previous, output.toByteArray())
        output.reset()
        main.export(store) { output }
        assertArrayEquals(current, output.toByteArray())
    }

    @Test fun encryptedCurrentExportsPlainHistory() = checkExport(age, plain)
    @Test fun plainCurrentExportsBinaryHistory() = checkExport(plain, age)

    @Test fun historyRejectsPathsAndStaleRevisionsBeforeOpeningDestination() {
        val p = install(plain, age)
        for (path in listOf(CONFIG, "rules/data", "../${p.id}.previous")) {
            assertNull(ProfileTransfer.restore(listOf(p.id, p.revision, path, "previous")))
        }
        val request = ProfileTransfer.previous(p)
        store.edit(p, "Renamed", 0)
        assertThrows(ProfileConflict::class.java) {
            request.export(store) { error("stale export opened destination") }
        }
    }
}
