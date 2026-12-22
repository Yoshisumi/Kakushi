package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileDraftExportTest {
    @get:Rule val temp = TemporaryFolder()

    private suspend fun CoroutineScope.conflict(ops: ProfileOperations): ProfileStore {
        val store = ProfileStore(temp.root) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val original = store.list().single()
        ops.openEditor(store, original, CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val draft = checkNotNull(ops.editor)
        draft.text.edit { append("\r\n# 𠮷") }
        ops.submit { throw ProfileConflict() } // A conflict in another operation is unrelated.
        draft.requestExport()
        assertNull(draft.prompt)
        ops.error = null
        store.write(original, CONFIG, "mode: direct".byteInputStream(), false)
        val state = Dashboard().apply { phase = "idle" }
        assertTrue(ops.saveEditor(store, state, draft))
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.p_changed, ops.error)
        ops.error = null
        assertTrue(draft.conflicted)
        assertEquals(original, draft.profile)
        assertFalse(ops.saveEditor(store, state, draft))
        return store
    }

    private fun ProfileTextDraft.launchPicker(): ProfileDraftExport {
        requestExport()
        assertEquals(EditorPrompt.EXPORT, prompt)
        assertTrue(confirmExport())
        assertFalse(confirmExport())
        return checkNotNull(export).also { assertTrue(it.launchOnce()) }
    }

    @Test fun snapshotSurvivesReattachmentAndExportsOnceWithoutRebasing() = runBlocking {
        val ops = ProfileOperations(this)
        val store = conflict(ops)
        val draft = checkNotNull(ops.editor)
        val original = draft.profile
        draft.text.edit { append("空\n") }
        val request = draft.launchPicker()
        assertFalse(checkNotNull(ops.editor?.export).launchOnce())
        assertFalse(draft.requestBack())
        ops.dismissEditor(draft)
        assertSame(draft, ops.editor)
        draft.text.edit {
            append("ignored")
            with(draft.input) { transformInput() }
        }
        val bytes = ByteArrayOutputStream()
        val main = Thread.currentThread()
        // A memory stream can finish before exportResult returns. Hold the
        // provider open for the duplicate callback and in-flight assertions.
        val release = CountDownLatch(1)
        try {
            ops.exportResult(request, open = {
                assertNotSame(main, Thread.currentThread())
                check(release.await(5, TimeUnit.SECONDS))
                bytes
            })
            assertTrue(ops.busy)
            assertFalse(draft.editable)
            ops.exportResult(request, open = { error("duplicate") })
        } finally {
            release.countDown()
        }
        coroutineContext.job.children.toList().joinAll()
        assertFalse(ops.busy)
        assertArrayEquals("mode: rule\r\n# 𠮷空\n".encodeToByteArray(), bytes.toByteArray())
        assertEquals(true, draft.takeExportFeedback())
        assertNull(draft.takeExportFeedback())
        assertTrue(draft.editable && draft.dirty && !draft.saved)
        assertEquals(original, draft.profile)
        assertEquals("mode: direct", store.read(store.list().single(), CONFIG))
        assertNull(ops.error)
    }

    @Test fun cancelRetryAndStaleResultsNeverSelectADifferentTarget() = runBlocking {
        val ops = ProfileOperations(this)
        conflict(ops)
        val draft = checkNotNull(ops.editor)
        draft.requestExport()
        assertTrue(draft.dismissPrompt(EditorPrompt.EXPORT))
        assertFalse(draft.confirmExport())
        val first = draft.launchPicker()
        ops.exportResult(first, null)
        assertNull(draft.takeExportFeedback())
        assertTrue(draft.editable)
        val second = draft.launchPicker()
        assertNotEquals(first.key, second.key)
        var opened = false
        ops.exportResult(first, open = { opened = true; ByteArrayOutputStream() })
        ProfileOperations(this).exportResult(second, open = { opened = true; ByteArrayOutputStream() })
        assertSame(second, draft.export)
        ops.exportResult(second, null, failed = true)
        assertEquals(false, draft.takeExportFeedback())
        assertTrue(draft.dirty && draft.editable)
        assertFalse(opened)
    }

    @Test fun providerCloseFailureKeepsDraftAndAllowsNewConfirmation() = runBlocking {
        val ops = ProfileOperations(this)
        conflict(ops)
        val draft = checkNotNull(ops.editor)
        val request = draft.launchPicker()
        ops.exportResult(request, open = {
            object : ByteArrayOutputStream() {
                override fun close() { throw IOException() }
            }
        })
        coroutineContext.job.children.toList().joinAll()
        assertEquals(false, draft.takeExportFeedback())
        assertNull(ops.error)
        assertFalse(ops.busy)
        assertTrue(draft.editable && draft.dirty)
        assertEquals("mode: rule\r\n# 𠮷", draft.text.text.toString())
        ops.exportResult(draft.launchPicker(), null)
        assertTrue(draft.editable)
    }

    @Test fun remotePickerAcceptsOnlyItsOriginalDraftAndReleasesItAfterExport() = runBlocking {
        val original = ProfileOperations(this)
        conflict(original)
        val draft = checkNotNull(original.editor)
        val remote = ProfileTextDraft(draft.profile, CONFIG, "mode: rule")
        remote.text.edit { append("\n# remote") }
        remote.markConflict()
        val request = remote.launchPicker()
        val jobs = ProfileOperations(this)
        val bytes = ByteArrayOutputStream()
        jobs.exportResult(request, { error("other draft") }, owner = draft)
        original.exportResult(request, { error("wrong owner") }, owner = remote)
        assertSame(request, remote.export)
        jobs.exportResult(request, { bytes }, owner = remote)
        jobs.exportResult(request, { error("duplicate") }, owner = remote)
        coroutineContext.job.children.toList().joinAll()
        assertEquals("mode: rule\n# remote", bytes.toString("UTF-8"))
        assertTrue(remote.editable && remote.dirty)
        assertNull(remote.export)
        assertEquals(true, remote.takeExportFeedback())
        jobs.exportResult(remote.launchPicker(), null, owner = remote)
        assertTrue(remote.editable)
    }
}
