package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal enum class HomeMetric(val id: String, val label: Int) {
    Uptime("uptime", R.string.inspect_uptime),
    Connections("connections", R.string.inspect_connections),
    Memory("rss", R.string.home_widget_rss),
    Today("today", R.string.home_widget_today);

    companion object {
        fun decode(order: String) = order.split(',').mapNotNull { id ->
            entries.find { it.id == id }
        }.distinct()
    }
}

internal fun List<HomeMetric>.moved(metric: HomeMetric, by: Int): List<HomeMetric> {
    val from = indexOf(metric)
    val to = from + by
    if (from < 0 || to !in indices) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

private const val ORDER = "home_widgets"

@Composable
private fun widgetPreferences(): SharedPreferences {
    val app = LocalContext.current.applicationContext
    return remember(app) { app.getSharedPreferences("appearance", Context.MODE_PRIVATE) }
}

@Composable
internal fun selectedWidgets(): List<HomeMetric> {
    val prefs = widgetPreferences()
    fun read() = HomeMetric.decode(prefs.getString(ORDER, null).orEmpty())
    var selected by remember(prefs) { mutableStateOf(read()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ORDER || key == null) selected = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        selected = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return selected
}

@Composable
internal fun HomeWidgetsRow(first: Boolean, last: Boolean) {
    val selected = selectedWidgets()
    val prefs = widgetPreferences()
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.home_widgets)
    val labels = selected.map { stringResource(it.label) }
    SettingRow(Icons.Rounded.Home, title, if (labels.isEmpty()) stringResource(R.string.ov_off)
        else labels.joinToString(" · "), first, last, animateSummary = true) { open = true }
    if (!open) return

    val motion = rememberDialogMotion { open = false }
    val haptics = LocalHapticFeedback.current
    var order by rememberSaveable { mutableStateOf(selected.joinToString(",") { it.id }) }
    val draft = HomeMetric.decode(order)
    fun update(next: List<HomeMetric>) { order = next.joinToString(",") { it.id } }
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
        title = { Text(title) },
        text = {
            motion.BackPreview()
            LazyColumn {
                items(draft + (HomeMetric.entries - draft), key = { it.id }) { metric ->
                    val name = stringResource(metric.label)
                    val checked = metric in draft
                    BoxWithConstraints(Modifier.animateItem().fillMaxWidth()) {
                        val reorder = checked && draft.size > 1
                        val stack = reorder && maxWidth < 128.dp + 72.dp * LocalDensity.current.fontScale
                        Row(Modifier.fillMaxWidth().padding(end = if (reorder && !stack) 96.dp else 0.dp,
                            bottom = if (stack) 48.dp else 0.dp).roundedInput().toggleable(checked, role = Role.Checkbox) {
                            haptics.toggle(it)
                            update(if (it) draft + metric else draft - metric)
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(name, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyLarge)
                        }
                        if (reorder) Row(Modifier.align(if (stack) Alignment.BottomEnd else Alignment.CenterEnd)) {
                            IconButton({ haptics.step(); update(draft.moved(metric, -1)) },
                                enabled = metric != draft.first()) {
                                Icon(Icons.Rounded.KeyboardArrowUp, "${stringResource(R.string.cp_up)} · $name")
                            }
                            IconButton({ haptics.step(); update(draft.moved(metric, 1)) },
                                enabled = metric != draft.last()) {
                                Icon(Icons.Rounded.KeyboardArrowDown, "${stringResource(R.string.cp_down)} · $name")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton({
                prefs.edit { putString(ORDER, order) }
                motion.close()
            }) { Text(stringResource(R.string.p_save)) }
        },
        dismissButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
}

internal fun JSONObject.homeValue(metric: HomeMetric): Long? =
    if (metric == HomeMetric.Today) null else statusCounter(metric.id)

// Use the same counters as the speed card, on the recorder's serial worker.
internal fun JSONObject.withToday(preview: (Long, Long) -> Long?): JSONObject = apply {
    val totals = usageTotals() ?: return@apply
    preview(totals.up, totals.down)?.let { put("today", it) }
}

private suspend fun expireReading(
    at: Long,
    clock: () -> Long,
    wait: suspend (Long) -> Unit,
    current: () -> Boolean,
    clear: () -> Unit,
) {
    while (current()) {
        val age = clock() - at
        if (age !in 0L until OVERVIEW_TTL_MS) {
            clear()
            return
        }
        wait(OVERVIEW_TTL_MS - age)
    }
}

// STATUS.arg1 is zero when no foreground window needs this reading. Rotate
// it on a new visibility interval so a late Binder reply cannot repopulate it.
internal class TodayWidget {
    class Reading(val at: Long, val value: Long)
    private var windows = 0
    private var generation = 0
    val requestId: Int get() = if (windows == 0) 0 else generation
    var reading by mutableStateOf<Reading?>(null)
        private set

    fun current(now: Long) = reading?.takeIf { now - it.at in 0L until OVERVIEW_TTL_MS }?.value

    suspend fun expire(
        expected: Reading,
        clock: () -> Long = SystemClock::elapsedRealtime,
        wait: suspend (Long) -> Unit = { delay(it) },
    ) = expireReading(expected.at, clock, wait, { reading === expected }) { reading = null }

    suspend fun observe() {
        if (windows++ == 0) generation = if (generation == Int.MAX_VALUE) 1 else generation + 1
        try {
            awaitCancellation()
        } finally {
            if (--windows == 0) reading = null
        }
    }

    fun received(id: Int, status: JSONObject, now: Long) {
        if (id == 0 || id != requestId) return
        // Both processes use elapsedRealtime. A slow disk read or delivery
        // must not give an old sample another full lifetime on the screen.
        val at = status.statusCounter("todayAt")
        if (at != null && (at < (reading?.at ?: 0L) || now - at !in 0L until OVERVIEW_TTL_MS)) return
        val total = status.statusCounter("today")
        reading = if (at == null || total == null) null else Reading(at, total)
    }
}

internal class OverviewSnapshot(
    val receivedAt: Long,
    val response: JSONObject,
    val memory: WidgetTrend,
    val connections: WidgetTrend,
)

// Owned by Dashboard for one running session. Only visible items drive this
// main-thread cache; cancellation still consumes the reserved request slot.
internal class OverviewWidgetCache {
    val today = TodayWidget()
    private val windows = mutableMapOf<Any, () -> List<HomeMetric>>()
    private var nextRead = 0L
    private var publishedSlot = 0L
    var snapshot by mutableStateOf<OverviewSnapshot?>(null)
        private set

    fun current(now: Long) = snapshot?.takeIf { now - it.receivedAt in 0L until OVERVIEW_TTL_MS }

    // Independent of the Binder wait. A resumed window uses only the remaining lifetime.
    suspend fun expire(
        expected: OverviewSnapshot,
        clock: () -> Long = SystemClock::elapsedRealtime,
        wait: suspend (Long) -> Unit = { delay(it) },
    ) = expireReading(expected.receivedAt, clock, wait, { snapshot === expected }) { snapshot = null }

    // Two resumed windows can show different parts of the same grid.
    // Read their current selections at publication, not at request time.
    suspend fun <T> whileVisible(selected: () -> List<HomeMetric>, block: suspend () -> T): T {
        val window = Any()
        windows[window] = selected
        try {
            return block()
        } finally {
            windows.remove(window)
        }
    }

    suspend fun sample(
        clock: () -> Long = SystemClock::elapsedRealtime,
        inspect: suspend () -> JSONObject,
    ): Long {
        currentCoroutineContext().ensureActive()
        val now = clock()
        if (current(now) == null) snapshot = null
        if (now < nextRead) return nextRead - now
        val slot = now + OVERVIEW_INTERVAL_MS
        nextRead = slot
        val response = inspect()
        currentCoroutineContext().ensureActive()
        // A pending request in another window must not starve this one.
        // Only a newer *completed* response supersedes the result.
        if (slot > publishedSlot) {
            publishedSlot = slot
            val receivedAt = clock()
            val previous = current(receivedAt)
            fun update(metric: HomeMetric, trend: WidgetTrend?) =
                if (windows.values.any { metric in it() })
                    (trend ?: WidgetTrend.Empty).append(receivedAt, response.homeValue(metric))
                else WidgetTrend.Empty
            snapshot = if (HomeMetric.entries.none { response.homeValue(it) != null }) null
            else OverviewSnapshot(receivedAt, response,
                update(HomeMetric.Memory, previous?.memory),
                update(HomeMetric.Connections, previous?.connections))
        }
        return 0L // Recheck elapsed time after Binder returns.
    }
}

@Composable
internal fun HomeWidgets(selected: List<HomeMetric>, cache: OverviewWidgetCache) {
    if (selected.isNotEmpty()) key(cache) { WidgetGrid(selected, cache) }
}

@Composable
private fun WidgetGrid(selected: List<HomeMetric>, cache: OverviewWidgetCache) {
    val app = LocalContext.current.applicationContext as KakushiApp
    val visible = remember(selected) { mutableStateMapOf<HomeMetric, Boolean>() }
    val metrics = selected.filter { it != HomeMetric.Today && visible[it] == true }
    if (metrics.isNotEmpty()) {
        val currentSelection by rememberUpdatedState(metrics)
        cache.snapshot?.let { snapshot ->
            InspectWhileVisible(cache, snapshot) { cache.expire(snapshot) }
        }
        InspectWhileVisible(app, cache) {
            cache.whileVisible({ currentSelection }) {
                while (true) {
                    val wait = cache.sample {
                        app.proxy.inspect("inspectOverview", JSONObject().put("summary", true))
                    }
                    delay(wait)
                }
            }
        }
    }
    if (visible[HomeMetric.Today] == true) {
        InspectWhileVisible(cache) { cache.today.observe() }
        cache.today.reading?.let { reading ->
            InspectWhileVisible(cache, reading) { cache.today.expire(reading) }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        val now = SystemClock.elapsedRealtime()
        val overview = if (selected.any { it != HomeMetric.Today }) cache.current(now) else null
        val scale = LocalDensity.current.fontScale
        val columns = if (scale <= 1.3f && maxWidth >= 304.dp * scale.coerceAtLeast(1f)) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (line in selected.chunked(columns)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (metric in line) key(metric) {
                        val number = if (metric == HomeMetric.Today) cache.today.current(now) else overview?.response?.homeValue(metric)
                        val trend = when (metric) {
                            HomeMetric.Memory -> overview?.memory ?: WidgetTrend.Empty
                            HomeMetric.Connections -> overview?.connections ?: WidgetTrend.Empty
                            else -> null
                        }
                        WidgetCard(metric, number, trend, Modifier.weight(1f).fillMaxHeight().onGloballyPositioned {
                            visible[metric] = !it.boundsInWindow().isEmpty
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun WidgetCard(metric: HomeMetric, number: Long?, trend: WidgetTrend?, modifier: Modifier) {
    val context = LocalContext.current
    val value = if (number == null) "—" else when (metric) {
        HomeMetric.Uptime -> DateUtils.formatElapsedTime(number / 1000)
        HomeMetric.Connections -> number.toString()
        HomeMetric.Memory, HomeMetric.Today -> Formatter.formatShortFileSize(context, number)
    }
    val colors = MaterialTheme.colorScheme
    Surface(onClick = {
        when (metric) {
            HomeMetric.Connections -> context.openInspection("connections")
            HomeMetric.Today -> context.startActivity(Intent(context, UsageActivity::class.java))
            else -> context.openInspection("overview")
        }
    }, modifier = modifier.semantics { role = Role.Button },
        shape = RoundedCornerShape(if (LocalNothing.current) 16.dp else 20.dp), color = colors.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.Center) {
            Text(stringResource(metric.label), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            key(number == null) {
                Crossfade(value, animationSpec = tween(150), label = "Widget value") {
                    Text(it, style = MaterialTheme.typography.titleLarge)
                }
            }
            if (trend != null) TrendLine(trend)
        }
    }
}

@Composable
private fun TrendLine(trend: WidgetTrend) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    // Keep the row height stable while waiting for a second real sample.
    Canvas(Modifier.fillMaxWidth().padding(top = 3.dp).height(14.dp)) {
        val points = trend.points
        if (points.size < 2 || !trend.isFresh(SystemClock.elapsedRealtime())) return@Canvas
        val low = points.minOf { it.value }
        val high = points.maxOf { it.value }
        if (high == low) return@Canvas
        val range = high - low
        val span = maxOf(range.toDouble(), high * 0.1, 4.0)
        val duration = points.last().time - points.first().time
        val stroke = 1.5.dp.toPx()
        fun position(p: WidgetTrend.Point) = Offset(
            stroke / 2 + (size.width - stroke) * (p.time - points.first().time) / duration,
            center.y - (size.height - stroke) * (((p.value - low) - range * 0.5) / span).toFloat()
        )
        var previous = position(points.first())
        for (i in 1 until points.size) {
            val next = position(points[i])
            drawLine(ink, previous, next, stroke, StrokeCap.Round)
            previous = next
        }
    }
}
