package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.animateColorAsState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

// Each destination is a real activity, including a provider's read-only nodes.
// Only a destination identifier crosses the activity boundary.
internal fun Context.openInspection(page: String, provider: String? = null) {
    startActivity(Intent(this, ToolsActivity::class.java)
        .putExtra("page", page).putExtra("provider", provider))
}

@Composable
internal fun InspectPage(proxy: ProxyClient, back: () -> Unit) {
    val intent = LocalActivity.current?.intent
    val running = proxy.state.running
    if (!running) {
        Page(stringResource(R.string.inspect_tools), back = back) {
            item { SectionNote(stringResource(if (proxy.state.idle) R.string.idle else R.string.checking)) }
        }
        return
    }
    when (val page = intent?.getStringExtra("page")) {
        "rules", "connections" -> {
            val activity = LocalActivity.current as ComponentActivity
            val model = remember(activity, page) { ViewModelProvider(activity)[page, InspectBrowser::class.java] }
            // Dashboard replaces this identity on service session changes, not on checking.
            val session = proxy.state.overviewCache
            key(session, page) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    InspectList(proxy, page == "connections", back, remember { model.forSession(session) }, session)
                }
            }
        }
        "providers" -> InspectProviders(proxy, back)
        "nodes" -> {
            val activity = LocalActivity.current as ComponentActivity
            val model = remember(activity) { ViewModelProvider(activity)[NodeBookmarks::class.java] }
            val session = proxy.state.overviewCache
            val provider = intent.getStringExtra("provider").orEmpty()
            key(session, provider) {
                InspectNodes(proxy, provider, null, back, remember { model.forSession(session) }) {}
            }
        }
        "logs" -> InspectLogs(proxy, back)
        else -> InspectOverview(proxy, back)
    }
}

@Composable
internal fun InspectWhileVisible(
    vararg keys: Any?, minimum: Lifecycle.State = Lifecycle.State.RESUMED, block: suspend () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, minimum, *keys) {
        lifecycle.repeatOnLifecycle(minimum) { block() }
    }
}

@Composable
internal fun InspectSearch(value: String, modifier: Modifier = Modifier, change: (String) -> Unit) {
    OutlinedTextField(value, { change(it.take(180).dropLastWhile(Char::isHighSurrogate)) },
        modifier.fillMaxWidth().padding(vertical = 6.dp),
        singleLine = true, placeholder = { Text(stringResource(R.string.inspect_search)) },
        shape = RoundedCornerShape(22.dp),
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = if (value.isEmpty()) null else {
            { Action(stringResource(R.string.inspect_clear), Icons.Rounded.Close) { change("") } }
        })
}

@Composable
internal fun inspectRowColor(checked: Boolean) = with(MaterialTheme.colorScheme) {
    val color = if (checked) primaryContainer else surfaceContainer
    key(color.luminance() < .5f) { animateColorAsState(color, label = "Row selection").value }
}

@Composable
internal fun inspectAction(label: Int, target: String) =
    if (target.isBlank()) stringResource(label) else "${stringResource(label)} · $target"

@Composable
internal fun InspectRow(
    title: String, detail: String, modifier: Modifier = Modifier, checked: Boolean = false,
    contentModifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val background = inspectRowColor(checked)
    val foreground = readableForeground(background, if (checked) colors.onPrimaryContainer else colors.onSurface)
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = background, contentColor = foreground) {
        Row(contentModifier.heightIn(min = 64.dp).padding(start = 16.dp, end = 6.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 6.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium,
                    color = if (checked) foreground else readableForeground(background, colors.onSurfaceVariant))
            }
            trailing()
        }
    }
}

internal fun LazyListScope.inspectStatus(
    loading: Boolean, failed: Boolean, empty: Boolean, refreshEmpty: Boolean = false, retry: () -> Unit,
) {
    if (loading || failed || empty) item { InspectStatus(loading, failed, refreshEmpty, retry) }
}

@Composable
internal fun InspectStatus(loading: Boolean, failed: Boolean, refreshEmpty: Boolean, retry: () -> Unit) {
    when {
        failed -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.inspect_failed), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                Action(stringResource(R.string.inspect_refresh), Icons.Rounded.Refresh, retry)
            }
        }
        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        else -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionNote(stringResource(R.string.inspect_empty)) }
                if (refreshEmpty) Action(stringResource(R.string.inspect_refresh), Icons.Rounded.Refresh, retry)
            }
        }
    }
}

