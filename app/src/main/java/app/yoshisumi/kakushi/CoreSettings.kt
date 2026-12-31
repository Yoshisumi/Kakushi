package app.yoshisumi.kakushi

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Properties

internal val controllers = listOf("cubic", "reno", "bbr")

internal data class CoreOptions(
    val congestion: String = "cubic",
    val closeOnSwitch: Boolean = false,
    val mtu: Int = 1500,
) {
    init {
        require(congestion in controllers && mtu in 1280..9000)
    }
}

internal fun File.atomicWrite(write: (java.io.FileOutputStream) -> Unit) {
    val temp = File.createTempFile(".pending-", null, checkNotNull(parentFile))
    try {
        temp.outputStream().use { write(it); it.fd.sync() }
        check(temp.renameTo(this))
    } finally {
        temp.delete()
    }
}

internal class InvalidCoreSettings : IllegalArgumentException("Invalid core settings")

internal class CoreFile(private val file: File) {
    fun read(): CoreOptions {
        val input = file.openSetting() ?: return CoreOptions()
        return input.buffered().use {
            try {
                val data = Properties().apply { load(it) }
                // Read legacy settings without modifying the file outside the write queue.
                when (data.getProperty("kind")) {
                    "MIHOMO", "CONCORD" -> Unit
                    null -> require(listOf("congestion", "closeOnSwitch", "mtu").all(data::containsKey))
                    else -> throw InvalidCoreSettings()
                }
                CoreOptions(
                    data.getProperty("congestion", "cubic"),
                    data.getProperty("closeOnSwitch", "false").toBooleanStrict(),
                    data.getProperty("mtu", "1500").toInt(),
                )
            } catch (_: IllegalArgumentException) {
                throw InvalidCoreSettings()
            }
        }
    }

    fun write(options: CoreOptions) = file.atomicWrite { out ->
        Properties().apply {
            setProperty("congestion", options.congestion)
            setProperty("closeOnSwitch", options.closeOnSwitch.toString())
            setProperty("mtu", options.mtu.toString())
        }.store(out, null)
    }

    // The routing queue serializes edits; merge against disk, not the stale
    // snapshot captured by a dialog or another Activity.
    fun update(change: (CoreOptions) -> CoreOptions): CoreOptions {
        val previous = read()
        return change(previous).also { if (it != previous) write(it) }
    }
}

internal fun Context.coreFile() = CoreFile(File(noBackupFilesDir, "core.properties"))

// The service always reads a fresh snapshot under the profile lease. This flow
// is only a UI cache shared by overlapping activities, never cross-process state.
internal data class CoreSnapshot(val options: CoreOptions?, val damaged: Boolean = false)

internal class CoreEditor(private val queue: SettingsQueue) {
    private val current = MutableStateFlow<CoreSnapshot?>(null)
    val snapshot = current.asStateFlow()

    private fun load(file: () -> CoreFile) {
        current.value = try {
            CoreSnapshot(file().read())
        } catch (e: Exception) {
            CoreSnapshot(null, damaged = e is InvalidCoreSettings)
        }
    }

    fun refresh(file: () -> CoreFile) = queue.read { load(file) }

    fun update(store: () -> ProfileStore, file: () -> CoreFile, change: (CoreOptions) -> CoreOptions) =
        queue.submit {
            store().snapshot {
                try {
                    current.value = CoreSnapshot(file().update(change))
                } catch (e: Exception) {
                    // A failed edit may be the first indication of corruption.
                    load(file)
                    throw e
                }
            }
        }

    fun reset(
        store: () -> ProfileStore, canReset: () -> Boolean = { true }, online: Boolean = false, file: () -> CoreFile,
    ) = queue.submit {
        store().withSettingsResetLock(online) {
            // Another window may have repaired the file while confirmation was open.
            try {
                val core = file()
                val restored = try {
                    core.read()
                } catch (e: InvalidCoreSettings) {
                    if (current.value?.damaged != true) throw e
                    if (!canReset()) throw ProfileBusy()
                    CoreOptions().also(core::write)
                }
                current.value = CoreSnapshot(restored)
            } catch (e: Exception) {
                if (e !is ProfileBusy) current.value = CoreSnapshot(null, damaged = e is InvalidCoreSettings)
                throw e
            }
        }
    }
}

private val coreEditor = CoreEditor(routingWrites)

