package app.yoshisumi.kakushi

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

// Restrict manual probes to HTTPS endpoints with a simple ASCII path.
private val endpoint = Regex("https://([A-Za-z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?(/[A-Za-z0-9._~/-]*)?")
private val label = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val numericHostEnd = Regex("[0-9]+|0[xX][0-9a-fA-F]*")

private fun validProbeUrl(url: String): Boolean {
    if (url.length > 2048) return false
    val (_, host, port) = endpoint.matchEntire(url)?.groupValues ?: return false
    if (port.isNotEmpty() && port.toInt() > 65535) return false
    val parts = host.split('.')
    if (!parts.all(label::matches)) return false
    if (!numericHostEnd.matches(parts.last())) return true
    return parts.size == 4 && parts.all { part ->
        val octet = part.toIntOrNull() ?: return@all false
        octet in 0..255 && octet.toString() == part
    }
}

// Deliberately no generated toString containing the URL.
internal class ProbeSettings private constructor(val url: String, val seconds: Int) {
    val timeoutMs get() = seconds * 1000
    fun applyTo(args: JSONObject): JSONObject = args.put("url", url).put("timeoutMs", timeoutMs)

    companion object {
        val default = ProbeSettings("https://www.gstatic.com/generate_204", 5)

        fun create(url: String, seconds: Int): ProbeSettings? =
            if (seconds in 1..15 && validProbeUrl(url)) ProbeSettings(url, seconds) else null

        fun parse(args: JSONObject): ProbeSettings? {
            if (!args.has("url") && !args.has("timeoutMs")) return default
            val url = args.opt("url") as? String ?: return null
            val ms = (args.opt("timeoutMs") as? Number)?.toDouble() ?: return null
            if (ms !in 1000.0..15000.0 || ms % 1000.0 != 0.0) return null
            return create(url, ms.toInt() / 1000)
        }
    }
}

internal class ProbeFile(private val file: File) {
    fun read(): ProbeSettings? {
        if (!file.exists()) return ProbeSettings.default
        if (file.length() !in 1L..2051L) return null
        val raw = file.readText()
        val seconds = raw.substringBefore('\n').toIntOrNull() ?: return null
        return ProbeSettings.create(raw.substringAfter('\n', ""), seconds)
    }

    fun write(settings: ProbeSettings) = file.atomicWrite {
        it.write("${settings.seconds}\n${settings.url}".toByteArray())
    }
}

private fun Context.probeFile() = ProbeFile(File(noBackupFilesDir, "manual-probe"))

internal suspend fun Context.readProbeSettings(): ProbeSettings? = withContext(Dispatchers.IO) {
    runCatching { probeFile().read() }.getOrNull()
}

// The path can contain private data. Retain the draft across rotation in
// memory only, and never make a second read overwrite an in-progress edit.
internal class ProbeEditor : ViewModel() {
    var open by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var committed by mutableStateOf(false)
        private set
    var url by mutableStateOf("")
    var seconds by mutableIntStateOf(ProbeSettings.default.seconds)

    fun show() {
        if (open) return
        loading = true
        open = true
    }

    fun dismiss() {
        if (saving) return
        open = false
        loading = false
        committed = false
        failed = false
        url = ""
        seconds = ProbeSettings.default.seconds
    }

    fun loaded(value: ProbeSettings?) {
        if (!loading) return
        if (value == null) failed = true else fill(value)
        loading = false
    }

    fun fill(value: ProbeSettings) {
        url = value.url
        seconds = value.seconds
        failed = false
    }

    fun save(context: Context) {
        if (!open || saving || committed || loading) return
        val next = ProbeSettings.create(url, seconds) ?: return
        saving = true
        viewModelScope.launch {
            try {
                failed = withContext(Dispatchers.IO) { runCatching { context.probeFile().write(next) }.isFailure }
                committed = !failed
            } finally {
                saving = false
            }
        }
    }
}

@Composable
internal fun rememberProbeEditor(): ProbeEditor {
    val activity = LocalActivity.current as KakushiActivity
    return remember(activity) { ViewModelProvider(activity)[ProbeEditor::class.java] }
}

@Composable
internal fun ProbeSettingsRow() {
    val editor = rememberProbeEditor()
    val haptics = LocalHapticFeedback.current
    Spacer(Modifier.height(12.dp))
    SettingRow(Icons.Rounded.Refresh, stringResource(R.string.probe_title)) {
        haptics.step()
        editor.show()
    }
    if (editor.open) ProbeSettingsDialog(editor)
}

@Composable
internal fun ProbeSettingsDialog(editor: ProbeEditor, onSaved: () -> Unit = {}) {
    val context = LocalContext.current.applicationContext
    val motion = rememberDialogMotion(editor::dismiss)
    val haptics = LocalHapticFeedback.current
    val loading = editor.loading
    val saving = editor.saving
    val url = editor.url
    val seconds = editor.seconds
    LaunchedEffect(context, editor) {
        if (editor.loading) editor.loaded(context.readProbeSettings())
    }
    LaunchedEffect(editor.committed) {
        if (editor.committed) {
            haptics.step()
            onSaved()
            motion.close()
        }
    }
    val next = remember(url, seconds) { ProbeSettings.create(url, seconds) }
    val editable = !loading && !saving && !editor.committed && !motion.closing
    KakushiAlertDialog(
        modifier = motion.modifier,
        properties = DialogProperties(dismissOnBackPress = !saving),
        onDismissRequest = { if (!saving) motion.close() },
        title = { Text(stringResource(R.string.probe_title)) },
        text = {
            if (!saving) motion.BackPreview()
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editor.failed) Text(stringResource(R.string.probe_error), color = MaterialTheme.colorScheme.error)
                if (loading || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!loading) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        OutlinedTextField(url, { editor.url = it.take(2049) }, enabled = editable, singleLine = true,
                            label = { Text(stringResource(R.string.probe_url)) },
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                            isError = next == null && url.isNotEmpty(),
                            supportingText = { Text(stringResource(R.string.probe_hint)) })
                    }
                    Text(stringResource(R.string.probe_timeout, seconds))
                    val timeout = remember(editor) { SliderState(seconds.toFloat(), 13, 1f..15f) }
                    SideEffect { if (timeout.value.roundToInt() != seconds) timeout.value = seconds.toFloat() }
                    Slider(state = timeout, enabled = editable,
                        onValueChange = {
                            if (it.roundToInt() != editor.seconds) {
                                timeout.value = it
                                editor.seconds = it.roundToInt()
                                haptics.step()
                            }
                        })
                    TextButton(enabled = editable, onClick = {
                        haptics.step()
                        editor.fill(ProbeSettings.default)
                    }) { Text(stringResource(R.string.probe_reset)) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = editable && next != null, onClick = {
                if (!motion.closing) editor.save(context)
            }) { Text(stringResource(R.string.p_save)) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { motion.close() }) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
