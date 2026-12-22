package app.yoshisumi.kakushi

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileTextDraftTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store() = ProfileStore(temp.root) { "Legacy" }.also { store ->
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
    }

    @Test fun findIsLiteralAndWrapsInBothDirections() {
        val text = "a.*b 𠮷\nA.*B"
        val first = TextRange(0, 4)
        val last = TextRange(8, 12)
        assertEquals(first, findText(text, "a.*b", TextRange.Zero, false))
        assertEquals(last, findText(text, "a.*b", first, false))
        assertEquals(first, findText(text, "A.*B", last, false))
        assertEquals(last, findText(text, "a.*b", first, true))
        assertEquals(first, findText(text, "a.*b", TextRange(12, 8), true))
        assertEquals(TextRange(5, 7), findText(text, "𠮷", TextRange.Zero, true))
        assertNull(findText(text, "", first, true))
        assertNull(findText(text, "not found", last, false))
    }

    @Test fun selectionIsNotAnEditAndUndoRedoKeepTheDraft() = runBlocking {
        val store = store()
        val ops = ProfileOperations(this)
        val p = store.list().single()
        ops.openEditor(store, p, CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val draft = checkNotNull(ops.editor)
        draft.text.edit { selection = TextRange(0, 4) }
        assertFalse(draft.dirty)
        draft.text.edit { replace(6, 10, "global") }
        assertTrue(draft.dirty)
        draft.finding = true
        draft.query.edit { append("mode") }
        assertEquals(true, draft.find(false))
        assertEquals(TextRange(0, 4), draft.text.selection)
        assertFalse(draft.requestBack())
        assertFalse(draft.finding)
        assertNull(draft.prompt)
        assertTrue(draft.text.undoState.canUndo)
        draft.text.undoState.undo()
        assertFalse(draft.dirty)
        draft.text.undoState.redo()
        assertTrue(draft.dirty)
        assertFalse(draft.requestBack())
        assertEquals(EditorPrompt.DISCARD, draft.prompt)
        ops.openEditor(store, p, CONFIG)
        assertSame(draft, ops.editor)
        assertFalse(draft.toString().contains("mode:"))
        assertTrue(draft.dismissPrompt(EditorPrompt.DISCARD))
        assertTrue(draft.editable)
        assertFalse(draft.requestBack())
        assertTrue(draft.dismissPrompt(EditorPrompt.DISCARD, discard = true))
        assertTrue(draft.exiting)
        assertFalse(draft.editable)
        assertFalse(draft.requestBack())
    }

    @Test fun staleEditorCannotRebaseAfterRecreationOrOverwriteANewFile() = runBlocking {
        val store = store()
        val ops = ProfileOperations(this)
        val state = Dashboard().apply { phase = "idle" }
        val p = store.list().single()
        ops.openEditor(store, p, CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val draft = checkNotNull(ops.editor)
        draft.text.edit { replace(6, 10, "global") }
        store.write(p, CONFIG, "mode: direct".byteInputStream(), false)
        ops.saveEditor(store, state, draft)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.p_changed, ops.error)
        assertSame(draft, ops.editor)
        assertFalse(draft.saved)
        assertTrue(draft.dirty)
        val latest = store.list().single()
        assertEquals("mode: direct", store.read(latest, CONFIG))
        ops.dismissEditor(draft)
        ops.openEditor(store, latest, CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val next = checkNotNull(ops.editor)
        ops.dismissEditor(draft)
        assertSame(next, ops.editor)
        assertEquals("mode: direct", next.text.text.toString())
    }

    @Test fun editsArrivingAfterSubmitStayOpenAgainstExactlyThatCommit() = runBlocking {
        val store = store()
        val ops = ProfileOperations(this)
        val state = Dashboard()
        ops.openEditor(store, store.list().single(), CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val draft = checkNotNull(ops.editor)
        draft.text.edit { replace(6, 10, "global") }
        ops.saveEditor(store, state, draft)
        assertTrue(ops.busy)
        draft.text.edit { replace(6, 12, "direct") }
        Snapshot.withMutableSnapshot { state.phase = "idle" }
        coroutineContext.job.children.toList().joinAll()
        val first = store.list().single()
        assertEquals("mode: global", store.read(first, CONFIG))
        assertFalse(draft.saved)
        assertTrue(draft.dirty)
        assertEquals("mode: direct", draft.text.text.toString())
        assertEquals(first, draft.profile)
        ops.saveEditor(store, state, draft)
        coroutineContext.job.children.toList().joinAll()
        assertTrue(draft.saved)
        assertFalse(draft.dirty)
        assertEquals("mode: direct", store.read(store.list().single(), CONFIG))
    }

    @Test fun pathologicalLineCountsNeverReachTextLayout() = runBlocking {
        val store = store()
        val ops = ProfileOperations(this)
        store.write(store.list().single(), CONFIG, ("mode: rule" + "\n".repeat(400_000)).byteInputStream(), false)
        ops.openEditor(store, store.list().single(), CONFIG)
        coroutineContext.job.children.toList().joinAll()
        assertNull(ops.editor)
        assertEquals(R.string.editor_limit, ops.error)
    }

    @Test fun inputGuardHandlesPasteSplitCrLfAndPendingSaves() {
        val p = store().list().single()
        val full = "a" + "\r\n".repeat(EDIT_LINES - 1)
        assertTrue(full.withinEditorLines())
        assertFalse((full + "\u2028").withinEditorLines())
        val draft = ProfileTextDraft(p, CONFIG, full)
        fun insert(at: Int, value: String) {
            draft.text.edit {
                replace(at, at, value)
                with(draft.input) { transformInput() }
            }
        }
        insert(2, "x")
        insert(0, "\n".repeat(400_000))
        insert(0, "x".repeat(EDIT_LIMIT))
        assertFalse(draft.dirty)
        draft.saving = true
        insert(0, "ignored")
        assertFalse(draft.dirty)
        assertFalse(draft.requestBack())
        draft.saving = false
        insert(0, "ok")
        assertEquals("ok$full", draft.text.text.toString())
    }

    private fun ProfileTextDraft.inputEdit(change: TextFieldBuffer.() -> Unit) {
        text.edit {
            change()
            with(input) { transformInput() }
        }
    }

    @Test fun oversizedMultibytePasteSignalsLimitAndPreservesSelectionAndBody() = runBlocking {
        val draft = ProfileTextDraft(store().list().single(), CONFIG, "mode: rule")
        draft.text.edit { selection = TextRange(6, 10) }
        for (paste in listOf("空".repeat(180_000), "𠮷".repeat(EDIT_LIMIT / 4 + 1))) {
            val notice = async(start = CoroutineStart.UNDISPATCHED) { draft.overLimit.first() }
            draft.inputEdit { replace(6, 10, paste) }
            assertFalse(draft.dirty)
            assertEquals(TextRange(6, 10), draft.text.selection)
            assertFalse(draft.text.undoState.canUndo)
            withTimeout(2_000) { notice.await() }
        }
    }

    @Test fun mixedByteBoundarySurvivesUndoRedoAndRejectedInput() {
        val prefix = "a".repeat(EDIT_LIMIT - 9)
        val draft = ProfileTextDraft(store().list().single(), CONFIG, prefix)
        val full = prefix + "é空𠮷"
        assertEquals(EDIT_LIMIT, full.encodeToByteArray().size)
        draft.inputEdit { append("é空𠮷") }
        assertEquals(full, draft.text.text.toString())
        draft.inputEdit { append("x") }
        assertEquals(full, draft.text.text.toString())
        draft.text.undoState.undo()
        assertFalse(draft.dirty)
        draft.inputEdit { append("é空𠮷x") }
        assertFalse(draft.dirty)
        draft.text.undoState.redo()
        assertEquals(full, draft.text.text.toString())
        draft.inputEdit { replace(0, 1, "é") }
        assertEquals(full, draft.text.text.toString())
    }

    @Test fun imeChangesUseNetBytesAcrossDisjointRanges() {
        val tail = "a".repeat(EDIT_LIMIT - 6)
        val draft = ProfileTextDraft(store().list().single(), CONFIG, "x-𠮷$tail")
        draft.inputEdit {
            replace(2, 4, "é")
            replace(0, 1, "空")
        }
        assertEquals("空-é$tail", draft.text.text.toString())
        draft.inputEdit {
            replace(0, 1, "é")
            replace(2, 3, "𠮷")
        }
        assertEquals("空-é$tail", draft.text.text.toString())
    }

    @Test fun acceptedExitBlocksPendingImeTransactionsBeforeReadOnlyRecomposes() {
        val draft = ProfileTextDraft(store().list().single(), CONFIG, "mode: rule")
        assertTrue(draft.requestBack())
        assertTrue(draft.exiting)
        draft.text.edit {
            append("late input")
            with(draft.input) { transformInput() }
        }
        assertFalse(draft.dirty)
        assertEquals("mode: rule", draft.text.text.toString())
    }

    @Test fun compositeConfirmationBelongsToTheDraftAndSurvivesLosingTheDialog() = runBlocking {
        val store = store()
        val source = store.list().single()
        val plan = """{"sources":["${source.id}"]}"""
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Plan", composite = plan) }
        val p = store.list().single { it.composited }
        val ops = ProfileOperations(this)
        val state = Dashboard().apply { phase = "idle" }
        ops.openEditor(store, p, CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val draft = checkNotNull(ops.editor)
        draft.text.edit { replace(6, 10, "global") }
        ops.saveEditor(store, state, draft)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(EditorPrompt.DETACH, draft.prompt)
        assertEquals(plan, store.composite(p))
        assertTrue(draft.dismissPrompt(EditorPrompt.DETACH))
        assertFalse(ops.saveEditor(store, state, draft, confirmDetach = true))
        assertFalse(ops.saveEditor(store, state, draft))
        state.phase = "checking"
        assertTrue(ops.saveEditor(store, state, draft, confirmDetach = true))
        assertSame(draft, ops.editor)
        assertTrue(ops.busy)
        assertNull(draft.prompt)
        assertFalse(draft.editable)
        assertFalse(ops.saveEditor(store, state, draft, confirmDetach = true))
        // No callback after the old dialog's exit animation.
        Snapshot.withMutableSnapshot { state.phase = "idle" }
        coroutineContext.job.children.toList().joinAll()
        assertTrue(draft.saved)
        assertFalse(draft.profile.composited)
        assertEquals("mode: global", store.read(draft.profile, CONFIG))
        assertNull(ops.error)
    }

    @Test fun editorChecksEncodedByteLimitAndBusyStateBeforeSavingOnce() = runBlocking {
        val store = store()
        val ops = ProfileOperations(this)
        val state = Dashboard().apply { phase = "running" }
        val p = store.list().single()
        ops.openEditor(store, p, CONFIG)
        coroutineContext.job.children.toList().joinAll()
        val draft = checkNotNull(ops.editor)
        draft.text.edit { append("\n# " + "a".repeat(EDIT_LIMIT / 2)) }
        ops.saveEditor(store, state, draft)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.p_disconnect, ops.error)
        ops.error = null
        state.phase = "idle"
        draft.text.edit { replace(0, length, "name: " + "空".repeat(EDIT_LIMIT / 3)) }
        ops.saveEditor(store, state, draft)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.editor_limit, ops.error)
        assertEquals(p, store.list().single())
        ops.error = null
        draft.text.edit { replace(0, length, "mode: global") }
        ops.saveEditor(store, state, draft)
        ops.saveEditor(store, state, draft)
        coroutineContext.job.children.toList().joinAll()
        assertTrue(draft.saved)
        val saved = store.list().single()
        assertEquals("mode: global", store.read(saved, CONFIG))
        ops.saveEditor(store, state, draft)
        assertNull(ops.error)
        assertFalse(ops.busy)
        assertEquals(saved, store.list().single())
    }
}
