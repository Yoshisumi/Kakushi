@file:OptIn(ExperimentalMaterial3Api::class)

package app.yoshisumi.kakushi

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun BatchFeedback.message(): String = when {
    result != null -> stringResource(id, result.added, result.skipped) +
        if (result.failed.isEmpty()) "" else "\n" + stringResource(R.string.batch_failed, result.failed.joinToString())
    line != null -> stringResource(id, line)
    else -> stringResource(id)
}

@Composable
internal fun ImportDialog(dismiss: () -> Unit, file: () -> Unit, link: (String) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as KakushiApp
    val state = app.proxy.state
    val activity = LocalActivity.current as ComponentActivity
    val imports = remember(activity) { ViewModelProvider(activity)[BatchImports::class.java] }
    val draft = remember(imports) { imports.open() }
    val motion = rememberDialogMotion { imports.release(draft); dismiss() }
    val ready = state.readyForImport && !motion.closing && draft.editable
    val value = draft.input
    val pasted = draft.pasted
    val haptics = LocalHapticFeedback.current
    val lifecycle = activity.lifecycle.currentStateAsState().value
    val feedback = draft.feedback
    LaunchedEffect(feedback, lifecycle) {
        if (lifecycle.isAtLeast(Lifecycle.State.RESUMED)) feedback?.takeFeedback()?.let { success ->
            haptics.performHapticFeedback(if (success) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
        }
    }
    LaunchedEffect(draft.closing) { if (draft.closing) motion.close() }
    val editingAgent = draft.editingAgent != null
    val name = draft.name
    val raw = draft.raw
    var parsed by remember(raw) { mutableStateOf<BatchLinks?>(null) }
    LaunchedEffect(raw) {
        draft.inputChanged()
        parsed = withContext(Dispatchers.Default) { parseBatch(raw) }
    }
    val retry = draft.retry?.takeIf { raw.isEmpty() }
    val batch = retry ?: parsed ?: BatchLinks()
    val single = batch.subscriptions.keys.singleOrNull()?.takeIf { pasted == null && retry == null }
    val local = batch.nodes.isNotEmpty()
    val validName = name.isBlank() || cleanProfileName(name) == name.trim()
    val defaultName = stringResource(R.string.batch_local)

    fun close() {
        if (!motion.closing && draft.leave()) motion.close()
    }

    fun continueWith(action: () -> Unit) {
        if (!motion.closing && draft.continueWith(state, action)) {
            haptics.step()
            motion.close()
        }
    }

    fun submit() {
        if (!state.readyForImport || motion.closing || !draft.editable || draft.raw != raw ||
            draft.editingAgent != null || (retry != null && retry !== draft.retry)) return
        if (single != null) {
            continueWith { link(single) }
            return
        }
        val label = draft.name.trim().ifBlank { defaultName }
        if (local && cleanProfileName(label) != label) return
        val submitted = draft.submit(state, batch, app.proxy::refreshProfile) { progress ->
            ProfileImporter(app, this).importBatch(batch, label, draft.cancellation, progress)
        }
        if (submitted) haptics.step()
    }

    KakushiAlertDialog(
        modifier = motion.modifier,
        onDismissRequest = { close() },
        title = { Text(stringResource(R.string.import_profile)) },
        text = {
            motion.BackPreview(draft::leave)
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.running) Text(stringResource(R.string.import_live), style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(onClick = { continueWith(file) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.choose))
                }
                QrImport(context, draft, enabled = ready && parsed != null, preview = parsed, raw = raw)
                if (pasted == null) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        OutlinedSecureTextField(state = value, modifier = Modifier.fillMaxWidth(), enabled = ready,
                            inputTransformation = InputTransformation.maxLengthReject(BATCH_LIMIT).then {
                                if (!draft.editable || !state.readyForImport) revertAllChanges()
                            },
                            label = { Text(stringResource(R.string.batch_link)) },
                            textObfuscationMode = TextObfuscationMode.Hidden)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = ready, onClick = {
                        if (!state.readyForImport || !draft.editable || pasted != draft.pasted) return@TextButton
                        if (pasted != null) draft.clearBatch()
                        else {
                            val clip = try {
                                context.getSystemService(ClipboardManager::class.java)?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
                            } catch (_: SecurityException) { null }
                            draft.paste(clip)
                        }
                    }) { Text(stringResource(if (pasted == null) R.string.batch_paste else R.string.batch_clear)) }
                    TextButton(enabled = ready, onClick = {
                        draft.editingAgent = if (editingAgent) null else app.profilePreferences.getString(AGENT_KEY, "").orEmpty()
                    }) { Text("User-Agent") }
                }
                if (editingAgent) CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    AgentEditor(draft, ready)
                }
                if (batch.issue != null) {
                    Text(if (batch.issue == 0) stringResource(R.string.batch_limit)
                        else stringResource(R.string.batch_invalid, batch.issue), color = MaterialTheme.colorScheme.error)
                } else if (local) {
                    Text(if ("://" in batch.nodes) stringResource(R.string.batch_merge, batch.count)
                        else stringResource(R.string.batch_base64))
                    OutlinedTextField(name, { if (it.length <= 100) draft.name = it }, enabled = ready, singleLine = true,
                        label = { Text(stringResource(R.string.p_name)) }, placeholder = { Text(defaultName) },
                        isError = !validName)
                } else if (batch.count > 0) {
                    Text(batch.subscriptions.keys.mapNotNull(::subscriptionHost).joinToString("\n"),
                        style = MaterialTheme.typography.bodyMedium)
                } else if (feedback == null && draft.inputIssue == null)
                    Text(stringResource(R.string.batch_tip), style = MaterialTheme.typography.bodySmall)
                val total = draft.total
                if (total > 0) {
                    val done by draft.progress.collectAsState()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.weight(1f))
                        Text("$done / $total", style = MaterialTheme.typography.labelMedium)
                    }
                } else if (state.importing || draft.qr != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (state.preparing || state.phase == "checking") Text(stringResource(R.string.checking))
                else if (state.phase == "starting") Text(stringResource(R.string.starting))
                else if (state.phase == "stopping") Text(stringResource(R.string.stopping))
                feedback?.let { Text(it.message(), style = MaterialTheme.typography.bodyMedium) }
            }
        },
        dismissButton = { TextButton(onClick = { close() }) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            Button(onClick = ::submit, enabled = ready && batch.count > 0 && (!local || validName) && !editingAgent) {
                Text(stringResource(when {
                    retry != null -> R.string.p_batch_retry
                    single != null -> R.string.import_link
                    else -> R.string.batch_import
                }))
            }
        },
    )
}

@Composable
private fun AgentEditor(draft: BatchImportDraft, enabled: Boolean) {
    val prefs = LocalContext.current.profilePreferences
    val agent = draft.editingAgent ?: return
    val valid = validDownloadAgent(agent)
    OutlinedTextField(agent, { if (draft.editable && draft.editingAgent != null) draft.editingAgent = it },
        enabled = enabled, modifier = Modifier.fillMaxWidth(),
        singleLine = true, isError = !valid, label = { Text("User-Agent") },
        placeholder = { Text(defaultAgent) },
        supportingText = { Text(stringResource(if (valid) R.string.batch_agent else R.string.batch_agent_invalid)) },
        trailingIcon = {
            TextButton(enabled = enabled && valid, onClick = {
                val current = draft.editingAgent ?: return@TextButton
                if (draft.editable && validDownloadAgent(current)) {
                    prefs.edit { putString(AGENT_KEY, current.trim()) }
                    draft.editingAgent = null
                }
            }) { Text(stringResource(R.string.p_save)) }
        })
}