internal fun JSONObject.inspectRows(): List<JSONObject> {
    val a = optJSONArray("rows") ?: return emptyList()
    return List(a.length()) { a.getJSONObject(it) }
}

// Fetch page-sized messages even when a large provider needs several replies.
internal suspend fun ProxyClient.inspectAll(action: String, args: JSONObject = JSONObject()): List<JSONObject>? =
    inspectPages(action == "inspectNodes") { offset -> inspect(action, args.put("offset", offset)) }

@Composable
private fun InspectOverview(proxy: ProxyClient, back: () -> Unit) {
    val context = LocalContext.current
    var overview by remember { mutableStateOf<JSONObject?>(null) }
    InspectWhileVisible(proxy) {
        while (true) {
            overview = proxy.inspect("inspectOverview")
            delay(1500)
        }
    }
    val result = overview
    Page(stringResource(R.string.inspect_tools), back = back) {
        item {
            if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (result.has("error")) SectionNote(stringResource(R.string.inspect_failed))
            else {
                val rss = result.optLong("rss")
                val memory = if (rss > 0) "  ·  ${stringResource(R.string.home_widget_rss)} " +
                    Formatter.formatShortFileSize(context, rss) else ""
                SectionNote(stringResource(R.string.inspect_uptime) + " · " +
                    DateUtils.formatElapsedTime(result.optLong("uptime") / 1000) + memory)
                Row(horizontalArrangement = Arrangement.spacedBy(CardGap)) {
                    listOf("up" to R.string.upload, "down" to R.string.download).forEach { (key, label) ->
                        val speed = if (key == "up") proxy.state.up else proxy.state.down
                        InspectRow(stringResource(label), Formatter.formatShortFileSize(context, result.optLong(key)) +
                            "\n" + Formatter.formatShortFileSize(context, speed) + "/s", Modifier.weight(1f))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            SettingRow(Icons.Rounded.Share, stringResource(R.string.inspect_connections),
                result?.optString("connections"), last = false) { context.openInspection("connections") }
        }
        item {
            SettingRow(Icons.Rounded.Refresh, stringResource(R.string.inspect_providers),
                result?.optString("providers"), first = false, last = false) { context.openInspection("providers") }
        }
        item {
            SettingRow(Icons.AutoMirrored.Rounded.List, stringResource(R.string.inspect_rules),
                result?.optString("rules"), first = false, last = false) { context.openInspection("rules") }
        }
        item {
            SettingRow(Icons.Rounded.Star, stringResource(R.string.session_usage), first = false, last = false) {
                context.startActivity(Intent(context, SessionUsageActivity::class.java))
            }
        }
        item {
            SettingRow(Icons.Rounded.Search, stringResource(R.string.nav_dns_tools), first = false, last = false) {
                context.startActivity(Intent(context, DnsToolsActivity::class.java))
            }
        }
        item {
            SettingRow(Icons.Rounded.Info, stringResource(R.string.inspect_logs), first = false) {
                context.openInspection("logs")
            }
        }
    }
}

internal fun inspectPrevious(pages: List<Int>, expected: Int): List<Int> = when {
    pages.firstOrNull() != 0 -> listOf(0)
    pages.size > 1 && pages.last() == expected -> pages.dropLast(1)
    else -> pages
}

// prior is the last live snapshot slot strictly before the current page.
internal fun connectionPrevious(pages: List<Int>, prior: Int): List<Int> =
    pages.dropLast(1).dropLastWhile { it > prior }.ifEmpty { listOf(0) }

@Composable
private fun ConnectionSortOptions(traffic: Boolean, select: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (byTraffic in listOf(false, true)) {
            val selected = byTraffic == traffic
            FilterChip(selected, {
                if (!selected) {
                    haptics.step()
                    select(byTraffic)
                }
            }, label = {
                Text(stringResource(if (byTraffic) R.string.connection_sort_traffic else R.string.connection_sort_recent))
            }, leadingIcon = if (selected) {
                { Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
            } else null)
        }
    }
}

@Composable
private fun connectionTraffic(label: Int, total: Long?, rate: Long?): String {
    val context = LocalContext.current
    val amount = remember(context, total) { total?.let { Formatter.formatShortFileSize(context, it) } ?: "—" }
    val speed = remember(context, rate) { rate?.let { Formatter.formatShortFileSize(context, it) + "/s" } ?: "—" }
    return "${stringResource(label)}  $speed  ·  $amount"
}

@Composable
private fun InspectList(
    proxy: ProxyClient, connections: Boolean, back: () -> Unit,
    browser: InspectListState, session: OverviewWidgetCache,
) {
    val scope = rememberCoroutineScope()
    var query by browser.query
    var byTraffic by browser.byTraffic
    var history by browser.history
    var snapshot by browser.snapshot
    var before by browser.before
    val pages = history.takeIf { it.firstOrNull() == 0 } ?: listOf(0)
    var refresh by remember { mutableIntStateOf(0) }
    var refreshRules by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val offset = pages.last()
    val search = query
    val trafficFirst = byTraffic
    val version = refresh
    val poll = remember(version) { if (connections) ConnectionPoll() else null }
    // Invalidate callbacks immediately, before recomposition cancels the old request.
    fun current() = version == refresh && search == query &&
        proxy.state.running && proxy.state.overviewCache === session
    var selected by remember(version) { mutableStateOf<ConnectionIdentity?>(null) }
    var exitingDetail by remember { mutableStateOf<Pair<JSONObject, ConnectionRate?>?>(null) }
    fun reload(first: Boolean = connections) {
        if (first) {
            history = listOf(0)
            snapshot = ""
            before = 0
        }
        refreshRules = !connections && !first
        refresh++
    }
    fun previous(page: JSONObject?) {
        if (!current()) return
        history = if (connections) {
            connectionPrevious(pages, page?.optInt("prior", offset - 1) ?: offset - 1)
        } else inspectPrevious(history, offset)
        // Keep the bound during polling, even if the last survivor closes.
        before = if (connections && history.size > 1) offset else 0
        if (history.size == 1) snapshot = ""
        refreshRules = false
        refresh++
    }
    var data by remember(search, offset, trafficFirst, if (connections) version else 0) {
        mutableStateOf<JSONObject?>(null)
    }
    val action = if (connections) "inspectConnections" else "inspectRules"
    var rates by remember(search, offset, version, trafficFirst) {
        mutableStateOf(emptyMap<String, ConnectionRate>())
    }
    InspectWhileVisible(search, offset, version, trafficFirst) {
        if (search.isNotEmpty()) delay(240)
        val sampler = if (connections) ConnectionRates() else null
        try {
            do {
                if (!current()) break
                val args = JSONObject().put("offset", offset).put("q", search)
                if (connections && trafficFirst) args.put("sort", "traffic")
                if (connections && offset > 0) args.put("snapshot", snapshot)
                if (connections && before > 0) args.put("before", before)
                if (refreshRules) {
                    args.put("refresh", true)
                    refreshRules = false
                }
                val page = proxy.inspect(action, args)
                if (!current()) break
                if (connections && offset > 0 &&
                    (page.optString("error") == "snapshot" || page.optInt("total", -1) == 0)) {
                    reload()
                    break
                }
                if (!page.has("error") && offset > 0 && page.optInt("from", offset) >= page.optInt("next")) {
                    previous(page)
                    break
                }
                if (sampler != null) rates = sampler.sample(page, SystemClock.elapsedRealtime())
                selected?.let { if (page.has("error") || it.find(page.inspectRows()) == null) selected = null }
                data = page
                poll?.waitForUpdate()
            } while (connections)
        } finally {
            if (connections) rates = emptyMap()
        }
    }
    fun close(id: String?) {
        if (closing || !current() || selected != null) return
        closing = true
        scope.launch {
            try {
                val response = if (id == null) proxy.inspect("inspectCloseAll")
                else proxy.inspect("inspectClose", JSONObject().put("id", id))
                if (current()) poll?.closed(response)
            } finally { closing = false }
        }
    }
    val result = data
    val pageRates = rates
    val rows = remember(result) { result?.inspectRows().orEmpty() }
    val total = result?.optInt("total") ?: 0
    val next = result?.optInt("next") ?: 0
    val from = result?.optInt("from", offset) ?: offset
    val cursor = result?.optInt("cursor", next) ?: next
    val token = result?.optString("snapshot").orEmpty()
    val canAdvance = cursor > offset && next < total && (!connections || token.isNotEmpty())
    val time = remember { DateFormat.getTimeInstance() }
    val list = rememberLazyListState()
    val searchIndex = if (LocalNothing.current) 1 else 0
    val haptics = LocalHapticFeedback.current
    Page(stringResource(if (connections) R.string.inspect_connections else R.string.inspect_rules),
        Modifier.contentEntrance(offset to trafficFirst, ready = result != null), list, back = back) {
        item {
            // Lazy items have their own registry, including TextField's internal state.
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                InspectSearch(query) { query = it; reload(first = true) }
            }
            if (connections) ConnectionSortOptions(byTraffic) {
                byTraffic = it
                reload()
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Text(if (rows.isEmpty()) "0" else "${from + 1}–$next / $total")
                Row {
                    if (pages.size > 1) Action(stringResource(R.string.inspect_prev), Icons.AutoMirrored.Rounded.ArrowBack) {
                        if (data === result) previous(result)
                    }
                    if (canAdvance) Action(stringResource(R.string.inspect_next), Icons.AutoMirrored.Rounded.ArrowForward) {
                        if (current() && data === result) {
                            snapshot = token
                            before = 0
                            refreshRules = false
                            history = pages + cursor
                            refresh++
                        }
                    }
                    Action(stringResource(R.string.inspect_refresh), Icons.Rounded.Refresh) { reload() }
                }
                if (connections && total > 0) TextButton(onClick = { confirm = true }, enabled = !closing) {
                    Text(stringResource(R.string.inspect_close_all))
                }
            }
            if (connections && total > ConnectionOrders.LIMIT) {
                Text(stringResource(R.string.connection_limit_hint), style = MaterialTheme.typography.bodyMedium)
            }
            if (poll?.closeFailed == true) Text(stringResource(R.string.inspect_failed), color = MaterialTheme.colorScheme.error)
        }
        inspectStatus(result == null, result?.has("error") == true, rows.isEmpty()) { reload() }
        itemsIndexed(rows, key = { _, row -> if (connections) row.getString("id") else row.getInt("number") }) { index, row ->
            if (index > 0) PageCardGap()
            if (connections) {
                val route = listOf("network", "process", "rule", "chain").map { row.optString(it) }
                    .filter(String::isNotEmpty).joinToString(" · ")
                val start = row.connectionNumber("start")
                val since = remember(time, start) { start?.let { time.format(Date(it)) } ?: "—" }
                val rate = pageRates[row.getString("id")]
                val up = connectionTraffic(R.string.upload, row.connectionNumber("up"), rate?.up)
                val down = connectionTraffic(R.string.download, row.connectionNumber("down"), rate?.down)
                val identity = row.connectionIdentity()
                key(identity) {
                    val open = Modifier.roundedInput(16.dp).clickable(
                        enabled = identity != null, role = Role.Button,
                        onClickLabel = stringResource(R.string.connection_details),
                    ) {
                        if (current() && data === result) {
                            haptics.step()
                            selected = identity
                        }
                    }
                    val target = row.optString("target")
                    InspectRow(target, "$since   $route\n$up\n$down", open) {
                        if (!closing) Action(inspectAction(R.string.inspect_close, target), Icons.Rounded.Close) {
                            if (data === result) close(row.getString("id"))
                        }
                    }
                }
            } else {
                val hits = if (row.has("hits")) " · ${stringResource(R.string.inspect_hits)} ${row.optLong("hits")}" else ""
                InspectRow("${row.optInt("number")}  ${row.optString("type")}  ${row.optString("payload")}",
                    "→ ${row.optString("adapter")}$hits")
            }
        }
    }
    val detail = exitingDetail ?: selected?.let { identity ->
        identity.find(rows)?.let { it to pageRates[identity.id] }
    }
    if (detail != null) {
        ConnectionDetails(detail.first, detail.second, dismiss = { selected = null; exitingDetail = null }) { term ->
            if (current()) {
                // Retain only the outgoing view; the query takes effect now.
                exitingDetail = detail
                query = term
                reload(first = true)
                list.requestScrollToItem(searchIndex)
            }
        }
    }
    if (confirm) {
        val motion = rememberDialogMotion { confirm = false }
        KakushiAlertDialog(scrollBody = true, onDismissRequest = { motion.close() }, modifier = motion.modifier,
            text = { motion.BackPreview(); Text(stringResource(R.string.inspect_confirm_close)) },
            confirmButton = {
                TextButton(onClick = {
                    if (!motion.closing) {
                        close(null)
                        motion.close()
                    }
                }) { Text(stringResource(R.string.inspect_close_all)) }
            }, dismissButton = {
                TextButton(onClick = { motion.close() }) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}
