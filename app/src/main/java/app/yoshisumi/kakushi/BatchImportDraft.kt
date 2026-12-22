package app.yoshisumi.kakushi

import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal class BatchFeedback(@StringRes val id: Int, val line: Int? = null, val result: BatchResult? = null) {
    private var notified = false

    fun takeFeedback(): Boolean? {
        if (notified || id == R.string.batch_tip) return null
        notified = true
        return result != null && result.retry == null
    }
}

// Never save pasted URLs, node links or failed requests in a Bundle. One
// Activity retains its own draft and active transfer across configuration changes.
internal class BatchImports : ViewModel {
    constructor() : super()
    internal constructor(scope: CoroutineScope) : super(scope)
    private var current: BatchImportDraft? = null

    fun open() = current ?: BatchImportDraft(viewModelScope).also { current = it }

    fun release(draft: BatchImportDraft) {
        if (current !== draft) return
        draft.leave()
        current = null
    }

    override fun onCleared() { current?.leave() }
}

internal class BatchImportDraft(private val scope: CoroutineScope) {
    var input by mutableStateOf(TextFieldState())
        private set
    var pasted by mutableStateOf<String?>(null)
        private set
    var name by mutableStateOf("")
    var editingAgent by mutableStateOf<String?>(null)
    var feedback by mutableStateOf<BatchFeedback?>(null)
        private set
    var retry by mutableStateOf<BatchLinks?>(null)
        private set
    var closing by mutableStateOf(false)
        private set
    var total by mutableIntStateOf(0)
        private set
    val progress = MutableStateFlow(0)
    val cancellation = SubscriptionCancellation()
    private var transfer: Job? = null
    val raw get() = pasted ?: input.text.toString()
    var qr by mutableStateOf<QrRequest?>(null)
        private set
    var inputIssue by mutableStateOf<Int?>(null)
        private set
    private var decoding: Job? = null
    val editable get() = !closing && qr == null && transfer?.isActive != true

    private var lastTyped = ""

    // Only accepted text edits reset feedback. Reattaching or moving the
    // cursor must not discard a retry set (which has an empty input field).
    fun inputChanged() {
        val text = input.text.toString()
        if (text != lastTyped) {
            lastTyped = text
            replaceInput()
        }
    }

    private fun replaceInput() {
        inputIssue = null
        feedback = null
        retry = null
    }

    fun paste(clip: CharSequence?) {
        if (!editable) return
        inputChanged()
        inputIssue = when {
            clip != null && clip.length > BATCH_LIMIT -> R.string.batch_limit
            clip.isNullOrBlank() -> R.string.batch_tip
            else -> null
        }
        if (inputIssue != null) return
        replaceInput()
        pasted = clip.toString()
        input = TextFieldState()
        lastTyped = ""
    }

    fun clearBatch() {
        if (!editable) return
        replaceInput()
        pasted = null
        input = TextFieldState()
        lastTyped = ""
    }

    fun beginQr(photo: Boolean, batch: BatchLinks): QrRequest? {
        if (!editable || !scope.isActive) return null
        inputChanged()
        val target = when {
            batch.nodes.isNotEmpty() -> QrTarget.Nodes
            pasted != null || batch.subscriptions.size > 1 -> QrTarget.Subscriptions
            else -> QrTarget.Single
        }
        val limit = if (target == QrTarget.Nodes) BATCH_NODES else BATCH_SUBSCRIPTIONS
        inputIssue = when {
            batch.issue == 0 -> R.string.batch_limit
            target == QrTarget.Single -> null
            raw.length >= BATCH_LIMIT || batch.count >= limit -> R.string.batch_limit
            batch.issue != null || target == QrTarget.Nodes && "://" !in batch.nodes -> R.string.batch_qr_mixed
            else -> null
        }
        if (inputIssue != null) return null
        return QrRequest(photo, target).also { qr = it }
    }

    fun finishQr(request: QrRequest, issue: Int? = null) {
        if (qr !== request) return
        request.close()
        qr = null
        inputIssue = issue
    }

    fun receiveQr(request: QrRequest, text: String?) {
        if (qr !== request || !scope.isActive) return
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return finishQr(request, R.string.no_qr)
        val node = isNodeLink(value)
        if ('\n' in value || '\r' in value || (subscriptionHost(value) == null && !node) ||
            node && (value.length > 16384 || "://" in value.substringAfter("://")))
            return finishQr(request, R.string.invalid_qr)
        // A picker can return before the service has rebound. Filling a private
        // draft is independent of permission to publish a profile.
        if (request.target != QrTarget.Single) {
            if (node != (request.target == QrTarget.Nodes)) return finishQr(request, R.string.batch_qr_mixed)
            finishQr(request)
            paste("$raw\n$value")
        } else {
            finishQr(request)
            input.setTextAndPlaceCursorAtEnd(value)
            inputChanged()
        }
    }

    fun decodePhoto(request: QrRequest, read: () -> String?) {
        if (qr !== request || !request.claimPhoto()) return
        decoding = scope.launch {
            val value = withContext(Dispatchers.IO) { read() }
            receiveQr(request, value)
        }
    }

    fun leave(): Boolean {
        if (closing) return false
        closing = true
        qr?.close()
        qr = null
        decoding?.cancel()
        cancellation.cancel()
        transfer?.cancel()
        return true
    }

    // Launch the picker or reserve the single import now, not from an
    // animation callback that disappears on Activity recreation.
    fun continueWith(state: Dashboard, action: () -> Unit): Boolean {
        if (!editable || !state.readyForImport || !leave()) return false
        action()
        return true
    }

    fun submit(
        state: Dashboard, batch: BatchLinks, refresh: () -> Unit,
        execute: suspend ImportMode.((Int) -> Unit) -> BatchResult,
    ): Boolean {
        if (!editable || !state.readyForImport || batch.issue != null || batch.count == 0) return false
        val mode = state.importMode ?: return false
        inputChanged()
        transfer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.importing = true
            progress.value = 0
            total = batch.subscriptions.size
            feedback = null
            inputIssue = null
            try {
                ensureActive()
                val result = withContext(Dispatchers.IO) { mode.execute { progress.value = it } }
                input = TextFieldState() // Drop the old field and its undo buffer.
                lastTyped = ""
                pasted = null
                retry = result.retry
                feedback = BatchFeedback(R.string.batch_result, result = result)
                if (batch.nodes.isNotEmpty()) closing = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: InvalidNode) {
                feedback = if (e.line > 0) BatchFeedback(R.string.batch_invalid, line = batch.sourceLine(e.line))
                    else BatchFeedback(R.string.import_failed)
            } catch (_: ProfileBusy) {
                feedback = BatchFeedback(R.string.p_disconnect)
            } catch (_: LinkageError) {
                feedback = BatchFeedback(R.string.library_failed)
            } catch (_: Exception) {
                feedback = BatchFeedback(R.string.import_failed)
            } finally {
                total = 0
                state.importing = false
                refresh()
            }
        }
        return true
    }
}
