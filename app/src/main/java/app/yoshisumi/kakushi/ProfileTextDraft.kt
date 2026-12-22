package app.yoshisumi.kakushi

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext

// Compose measures the whole document even in a scrollable text field. A
// byte limit alone still permits half a million mostly empty layout lines.
internal const val EDIT_LINES = 32_768

private fun Char.hardBreak() = this == '\n' || this == '\r' || this == '\u0085' ||
    this == '\u2028' || this == '\u2029' || this == '\u000b' || this == '\u000c'

internal fun CharSequence.withinEditorLines(): Boolean {
    if (length < EDIT_LINES) return true
    var previous = '\u0000'
    var lines = 1
    for (i in indices) {
        val c = this[i]
        if (c.hardBreak() && !(c == '\n' && previous == '\r') && ++lines > EDIT_LINES) return false
        previous = c
    }
    return true
}

// A surrogate pair costs four bytes. Charging two per half keeps the sum
// additive even when an IME change boundary falls inside a pair. Saving
// still strictly validates UTF-16, including any unpaired surrogates.
private fun Char.utf8Cost() = when {
    code < 0x80 -> 1
    code < 0x800 || isSurrogate() -> 2
    else -> 3
}

private fun TextFieldBuffer.withinEditorBytes(): Boolean {
    if (length <= EDIT_LIMIT / 3) return true
    if (length > EDIT_LIMIT) return false
    // The loaded document and all undo states already fit. Skip counting
    // unchanged text for selection, deletion and non-growing replacements.
    val value = asCharSequence()
    if (length <= originalText.length) {
        var delta = 0
        for (i in 0 until changes.changeCount) {
            val old = changes.getOriginalRange(i)
            val new = changes.getRange(i)
            for (j in old.min until old.max) delta -= originalText[j].utf8Cost()
            for (j in new.min until new.max) delta += value[j].utf8Cost()
        }
        if (delta <= 0) return true
    }
    // Reserve one byte per remaining unit; stop as soon as even ASCII
    // cannot fit, or the worst case fits. Never allocate an encoded copy.
    var spare = EDIT_LIMIT - length
    for (i in value.indices) {
        spare -= value[i].utf8Cost() - 1
        if (spare < 0) return false
        if (spare >= 2 * (length - i - 1)) return true
    }
    return true
}

// Ordinary typing and cursor motion need no line recount.
private fun TextFieldBuffer.mayAddLines(): Boolean {
    for (i in 0 until changes.changeCount) {
        val start = changes.getOriginalRange(i).min
        if (start > 0 && originalText[start - 1] == '\r') return true // May split CRLF.
        val range = changes.getRange(i)
        for (j in range.min until range.max) if (charAt(j).hardBreak()) return true
    }
    return false
}

// Like the editor selection, offsets are UTF-16 indices. Treat punctuation
// literally: a search for a YAML key or a dotted host is not a regex.
internal fun findText(text: String, term: String, selection: TextRange, previous: Boolean): TextRange? {
    if (term.isEmpty() || term.length > text.length) return null
    val start = if (previous) {
        val at = text.lastIndexOf(term, selection.min - term.length, ignoreCase = true)
        if (at >= 0) at else text.lastIndexOf(term, ignoreCase = true)
    } else {
        val at = text.indexOf(term, selection.max, ignoreCase = true)
        if (at >= 0) at else text.indexOf(term, ignoreCase = true)
    }
    return if (start < 0) null else TextRange(start, start + term.length)
}

internal enum class EditorPrompt { DISCARD, DETACH, EXPORT }

// Held by the Activity ViewModel, never saved in a Bundle. The original
// revision, cursor, undo history and search stay together across rotation.
internal class ProfileTextDraft(original: ProfileInfo, val path: String, initial: String) {
    var profile by mutableStateOf(original)
        private set
    private var baseline by mutableStateOf(initial)
    val text = TextFieldState(initial, TextRange.Zero)
    val query = TextFieldState()
    val dirty by derivedStateOf {
        val value = text.text
        val start = baseline
        value.length != start.length || value.toString() != start
    }
    val canSave by derivedStateOf { dirty && text.text.isNotBlank() }
    var finding by mutableStateOf(false)
    var prompt by mutableStateOf<EditorPrompt?>(null)
        private set
    var exiting by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    var saving = false
    var feedbackSent = false
    var conflicted by mutableStateOf(false)
        private set
    var export by mutableStateOf<ProfileDraftExport?>(null)
        private set
    var exportSucceeded by mutableStateOf<Boolean?>(null)
        private set
    val editable get() = !saving && !saved && !exiting && prompt == null && export == null
    val overLimit = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val input = InputTransformation {
        // A pending IME transaction may arrive before readOnly recomposes.
        if (!editable) revertAllChanges()
        else if (!withinEditorBytes() || (length >= EDIT_LINES && mayAddLines() && !asCharSequence().withinEditorLines())) {
            revertAllChanges()
            overLimit.tryEmit(Unit)
        }
    }

    fun committed(updated: ProfileInfo, contents: String) {
        profile = updated
        baseline = contents
        saved = !dirty
    }

    fun markConflict() { conflicted = true }

    fun requestExport() {
        if (conflicted && editable && dirty) prompt = EditorPrompt.EXPORT
    }

    fun confirmExport(): Boolean {
        if (!dismissPrompt(EditorPrompt.EXPORT)) return false
        exportSucceeded = null
        export = ProfileDraftExport(text.text.toString())
        return true
    }

    fun finishExport(request: ProfileDraftExport, success: Boolean?) {
        if (export !== request) return
        export = null
        exportSucceeded = success
    }

    fun takeExportFeedback(): Boolean? = exportSucceeded.also { exportSucceeded = null }

    fun requestBack(): Boolean {
        if (!editable) return false
        if (finding) {
            finding = false
            return false
        }
        if (dirty) prompt = EditorPrompt.DISCARD else exiting = true
        return exiting
    }

    fun dismissPrompt(expected: EditorPrompt, discard: Boolean = false): Boolean {
        if (prompt != expected || discard && expected != EditorPrompt.DISCARD) return false
        if (discard) exiting = true
        prompt = null
        return true
    }

    fun acceptSave(confirmDetach: Boolean): Boolean {
        if (conflicted || saving || saved || exiting || !canSave) return false
        if (confirmDetach) return dismissPrompt(EditorPrompt.DETACH)
        if (prompt != null) return false
        if (profile.composited && path == CONFIG) {
            prompt = EditorPrompt.DETACH
            return false
        }
        return true
    }

    suspend fun find(previous: Boolean): Boolean? {
        val source = text.text
        val selection = text.selection
        val term = query.text.toString()
        if (!finding || term.isEmpty() || !editable) return null
        val range = withContext(Dispatchers.Default) {
            findText(source.toString(), term, selection, previous)
        }
        // The user can type or move the cursor during a long lookup.
        if (!finding || !editable || text.text !== source ||
            selection != text.selection || term != query.text.toString()) return null
        if (range == null) return false
        text.edit { this.selection = range }
        return true
    }
}