@Composable
internal fun CoreSettings(state: Dashboard) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    LifecycleResumeEffect(context) {
        coreEditor.refresh(context::coreFile)
        onPauseOrDispose {}
    }
    val snapshot by coreEditor.snapshot.collectAsState()
    val options = snapshot?.options
    val readError = snapshot != null && options == null
    var busy by remember { mutableStateOf(false) }
    var error by remember(readError) { mutableStateOf(false) }
    var editMtu by rememberSaveable { mutableStateOf(false) }
    var leavingMtu by remember { mutableStateOf(false) }
    val editable = state.canEditSettings && !busy
    val writable = options != null && editable
    fun submit(action: () -> Deferred<Unit>) {
        if (!state.canEditSettings || busy) return
        busy = true
        val result = action()
        scope.launch {
            try {
                result.await()
                error = false
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }
    fun save(change: (CoreOptions) -> CoreOptions) {
        if (writable) submit { coreEditor.update(context::profileStore, context::coreFile, change) }
    }
    if (error || readError) Text(
        stringResource(if (error) R.string.core_save_error else R.string.core_read_error),
        Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error)
    if (options == null) {
        if (!readError || busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = if (readError) CardGap else 0.dp))
        val damaged = snapshot?.damaged == true
        val confirm = if (damaged) rememberSaveable { mutableStateOf(false) } else null
        if (readError) GroupedRows {
            SettingRow(Icons.Rounded.Refresh, stringResource(R.string.net_retry), last = !damaged, enabled = !busy) {
                haptics.step()
                coreEditor.refresh(context::coreFile)
            }
            if (confirm != null) SettingRow(Icons.Rounded.Settings, stringResource(R.string.core_reset),
                first = false, enabled = editable) {
                haptics.step()
                confirm.value = true
            }
        }
        if (confirm != null) {
            var leaving by remember { mutableStateOf(false) }
            if (confirm.value || leaving) {
                val motion = rememberDialogMotion { leaving = false }
                fun beginExit(): Boolean {
                    if (motion.closing) return false
                    confirm.value = false
                    leaving = true
                    return true
                }
                fun close() { if (beginExit()) motion.close() }
                KakushiAlertDialog(scrollBody = true, modifier = motion.modifier, onDismissRequest = ::close,
                    title = { Text(stringResource(R.string.core_reset)) },
                    text = {
                        motion.BackPreview(::beginExit)
                        Text(stringResource(R.string.core_reset_hint))
                    },
                    confirmButton = {
                        TextButton(enabled = editable && !motion.closing, onClick = {
                            if (editable && !motion.closing) {
                                haptics.step()
                                submit {
                                    val online = state.running
                                    coreEditor.reset(context::profileStore,
                                        canReset = { state.canEditSettings && state.running == online },
                                        online = online, file = context::coreFile)
                                }
                                close()
                            }
                        }) { Text(stringResource(R.string.probe_reset)) }
                    },
                    dismissButton = {
                        TextButton(::close) { Text(stringResource(android.R.string.cancel)) }
                    })
            }
        }
        return
    }
    Section(stringResource(R.string.core_congestion))
    Choices(listOf("CUBIC", "Reno", "BBR"), controllers.indexOf(options.congestion), writable) { index ->
        save { it.copy(congestion = controllers[index]) }
    }
    Spacer(Modifier.height(12.dp))
    GroupedRows {
        SettingRow(Icons.Rounded.Settings, "MTU", options.mtu.toString(), last = false, enabled = writable) {
            editMtu = true
        }
        SettingRow(Icons.Rounded.Close, stringResource(R.string.core_close_switch), first = false,
            checked = options.closeOnSwitch, enabled = writable) {
            save { it.copy(closeOnSwitch = !it.closeOnSwitch) }
        }
    }
    ProbeSettingsRow()
    if (editMtu || leavingMtu) {
        val motion = rememberDialogMotion { leavingMtu = false }
        fun beginExit(): Boolean {
            if (motion.closing) return false
            editMtu = false
            leavingMtu = true
            return true
        }
        fun close() { if (beginExit()) motion.close() }
        // Do not restore an outgoing draft on the next manual open.
        var text by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver<String, String>(
            save = { if (leavingMtu) null else it }, restore = { it },
        )) { mutableStateOf(options.mtu.toString()) }
        val mtu = text.toIntOrNull()?.takeIf { it in 1280..9000 }
        KakushiAlertDialog(scrollBody = true, modifier = motion.modifier, onDismissRequest = ::close,
            title = { Text("MTU") },
            text = {
                motion.BackPreview(::beginExit)
                OutlinedTextField(text, { text = it.filter(Char::isDigit).take(4) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true, isError = mtu == null, supportingText = { Text("1280 – 9000") })
            },
            confirmButton = {
                TextButton(enabled = writable && mtu != null && !motion.closing, onClick = {
                    if (mtu != null && !motion.closing) {
                        if (mtu != options.mtu) {
                            haptics.step()
                            save { it.copy(mtu = mtu) }
                        }
                        // Submit before starting the cancellable exit animation.
                        close()
                    }
                }) { Text(stringResource(R.string.ov_save)) }
            },
            dismissButton = {
                TextButton(::close) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}
