package app.yoshisumi.kakushi

import android.content.Intent
import android.os.Bundle
import android.os.FileObserver
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import java.util.Calendar
import java.util.GregorianCalendar
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class UsageActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prompt = ViewModelProvider(this)[UsagePrompt::class.java]
        setContent { KakushiTheme { UsagePage(state, prompt, ::finish) } }
    }
}

@Composable
internal fun UsageSettingsRow(@Suppress("UNUSED_PARAMETER") state: Dashboard) {
    val context = LocalContext.current
    SettingRow(Icons.AutoMirrored.Rounded.List, stringResource(R.string.usage_title), first = false, last = false) {
        context.startActivity(Intent(context, UsageActivity::class.java))
    }
}

@Composable
internal fun LiveTraffic(state: Dashboard) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val stage by lifecycle.currentStateAsState()
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            show = usageAccess.withLock {
                withContext(Dispatchers.IO) {
                    runCatching { UsageFile(context.noBackupFilesDir).read(settingsOnly = true).chart }.getOrDefault(false)
                }
            }
        }
    }
    if (!show || !state.running) return
    var visible by remember { mutableStateOf(false) }
    val title = stringResource(R.string.usage_title)
    Box(Modifier.fillMaxWidth().onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
        .roundedInput(plotRadius).clickable(onClickLabel = title) { context.startActivity(Intent(context, UsageActivity::class.java)) }) {
        // Measure both weighted columns (rounding can differ by a pixel) even
        // when sampling is stopped. Only the real peaks are drawn or announced.
        val sample = stringResource(R.string.usage_peak, remember { speedText(Long.MAX_VALUE) })
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}.drawWithContent {}) {
            repeat(2) {
                Text(sample, Modifier.weight(1f).padding(end = plotGutter, top = plotHeight).heightIn(min = 24.dp),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
        if (visible && stage == Lifecycle.State.RESUMED) {
            Row(Modifier.matchParentSize()) { LiveSeries(state) }
        }
    }
}

private const val WINDOW = 30
private val plotHeight = 40.dp
private val plotGutter = 10.dp
private val plotRadius = 4.dp

@Composable
private fun RowScope.LiveSeries(state: Dashboard) {
    val up = remember { LongArray(WINDOW + 1) }
    val down = remember { LongArray(WINDOW + 1) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(state) {
        // Only read the existing status snapshot. Flat and zero samples must
        // still move old peaks out of the window, without more Binder traffic.
        while (isActive) {
            val u = state.up.coerceAtLeast(0)
            val d = state.down.coerceAtLeast(0)
            if (up.any { it != u } || down.any { it != d }) {
                up.copyInto(up, endIndex = WINDOW + 1, startIndex = 1)
                down.copyInto(down, endIndex = WINDOW + 1, startIndex = 1)
                up[WINDOW] = u
                down[WINDOW] = d
                tick++
            }
            delay(1000)
        }
    }
    val position = animateFloatAsState(tick.toFloat(), tween(180), label = "Traffic")
    listOf(up, down).forEachIndexed { index, values ->
        val peak = values.maxOrNull() ?: 0L
        val ink = if (index == 0) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
        val path = remember { Path() }
        val fillClip = remember { Path() }
        Column(Modifier.weight(1f).padding(end = plotGutter)) {
            Canvas(Modifier.fillMaxWidth().height(plotHeight)) {
                val inset = 2.dp.toPx()
                if (size.minDimension <= inset * 2) return@Canvas
                val right = size.width - inset
                val bottom = size.height - inset
                val step = (right - inset) / (WINDOW - 1)
                val shift = (tick - position.value).coerceIn(0f, 1f)
                fun y(i: Int) = bottom - values[i].toFloat() / peak.coerceAtLeast(1) * (bottom - inset)
                // End the scrolling line at the window edges so both round caps stay visible.
                path.rewind()
                path.moveTo(inset, lerp(y(1), y(0), shift))
                for (i in 1 until WINDOW) path.lineTo(inset + (i - 1 + shift) * step, y(i))
                path.lineTo(right, lerp(y(WINDOW), y(WINDOW - 1), shift))
                drawPath(path, ink, style = Stroke(1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                if (peak > 0) {
                    path.lineTo(right, bottom)
                    path.lineTo(inset, bottom)
                    path.close()
                    fillClip.rewind()
                    fillClip.addRoundRect(RoundRect(inset, 0f, right, bottom, cornerRadius = CornerRadius(plotRadius.toPx())))
                    clipPath(fillClip) { drawPath(path, ink.copy(alpha = .12f)) }
                }
            }
            val direction = stringResource(if (index == 0) R.string.upload else R.string.download)
            val label = stringResource(R.string.usage_peak, speedText(peak))
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.heightIn(min = 24.dp).clearAndSetSemantics {
                    contentDescription = "$direction · $label"
                })
        }
    }
}

// A returning Home or recreated page must also wait for an accepted edit.
private val usageAccess = Mutex()

internal class UsagePrompt : ViewModel() {
    var confirming by mutableStateOf(false)
}

internal class UsageUi {
    var history by mutableStateOf<UsageHistory?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set

    suspend fun reload(read: () -> UsageHistory) = usageAccess.withLock {
        val result = withContext(Dispatchers.IO) { runCatching(read) }
        history = result.getOrNull()
        failed = result.isFailure
    }

    suspend fun save(write: () -> UsageHistory): Boolean {
        if (saving) return false
        saving = true
        try {
            return withContext(NonCancellable) {
                usageAccess.withLock {
                    val result = withContext(Dispatchers.IO) { runCatching(write) }
                    result.onSuccess { history = it }
                    failed = result.isFailure
                    result.isSuccess
                }
            }
        } finally {
            saving = false
        }
    }
}

@Composable
private fun UsagePage(state: Dashboard, prompt: UsagePrompt, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val refresh = remember { Channel<Unit>(Channel.CONFLATED) }
    val ui = remember { UsageUi() }
    var today by remember { mutableIntStateOf(GregorianCalendar().usageDay()) }
    var confirming by prompt::confirming
    var period by rememberSaveable { mutableStateOf(UsagePeriod.DAY) }
    var offset by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val store = withContext(Dispatchers.IO) { UsageFile(context.noBackupFilesDir) }
            @Suppress("DEPRECATION")
            val observer = object : FileObserver(store.file.parent!!, FileObserver.MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == store.file.name) refresh.trySend(Unit)
                }
            }
            observer.startWatching()
            try {
                while (isActive) {
                    ui.reload { store.read() }
                    val now = GregorianCalendar()
                    today = now.usageDay()
                    now.add(Calendar.DATE, 1)
                    now.set(Calendar.HOUR_OF_DAY, 0)
                    now.set(Calendar.MINUTE, 0)
                    now.set(Calendar.SECOND, 0)
                    withTimeoutOrNull((now.timeInMillis - System.currentTimeMillis()).coerceAtLeast(1000L)) {
                        refresh.receive()
                    }
                }
            } finally {
                observer.stopWatching()
            }
        }
    }
    fun save(resetOffset: Boolean = false, change: UsageFile.() -> UsageHistory) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (ui.save { UsageFile(context.noBackupFilesDir).change() } && resetOffset) offset = 0
        }
    }
    val data = ui.history
    val failed = ui.failed
    val saving = ui.saving
    // Survive LazyColumn disposal, but never carry a bar into another date range.
    val days = remember(today, period, offset) { period.days(today, offset) }
    val bars = remember(data, days) { data?.bars(days).orEmpty() }
    val empty = remember(bars) { bars.none { it.up != 0L || it.down != 0L } }
    val selection = remember(days, empty) { mutableIntStateOf(-1) }
    val oldest = remember(data, today) { data?.hours?.keys?.minOrNull()?.div(100) ?: today }
    Page(stringResource(R.string.usage_title), back = back) {
        if (failed) item {
            Text(stringResource(R.string.usage_error), Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
        }
        if (data != null) {
            item(key = "usage-history") {
                Choices(listOf(stringResource(R.string.usage_day), stringResource(R.string.usage_week),
                    stringResource(R.string.usage_month)), period.ordinal) {
                    period = UsagePeriod.entries[it]
                    offset = 0
                }
                UsageChart(days, bars, selection, empty, days.first() > oldest, offset > 0) {
                    offset = (offset + it).coerceAtLeast(0)
                }
                Spacer(Modifier.height(16.dp))
            }
            item {
                SettingRow(Icons.Rounded.Home, stringResource(R.string.usage_chart), last = false,
                    checked = data.chart, enabled = !saving) {
                    save { update { it.copy(chart = !it.chart) } }
                }
            }
            item {
                SettingRow(Icons.Rounded.Lock, stringResource(R.string.usage_record), stringResource(R.string.usage_local),
                    first = false, last = false, checked = data.recording, enabled = !saving) {
                    val enabled = ui.history?.recording
                    if (enabled != null) save { recording(!enabled) }
                }
            }
        }
        if (state.running) item {
            SettingRow(Icons.Rounded.Star, stringResource(R.string.session_usage), first = data == null,
                last = data == null && !failed) {
                context.startActivity(Intent(context, SessionUsageActivity::class.java))
            }
        }
        if (data != null || failed) item {
            SettingRow(Icons.Rounded.Delete, stringResource(R.string.usage_clear), first = data == null && !state.running,
                enabled = !saving && (failed || !data?.hours.isNullOrEmpty())) { confirming = true }
        }
    }
    if (confirming) {
        val motion = rememberDraftMotion { confirming = false }
        KakushiAlertDialog(scrollBody = true, onDismissRequest = { motion.close() }, modifier = motion.modifier,
            text = { motion.BackPreview(); Text(stringResource(R.string.usage_confirm)) },
            confirmButton = {
                TextButton({
                    if (!motion.closing && confirming) {
                        motion.close()
                        save(resetOffset = true) { clear() }
                    }
                }) {
                    Text(stringResource(R.string.usage_clear), color = MaterialTheme.colorScheme.error)
                }
            }, dismissButton = {
                TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}

@Composable
private fun UsageChart(
    days: List<Int>, bars: List<UsageBytes>, selection: MutableIntState, empty: Boolean,
    previous: Boolean, next: Boolean, move: (Int) -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    fun date(day: Int) = GregorianCalendar(day / 10000, day / 100 % 100 - 1, day % 100, 12, 0).timeInMillis
    val range = remember(days, context) {
        DateUtils.formatDateRange(context, date(days.first()), date(days.last()),
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH or
                if (days.size > 7) DateUtils.FORMAT_NO_MONTH_DAY else 0)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ move(1) }, enabled = previous) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.usage_previous))
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Text(range, Modifier.contentEntrance(days), style = MaterialTheme.typography.titleMedium)
        }
        IconButton({ move(-1) }, enabled = next) {
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, stringResource(R.string.usage_next))
        }
    }
    val selected = selection.intValue
    val total = remember(bars) { bars.fold(UsageBytes(), UsageBytes::plus) }
    val shown = bars.getOrNull(selected) ?: total
    val max = remember(bars) { bars.maxOf { it.up.toDouble() + it.down }.coerceAtLeast(1.0) }
    val upload = colors.onSurfaceVariant
    val download = colors.primary
    val fills = remember(bars, upload, download) {
        bars.map { value ->
            when {
                value.up == 0L -> SolidColor(download)
                value.down == 0L -> SolidColor(upload)
                else -> {
                    // A hard stop in canvas coordinates keeps the stack seamless inside one outline.
                    val split = 1f - (value.down / max).toFloat()
                    Brush.verticalGradient(0f to upload, split to upload, split to download, 1f to download)
                }
            }
        }
    }
    val upLabel = stringResource(R.string.upload)
    val downLabel = stringResource(R.string.download)
    val upText = remember(context, shown.up) { Formatter.formatShortFileSize(context, shown.up) }
    val downText = remember(context, shown.down) { Formatter.formatShortFileSize(context, shown.down) }
    val caption = when {
        selected < 0 -> stringResource(R.string.usage_chart_total)
        days.size == 1 -> usageHour(selected)
        else -> remember(context, days, selected) {
            DateUtils.formatDateTime(context, date(days[selected]),
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NUMERIC_DATE or DateUtils.FORMAT_NO_YEAR)
        }
    }
    val haptics = LocalHapticFeedback.current
    val emphasis = animateFloatAsState(if (selected >= 0) 1f else 0f, tween(100), label = "Usage selection")
    Surface(Modifier.contentEntrance(days), shape = RoundedCornerShape(if (LocalNothing.current) 16.dp else 20.dp),
        color = colors.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(caption, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (selected >= 0) {
                    IconButton({ selection.intValue = -1 }) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.usage_chart_reset))
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 252.dp * LocalDensity.current.fontScale) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        UsageAmount(upLabel, upText, upload)
                        UsageAmount(downLabel, downText, download)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        UsageAmount(upLabel, upText, upload, Modifier.weight(1f))
                        UsageAmount(downLabel, downText, download, Modifier.weight(1f))
                    }
                }
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 112.dp), contentAlignment = Alignment.Center) {
                val count = bars.size
                val input = if (empty) Modifier else Modifier.pointerInput(selection, count, haptics) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val gesture = UsageChartGesture(count, size.width, down.position.x, down.position.y,
                            viewConfiguration.touchSlop)
                        val previousBar = selection.intValue
                        var held = false
                        var remaining = viewConfiguration.longPressTimeoutMillis
                        while (true) {
                            val event = if (held || gesture.dragging) awaitPointerEvent()
                                else this.withTimeoutOrNull(remaining) { awaitPointerEvent() }
                            if (event == null) {
                                held = true
                                selection.intValue = gesture.bar
                                continue
                            }
                            val change = event.changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed) break
                            val tracking = gesture.move(change.position.x, change.position.y, change.uptimeMillis) {
                                haptics.step()
                            }
                            if (!tracking) break
                            if (!change.pressed) {
                                change.consume()
                                selection.intValue = gesture.release(previousBar, held)
                                return@awaitEachGesture
                            }
                            if (gesture.dragging) {
                                change.consume()
                                selection.intValue = gesture.bar
                            } else {
                                remaining = viewConfiguration.longPressTimeoutMillis - (change.uptimeMillis - down.uptimeMillis)
                                awaitPointerEvent(PointerEventPass.Final)
                                if (change.isConsumed) break
                            }
                        }
                        if (held || gesture.dragging) selection.intValue = previousBar
                    }
                }.semantics {
                    contentDescription = range
                    stateDescription = "$caption, $upLabel $upText, $downLabel $downText"
                    progressBarRangeInfo = ProgressBarRangeInfo((selected + 1).toFloat(), 0f..bars.size.toFloat(),
                        bars.size - 1)
                    setProgress {
                        val index = usageProgressIndex(it, count)
                        val changed = index != selection.intValue
                        selection.intValue = index
                        changed
                    }
                }
                Canvas(Modifier.matchParentSize().then(input)) {
                    val slot = size.width / bars.size
                    val width = (slot * .68f).coerceAtMost(24.dp.toPx())
                    val tickHeight = 1.dp.toPx()
                    val tickRadius = CornerRadius(minOf(width, tickHeight) / 2)
                    val radius = minOf(width / 2, 4.dp.toPx())
                    val dim = 1f - emphasis.value * .45f
                    bars.forEachIndexed { i, value ->
                        val x = (i + .5f) * slot - width / 2
                        val height = ((value.up.toDouble() + value.down) / max).toFloat() * size.height
                        if (i == selected) drawRoundRect(colors.primary.copy(alpha = .14f * emphasis.value),
                            Offset(i * slot, 0f), Size(slot, size.height), CornerRadius(minOf(slot / 2, 8.dp.toPx())))
                        if (height < tickHeight) drawRoundRect(colors.outlineVariant,
                            Offset(x, size.height - tickHeight), Size(width, tickHeight), tickRadius)
                        if (height > 0f) drawRoundRect(fills[i], Offset(x, size.height - height), Size(width, height),
                            CornerRadius(minOf(radius, height / 2)), alpha = if (i == selected) 1f else dim)
                    }
                }
                if (empty) Text(stringResource(R.string.usage_empty), color = colors.onSurfaceVariant)
            }
            BoxWithConstraints(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
                val compact = days.size == 1 && maxWidth < 120.dp * LocalDensity.current.fontScale
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (index in listOf(0, bars.size / 2, bars.lastIndex)) {
                        val label = when {
                            days.size > 1 -> (days[index] % 100).toString()
                            compact -> index.toString()
                            else -> usageHour(index)
                        }
                        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun usageHour(hour: Int) = hour.toString().padStart(2, '0') + ":00"

@Composable
private fun UsageAmount(label: String, amount: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(10.dp)) { drawCircle(color) }
            Text(label, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium)
        }
        Text(amount, style = MaterialTheme.typography.titleLarge)
    }
}
