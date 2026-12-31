package app.yoshisumi.kakushi

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun Context.copyLog(line: InspectLine): Boolean {
    val copied = try {
        val clip = ClipData.newPlainText(getString(R.string.inspect_logs), line.copyText())
        clip.description.extras = PersistableBundle().apply {
            // ClipDescription.EXTRA_IS_SENSITIVE, including on pre-33 devices.
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        checkNotNull(getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
        true
    } catch (_: RuntimeException) {
        false
    }
    if (!copied || Build.VERSION.SDK_INT < 33) {
        Toast.makeText(this, if (copied) R.string.log_copied else R.string.log_copy_failed, Toast.LENGTH_SHORT).show()
    }
    return copied
}

// Keep the exact filtered snapshot across the document picker and rotation,
// outside the saved-state Bundle. Only already-sanitized lines reach this UI.
internal class InspectExport : ViewModel() {
    var snapshot: List<InspectLine>? = null
}

@Composable
private fun inspectExporter(): (List<InspectLine>) -> Unit {
    val activity = LocalActivity.current as ComponentActivity
    val context = activity.applicationContext
    val state = remember(activity) { ViewModelProvider(activity)[InspectExport::class.java] }
    var launcher by remember { mutableStateOf<ActivityResultLauncher<String>?>(null) }
    DisposableEffect(activity) {
        // The proxy may unbind while SAF is foreground. Re-register with a
        // stable key so that a delayed result survives re-entering this page.
        val registration = activity.activityResultRegistry.register("inspect-export",
            ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val snapshot = state.snapshot
            state.snapshot = null
            if (uri != null) state.viewModelScope.launch {
                val message = try {
                    withContext(Dispatchers.IO) {
                        val report = inspectReport(checkNotNull(snapshot))
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                            .bufferedWriter(Charsets.UTF_8).use { it.write(report) }
                    }
                    R.string.inspect_saved
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    R.string.inspect_failed
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
        launcher = registration
        onDispose { registration.unregister() }
    }
    return { lines ->
        state.snapshot = lines
        try {
            launcher?.launch("kakushi-${System.currentTimeMillis()}.txt")
        } catch (_: ActivityNotFoundException) {
            state.snapshot = null
            Toast.makeText(activity, R.string.inspect_failed, Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
internal fun InspectLogs(proxy: ProxyClient, back: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var level by rememberSaveable { mutableIntStateOf(0) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf<List<InspectLine>?>(null) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val export = inspectExporter()
    val time = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT) }
    var pressing by remember { mutableStateOf(false) }
    val away by remember(list) { derivedStateOf { list.canScrollBackward } }
    val reading by remember(list) {
        derivedStateOf { logReading(!lines.isNullOrEmpty(), manual, away, list.isScrollInProgress) }
    }
    fun following() = reading == LogReading.Live && !pressing
    InspectWhileVisible(proxy, refresh) {
        while (true) {
            snapshotFlow { following() }.first { it }
            val data = proxy.inspect("inspectLogs")
            // A drag or long press can start during IPC.
            if (following()) {
                failed = data.has("error")
                if (!failed) {
                    lines = data.inspectRows().map {
                        InspectLine(it.getLong("time"), it.getString("level"), it.getString("text"))
                    }
                    if (lines.isNullOrEmpty()) manual = false
                }
            }
            delay(1500)
        }
    }
    val visible = remember(lines, query, level) {
        inspectFilter(lines.orEmpty(), listOf("", "debug", "info", "warning", "error")[level], query)
    }
    fun latest() {
        haptics.step()
        scope.launch {
            list.animateScrollToItem(0)
            manual = false
        }
    }
    Page(stringResource(R.string.inspect_logs), Modifier.contentEntrance(level), list, back = back, bottom = {
        BottomBarMotion(away && reading != LogReading.Live) {
            ElevatedButton(onClick = ::latest, modifier = Modifier.padding(12.dp)) {
                Icon(Icons.Rounded.KeyboardArrowUp, null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (manual) R.string.log_manual else R.string.log_auto) +
                    " · " + stringResource(R.string.log_latest))
            }
        }
    }) {
        item {
            InspectSearch(query) { query = it }
            Choices(listOf(stringResource(R.string.inspect_all), "D", "I", "W", "E"), level) { level = it }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("${visible.size} · ${stringResource(R.string.inspect_redacted)}",
                        style = MaterialTheme.typography.labelMedium)
                    if (reading == LogReading.Manual) Text(stringResource(R.string.log_manual),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
                TextButton(enabled = !lines.isNullOrEmpty(), onClick = {
                    if (manual && away) latest() else {
                        manual = !manual
                        haptics.toggle(manual)
                    }
                }) {
                    Text(stringResource(if (reading == LogReading.Manual) R.string.inspect_resume else R.string.inspect_pause))
                }
                TextButton(enabled = visible.isNotEmpty(), onClick = { export(visible) }) {
                    Text(stringResource(R.string.inspect_export))
                }
            }
        }
        inspectStatus(lines == null, failed, visible.isEmpty()) {
            failed = false
            manual = false
            list.requestScrollToItem(0)
            refresh++
        }
        items(visible) { line ->
            LogRow(line, time) { pressing = it }
            HorizontalDivider()
        }
    }
}

@Composable
private fun LogRow(line: InspectLine, time: SimpleDateFormat, press: (Boolean) -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val label = stringResource(R.string.log_copy)
    fun copy(): Boolean {
        val copied = context.copyLog(line)
        haptics.performHapticFeedback(if (copied) HapticFeedbackType.LongPress else HapticFeedbackType.Reject)
        return copied
    }
    var pressed by remember(line) { mutableStateOf(false) }
    val tint by animateColorAsState(
        if (pressed) MaterialTheme.colorScheme.primary.copy(alpha = .14f) else Color.Transparent,
        label = "Log press")
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput().background(tint)
        .semantics(mergeDescendants = true) { onLongClick(label, ::copy) }
        .pointerInput(line, context, haptics) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    press(true)
                    try { tryAwaitRelease() } finally { pressed = false; press(false) }
                },
                onLongPress = { copy() },
            )
        }.padding(horizontal = 8.dp, vertical = 5.dp)) {
        val colors = MaterialTheme.colorScheme
        Text("${time.format(Date(line.time))}   ${line.level.uppercase(Locale.ROOT)}",
            style = MaterialTheme.typography.labelSmall, color = when (line.level) {
                "error" -> colors.error
                "warning" -> colors.tertiary
                "info" -> colors.primary
                else -> colors.onSurfaceVariant
            })
        Text(line.text, style = MaterialTheme.typography.bodyMedium)
    }
}
