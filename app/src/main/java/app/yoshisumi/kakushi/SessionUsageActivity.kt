package app.yoshisumi.kakushi

import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.NumberFormat

class SessionUsageActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val changes = ViewModelProvider(this)[SessionChanges::class.java]
        setContent {
            KakushiTheme {
                if (state.running) SessionUsagePage(proxy, changes, ::finish)
                else {
                    if (state.idle) LaunchedEffect(Unit) { finish() }
                    Page(stringResource(R.string.session_usage), back = ::finish) {
                        item { SectionNote(stringResource(if (state.idle) R.string.idle else R.string.checking)) }
                    }
                }
            }
        }
    }
}

internal class SessionChanges : ViewModel() {
    var busy by mutableStateOf(false)
    var failed by mutableStateOf(false)
}

private data class UsageRank(val name: String, val rank: Int, val up: Long, val down: Long, val share: Double)
private data class UsageResult(val enabled: Boolean, val rows: List<UsageRank>)

// Search stays local: even transient Messenger arguments never contain user input.
private suspend fun ProxyClient.ranking(group: String, unknown: String): UsageResult? =
    withContext(Dispatchers.Default) {
        val args = JSONObject().put("action", "query").put("group", group)
        val rows = mutableListOf<UsageRank>()
        do {
            val page = inspect("inspectSessionUsage", args)
            if (page.has("error") || !page.has("enabled")) return@withContext null
            if (!page.optBoolean("enabled")) return@withContext UsageResult(false, emptyList())
            val before = rows.size
            for (row in page.inspectRows()) {
                rows.add(UsageRank(row.optString("name").ifEmpty { unknown }, row.optInt("rank"),
                    row.optLong("up"), row.optLong("down"), row.optDouble("share", 0.0)))
            }
            if (rows.size >= page.optInt("total")) break
            if (rows.size == before || page.optInt("next") != rows.size) return@withContext null
            args.put("offset", rows.size).put("generation", page.optLong("generation"))
        } while (true)
        UsageResult(true, rows)
    }

@Composable
private fun SessionUsagePage(proxy: ProxyClient, changes: SessionChanges, back: () -> Unit) {
    val unknown = stringResource(R.string.session_usage_unknown)
    var group by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var busy by changes::busy
    var confirm by remember { mutableStateOf(false) }
    var failed by changes::failed
    var revision by remember { mutableIntStateOf(0) }
    var result by remember(group, revision) { mutableStateOf<UsageResult?>(null) }
    var queryFailed by remember(group, revision) { mutableStateOf(false) }
    val version = revision
    val selected = group
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        query = ""
        confirm = false
        enabled = null
        result = null
        revision++
    }
    val motion = if (confirm) rememberDialogMotion { confirm = false } else null
    val closing = motion?.closing == true
    InspectWhileVisible(proxy, selected, version, busy, closing) {
        while (!closing && !busy && revision == version && group == selected) {
            val data = proxy.ranking(listOf("app", "domain", "node")[selected], unknown)
            if (busy || version != revision || selected != group) break
            result = data
            queryFailed = data == null
            if (data != null) {
                enabled = data.enabled
                if (!data.enabled) {
                    confirm = false
                    query = ""
                    group = 0
                }
            }
            delay(4000)
        }
    }
    fun change(start: Boolean) {
        if (busy || enabled == start || !proxy.state.running) return
        busy = true
        failed = false
        query = ""
        revision++
        changes.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val reply = proxy.inspect("inspectSessionUsage", JSONObject().put("action", if (start) "start" else "stop"))
                failed = reply.has("error") || !reply.has("enabled") || reply.optBoolean("enabled") != start
                if (!failed) enabled = start
            } finally {
                busy = false
            }
        }
    }
    val current = result
    val search = query
    val rows by produceState<List<UsageRank>?>(null, current, search) {
        if (current == null) value = null
        else if (search.isBlank()) value = current.rows
        else {
            delay(180)
            value = withContext(Dispatchers.Default) {
                val terms = SearchTerms(search)
                current.rows.filter { terms.matches(it.name) }
            }
        }
    }
    val visible = if (current == null) null else rows
    val percent = remember { NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 } }
    Page(stringResource(R.string.session_usage), Modifier.contentEntrance(group, ready = visible != null), back = back) {
        val recording = enabled
        if (recording != null) item {
            SettingRow(Icons.Rounded.Lock, stringResource(R.string.session_usage_record),
                if (!recording) stringResource(R.string.session_usage_notice) else null,
                checked = recording, enabled = !busy) {
                if (recording) confirm = true else change(true)
            }
        }
        if (recording == true && !busy) item {
            Choices(listOf(stringResource(R.string.session_usage_app), stringResource(R.string.session_usage_domain),
                stringResource(R.string.session_usage_node)), group) {
                group = it
                query = ""
            }
            // Text fields can save internal editing state independently of the caller.
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                InspectSearch(query) { query = it }
            }
        }
        inspectStatus(busy || current == null || (recording == true && visible == null), failed || queryFailed,
            recording == true && visible?.isEmpty() == true) { failed = false; revision++ }
        if (recording == true && !busy) itemsIndexed(visible.orEmpty()) { index, row ->
            if (index > 0) PageCardGap()
            SessionRankRow(row, percent)
        }
    }
    if (motion != null) {
        KakushiAlertDialog(scrollBody = true, onDismissRequest = { motion.close() }, modifier = motion.modifier,
            text = { motion.BackPreview(); Text(stringResource(R.string.session_usage_confirm)) },
            confirmButton = {
                TextButton({
                    if (!motion.closing && confirm && enabled == true) {
                        motion.close()
                        change(false)
                    }
                }) {
                    Text(stringResource(R.string.session_usage_stop), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
private fun SessionRankRow(row: UsageRank, percent: NumberFormat) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = colors.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 240.dp * LocalDensity.current.fontScale
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("#${row.rank}", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                        if (stacked) Spacer(Modifier.weight(1f))
                        else Text(row.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge)
                        Text(percent.format(row.share), style = MaterialTheme.typography.labelLarge)
                    }
                    if (stacked) Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
            LinearProgressIndicator(progress = { row.share.toFloat() }, modifier = Modifier.fillMaxWidth(),
                gapSize = 0.dp, drawStopIndicator = {})
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.upload) + " " + Formatter.formatShortFileSize(context, row.up),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Text(stringResource(R.string.download) + " " + Formatter.formatShortFileSize(context, row.down),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}
