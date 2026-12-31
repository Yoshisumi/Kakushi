package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal fun profileError(e: Exception): Int = when (e) {
    is TimeoutCancellationException, is java.net.SocketTimeoutException -> R.string.p_batch_timeout
    is CancellationException -> throw e
    is ProfileBusy -> R.string.p_disconnect
    is ProfileConflict -> R.string.p_changed
    is ProfileReferenced -> R.string.p_referenced
    is EncryptedProfile -> R.string.concord_encrypted
    is ProfileRejected -> if (e.reason == "extra_rule") R.string.profile_failed else serviceError(e.reason)
    is InvalidOverrides -> R.string.ov_error
    is EditorTooLarge -> R.string.editor_limit
    else -> R.string.p_failed
}

internal suspend fun Dashboard.awaitProfilePhase(timeoutMillis: Long = 5_000L) {
    if (phase == "checking") withTimeout(timeoutMillis) {
        snapshotFlow { phase }.first { it != "checking" }
    }
}

internal suspend fun Dashboard.awaitProfileWrite(timeoutMillis: Long = 5_000L) {
    awaitProfilePhase(timeoutMillis)
    if (!idle || importing) throw ProfileBusy()
}

// The profile rows are the final items, after the optional large title and batch row.
internal fun List<ProfileInfo>.activeRow(): Int? =
    if (size < 2) null else indexOfFirst { it.active }.takeIf { it >= 0 }

// Main-thread submissions only. The injectable scope also lets JVM tests exercise
// cancellation and duplicate callbacks without installing Android's Main dispatcher.
internal class ProfileOperations : ViewModel {
    constructor() : super()
    internal constructor(scope: CoroutineScope) : super(scope)

    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
    var batchResult by mutableStateOf<ProfileUpdateResult?>(null)
    var profileSearch by mutableStateOf<String?>(null)
    var editor by mutableStateOf<ProfileTextDraft?>(null)
        private set

    internal fun submit(operation: suspend () -> Unit) {
        if (busy) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            busy = true
            try {
                ensureActive()
                operation()
            } catch (e: Exception) {
                ensureActive()
                error = profileError(e)
            } finally {
                busy = false
            }
        }
    }

    fun saveOrder(order: ProfileOrder, expected: String?, ids: List<String>?) {
        val snapshot = ids?.toList()
        submit { withContext(Dispatchers.IO) { order.save(expected, snapshot) } }
    }

    fun openEditor(store: ProfileStore, profile: ProfileInfo, path: String) {
        if (editor != null) return
        submit {
            val initial = withContext(Dispatchers.IO) {
                store.read(profile, path).also { if (!it.withinEditorLines()) throw EditorTooLarge() }
            }
            editor = ProfileTextDraft(profile, path, initial)
        }
    }

    fun dismissEditor(draft: ProfileTextDraft) {
        if (!busy && editor === draft && draft.export == null) editor = null
    }

    fun saveEditor(
        store: ProfileStore, state: Dashboard, draft: ProfileTextDraft, confirmDetach: Boolean = false,
    ): Boolean {
        if (busy || editor !== draft || !draft.acceptSave(confirmDetach)) return false
        submit {
            draft.saving = true
            try {
                val profile = draft.profile
                val contents = draft.text.text.toString()
                state.awaitProfileWrite()
                val updated = withContext(Dispatchers.IO) {
                    val bytes = contents.encodeToByteArray(throwOnInvalidSequence = true)
                    if (bytes.size > EDIT_LIMIT || !contents.withinEditorLines()) throw EditorTooLarge()
                    require('\u0000' !in contents)
                    store.write(profile, draft.path, bytes.inputStream(), create = false) { ensureActive() }
                }
                draft.committed(updated, contents)
            } catch (e: ProfileConflict) {
                draft.markConflict()
                throw e
            } finally {
                draft.saving = false
            }
        }
        return true
    }

    fun exportResult(
        request: ProfileDraftExport, open: (() -> java.io.OutputStream)?, failed: Boolean = false,
        owner: ProfileTextDraft? = editor,
    ) {
        // RemoteProfilesModel owns the remote editor. Share this Activity's
        // export job, never a local profile, URI, or implicit "current" draft.
        val draft = owner ?: return
        if (editor != null && editor !== draft) return
        if (draft.export !== request || !request.consume()) return
        if (open == null || busy) {
            draft.finishExport(request, if (failed || busy) false else null)
            return
        }
        submit {
            var success = false
            try {
                request.write(open)
                success = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Report provider failures once, without exposing the destination.
            } finally {
                draft.finishExport(request, success)
            }
        }
    }

    fun transfer(context: Context, state: Dashboard, target: ProfileTransfer, uri: Uri, uploading: Boolean) {
        val app = context.applicationContext
        submit {
            require(uri.scheme == "content")
            if (uploading) state.awaitProfileWrite()
            withContext(Dispatchers.IO) {
                val store = app.profileStore()
                if (uploading) {
                    target.upload(store, { requireNotNull(app.documentName(uri)) }, checkActive = { ensureActive() }) {
                        checkNotNull(app.contentResolver.openInputStream(uri))
                    }
                } else {
                    target.export(store, checkActive = { ensureActive() }) {
                        checkNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                    }
                }
            }
        }
    }
}
