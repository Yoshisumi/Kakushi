package app.yoshisumi.kakushi

import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.NumberFormat

class SessionUsageActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            KakushiTheme {
                if (state.running) SessionUsagePage(proxy, ::finish)
                else {
                    if (state.idle) LaunchedEffect(Unit) { finish() }
                    Page(stringResource(R.string.session_usage), back = ::finish) {
                        item { Section(stringResource(if (state.idle) R.string.idle else R.string.checking)) }
                    }
                }
            }
        }
    }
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
private fun SessionUsagePage(proxy: ProxyClient, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val unknown = stringResource(R.string.session_usage_unknown)
    var group by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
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
    InspectWhileVisible(proxy, selected, version, busy) {
        while (!busy && revision == version && group == selected) {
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
        scope.launch {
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
        if (recording == true && !busy) items(visible.orEmpty()) { row ->
            SessionRankRow(row, percent)
        }
    }
    if (confirm) {
        val motion = rememberDialogMotion { confirm = false }
        KakushiAlertDialog(scrollBody = true, onDismissRequest = { motion.close() }, modifier = motion.modifier,
            text = { motion.BackPreview(); Text(stringResource(R.string.session_usage_confirm)) },
            confirmButton = {
                TextButton({ motion.close { change(false) } }) {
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
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("#${row.rank}", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                Text(row.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge)
                Text(percent.format(row.share), style = MaterialTheme.typography.labelLarge)
            }
            LinearProgressIndicator(progress = { row.share.toFloat() }, modifier = Modifier.fillMaxWidth(),
                gapSize = 0.dp, drawStopIndicator = {})
            Text(stringResource(R.string.upload) + " " + Formatter.formatShortFileSize(context, row.up) +
                "   ·   " + stringResource(R.string.download) + " " + Formatter.formatShortFileSize(context, row.down),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}
