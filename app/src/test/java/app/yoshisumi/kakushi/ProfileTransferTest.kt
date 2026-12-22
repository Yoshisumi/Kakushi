package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }

    @Test fun cancellationAfterNameQuerySkipsSourceAndAtRenameRestoresRevision() {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val p = store.list().single()
        val upload = ProfileTransfer(p, "", true)
        val job = Job()
        assertThrows(CancellationException::class.java) {
            upload.upload(store, { job.cancel(); "data" }, { job.ensureActive() }) {
                error("cancelled upload opened source")
            }
        }
        val journal = temp.root.resolve("profiles/.transaction")
        assertThrows(CancellationException::class.java) {
            upload.upload(store, { "data" }, checkActive = {
                if (journal.resolve("ready").isFile) {
                    assertTrue(journal.resolve("incoming").isFile)
                    assertTrue(journal.resolve("old-0").isFile)
                    throw CancellationException()
                }
            }) { "new".byteInputStream() }
        }
        assertFalse(journal.exists())
        assertEquals(p, store.list().single())
        assertFalse(store.resolve(p, "data").exists())
    }

    @Test fun recreatePickerWithOnlyTheOriginalDocumentAndRevision() {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Online", "https://source.invalid/") }
        val p = store.list().single()
        val export = ProfileTransfer(p, CONFIG, upload = false)
        assertEquals(listOf(p.id, p.revision, CONFIG, "false"), export.save())
        val restored = requireNotNull(ProfileTransfer.restore(export.save()))
        assertEquals(p, restored.resolve(store, uploading = false))
        assertThrows(ProfileConflict::class.java) { restored.resolve(store, uploading = true) }
        store.write(p, CONFIG, "mode: global".byteInputStream(), false)
        assertThrows(ProfileConflict::class.java) { restored.resolve(store, uploading = false) }
    }

    @Test fun restoredUploadNeverFollowsTheCurrentSelectionOrReusesADeletedId() {
        fun install() = store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Same name") }
        install()
        val p = store.list().single()
        val root = ProfileTransfer(p, "", upload = true)
        val nested = root.copy(path = "rules/private")
        install()
        val restored = requireNotNull(ProfileTransfer.restore(root.save()))
        assertEquals(nested, ProfileTransfer.restore(nested.save()))
        val original = restored.resolve(store, uploading = true)
        assertEquals(p.id, original.id)
        assertFalse(original.active)
        store.delete(original)
        assertThrows(ProfileConflict::class.java) { restored.resolve(store, uploading = true) }
    }

    @Test fun invalidStateDoesNotStartATransfer() {
        assertNull(ProfileTransfer.restore(listOf("legacy", "", "a")))
        assertNull(ProfileTransfer.restore(listOf("legacy", "", "", "false")))
        assertNull(ProfileTransfer.restore(listOf("legacy", "", "../a", "true")))
        assertNull(ProfileTransfer.restore(listOf("legacy", "", "cache.db", "false")))
        assertNull(ProfileTransfer.restore(listOf("legacy", "", "a", "maybe")))
    }

    @Test fun cancelledExportClosesProviderAfterFirstChunk() {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val p = store.list().single()
        store.write(p, "data", ByteArray(100_000).inputStream(), true)
        val export = ProfileTransfer(store.list().single(), "data", false)
        val job = Job()
        var closed = false
        var writes = 0
        val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                super.write(b, off, len)
                writes++
                job.cancel()
            }
            override fun close() { closed = true }
        }
        assertThrows(CancellationException::class.java) {
            export.export(store, checkActive = { job.ensureActive() }) { output }
        }
        assertTrue(closed)
        assertEquals(1, writes)
        assertTrue(output.size() in 1 until 100_000)
    }

    @Test fun exportChecksRevisionBeforeTruncationAndPinsTheFileWhileCopying() {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val p = store.list().single()
        val export = ProfileTransfer(p, CONFIG, false)
        val bytes = ByteArrayOutputStream()
        export.export(store) {
            store.write(p, CONFIG, "mode: global".byteInputStream(), false)
            bytes
        }
        assertEquals("mode: rule", bytes.toString("UTF-8"))
        assertThrows(ProfileConflict::class.java) {
            export.export(store) { error("stale export opened destination") }
        }
    }

    @Test fun uploadCannotReplaceAnExistingFileOrFollowAnEditDuringThePickerRead() {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val p = store.list().single()
        val upload = ProfileTransfer(p, "", true)
        assertThrows(IllegalArgumentException::class.java) {
            upload.upload(store, { "../data" }) { error("invalid leaf opened source") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            upload.upload(store, { CONFIG }) { "mode: global".byteInputStream() }
        }
        assertEquals("mode: rule", store.read(p, CONFIG))
        assertThrows(ProfileConflict::class.java) {
            upload.upload(store, { "data" }) {
                store.edit(p, "Renamed", 0)
                "new".byteInputStream()
            }
        }
        assertFalse(store.resolve(p, "data").exists())
        assertThrows(ProfileConflict::class.java) {
            upload.upload(store, { error("stale upload queried name") }) { error("opened source") }
        }
    }
}
