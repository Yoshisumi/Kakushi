package app.yoshisumi.kakushi

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun ProfileTextEditor(
    draft: ProfileTextDraft, writable: Boolean, busy: Boolean, dismiss: () -> Unit, save: (Boolean) -> Boolean,
) {
    val motion = rememberDialogMotion(dismiss)
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    var leavingPrompt by remember(draft) { mutableStateOf<EditorPrompt?>(null) }
    val locked = busy || draft.export != null || draft.saved || draft.exiting || motion.closing
    val editable = writable && !locked && draft.editable && leavingPrompt == null
    val field = remember { FocusRequester() }
    fun back() {
        if (!locked && draft.requestBack()) motion.close()
    }
    draft.export?.let { DraftPicker(draft, it) }
    LaunchedEffect(draft, draft.exportSucceeded) {
        val success = draft.takeExportFeedback() ?: return@LaunchedEffect
        haptics.performHapticFeedback(if (success) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
        Toast.makeText(context, if (success) R.string.draft_export_done else R.string.draft_export_failed,
            Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(draft, context) {
        draft.overLimit.collect {
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
            Toast.makeText(context, R.string.editor_limit, Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(draft.saved, draft.exiting) {
        if (draft.saved) {
            if (!draft.feedbackSent) {
                draft.feedbackSent = true
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            }
        }
        if (draft.saved || draft.exiting) motion.close()
    }
    Dialog(onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        motion.BackPreview { !locked && draft.requestBack() }
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Surface(motion.editorModifier.fillMaxSize()) {
                BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(pageInsets())) {
                    val compact = maxHeight < 280.dp
                    val side = if (maxWidth < 268.dp) 8.dp else 12.dp
                    val width = maxWidth - side * 2
                    val narrow = width < 316.dp
                    // Five 48 dp targets, plus a small allowance for per-item pixel rounding.
                    val scrollActions = width < 244.dp
                    val compactSearch = compact && width >= 260.dp
                    val headerLimit = maxOf(maxHeight - 96.dp, minOf(72.dp, maxHeight / 2))
                    val undo = draft.text.undoState
                    Column(Modifier.fillMaxSize().padding(horizontal = side, vertical = if (compact) 0.dp else 6.dp)) {
                        // Keep the text field bounded and usable even with a large font or a tall IME.
                        Column(Modifier.fillMaxWidth().heightIn(max = headerLimit)
                            .verticalScroll(rememberScrollState())) {
                            val showActions = !compactSearch || !draft.finding
                            if (showActions && narrow) Text(draft.path, Modifier.padding(horizontal = 8.dp),
                                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val actionsScroll = rememberScrollState()
                            if (showActions) Row(
                                if (scrollActions) Modifier.horizontalScroll(actionsScroll) else Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Action(stringResource(R.string.back), Icons.Rounded.Close, !locked, ::back)
                                if (!narrow) Text(draft.path, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                else if (!scrollActions) Spacer(Modifier.weight(1f))
                                Action(stringResource(R.string.editor_undo), ImageVector.vectorResource(R.drawable.editor_undo),
                                    editable && undo.canUndo) { if (draft.editable) { haptics.step(); undo.undo() } }
                                Action(stringResource(R.string.editor_redo), ImageVector.vectorResource(R.drawable.editor_redo),
                                    editable && undo.canRedo) { if (draft.editable) { haptics.step(); undo.redo() } }
                                Action(stringResource(R.string.inspect_search), Icons.Rounded.Search, !locked) {
                                    haptics.step()
                                    draft.finding = !draft.finding
                                }
                                if (draft.conflicted) {
                                    Action(stringResource(R.string.draft_export), Icons.Rounded.Share,
                                        !locked && draft.dirty && leavingPrompt == null) { draft.requestExport() }
                                } else Action(stringResource(R.string.p_save), Icons.Rounded.Check, editable && draft.canSave) {
                                    save(false)
                                }
                            }
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            VerticalOptions(draft.finding) { FindInProfile(draft, field, !locked, compactSearch) }
                            if (showActions && !draft.conflicted && draft.profile.host != null && draft.path == CONFIG)
                                Text(stringResource(R.string.p_pause), style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedTextField(state = draft.text, readOnly = !editable,
                            modifier = Modifier.fillMaxWidth().weight(1f).focusRequester(field),
                            inputTransformation = draft.input,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            }
        }
    }
    (leavingPrompt ?: draft.prompt)?.let { prompt ->
        val detach = prompt == EditorPrompt.DETACH
        val export = prompt == EditorPrompt.EXPORT
        // Hand the action to the ViewModel now. Only the animation belongs
        // to this composition and can be abandoned on rotation.
        ProfileDialog(if (export) stringResource(R.string.draft_export) else draft.profile.name, { leavingPrompt = null },
            if (detach) R.string.p_save else android.R.string.ok, enabled = !locked && (!detach || writable),
            beforeExit = { confirmed ->
                val accepted = when {
                    confirmed && detach -> save(true)
                    confirmed && export -> draft.confirmExport()
                    else -> draft.dismissPrompt(prompt, discard = confirmed)
                }
                if (accepted) leavingPrompt = prompt
                accepted
            }) {
                Text(stringResource(when (prompt) {
                    EditorPrompt.EXPORT -> R.string.draft_export_warning
                    EditorPrompt.DETACH -> R.string.p_detach
                    EditorPrompt.DISCARD -> R.string.discard_changes
                }))
            }
    }
}

@Composable
private fun DraftPicker(draft: ProfileTextDraft, request: ProfileDraftExport) {
    val activity = LocalActivity.current as ComponentActivity
    DisposableEffect(activity, draft, request) {
        val model = ViewModelProvider(activity)[ProfileOperations::class.java]
        val resolver = activity.applicationContext.contentResolver
        val launcher = activity.activityResultRegistry.register(request.key,
            ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) model.exportResult(request, null, owner = draft)
            else model.exportResult(request, owner = draft, open = {
                require(uri.scheme == "content")
                checkNotNull(resolver.openOutputStream(uri, "wt"))
            })
        }
        if (request.launchOnce()) {
            try {
                launcher.launch("draft.txt")
            } catch (_: Exception) {
                model.exportResult(request, null, failed = true, owner = draft)
            }
        }
        onDispose { launcher.unregister() }
    }
}

@Composable
private fun FindInProfile(draft: ProfileTextDraft, field: FocusRequester, enabled: Boolean, compactSearch: Boolean) {
    val focus = remember { FocusRequester() }
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Job?>(null) }
    val term = draft.query.text.toString()
    var missing by remember(term, draft.text.text) { mutableStateOf(false) }
    val ready = enabled && draft.finding && term.isNotEmpty()
    fun move(previous: Boolean) {
        if (!ready) return
        pending?.cancel()
        pending = scope.launch {
            when (draft.find(previous)) {
                true -> {
                    missing = false
                    field.requestFocus()
                    haptics.step()
                }
                false -> {
                    missing = true
                    haptics.performHapticFeedback(HapticFeedbackType.Reject)
                }
                null -> Unit
            }
        }
    }
    LaunchedEffect(draft.finding) { if (draft.finding) focus.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(bottom = if (compactSearch) 0.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (compactSearch) Action(stringResource(R.string.back), Icons.Rounded.Close, enabled) {
            haptics.step()
            draft.finding = false
        }
        OutlinedTextField(state = draft.query, modifier = Modifier.weight(1f).focusRequester(focus),
            enabled = enabled, lineLimits = TextFieldLineLimits.SingleLine, isError = missing,
            inputTransformation = remember { InputTransformation.maxLengthReject(180) },
            label = { Text(stringResource(if (missing) R.string.inspect_empty else R.string.inspect_search),
                maxLines = 1, overflow = TextOverflow.Ellipsis) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Search),
            onKeyboardAction = { move(false) })
        Action(stringResource(R.string.editor_previous), Icons.Rounded.KeyboardArrowUp, ready) { move(true) }
        Action(stringResource(R.string.editor_next), Icons.Rounded.KeyboardArrowDown, ready) { move(false) }
    }
}
