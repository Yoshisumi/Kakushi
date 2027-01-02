package app.yoshisumi.kakushi

import android.os.SystemClock
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

internal enum class Tool(val key: String, val title: Int, val live: Boolean = false) {
    Overview("overview", R.string.rt_overview, true),
    Connections("connections", R.string.inspect_connections, true),
    Logs("logs", R.string.inspect_logs, true),
    History("history", R.string.usage_title),
    Ranking("ranking", R.string.session_usage),
    Groups("groups", R.string.probe_title),
    Providers("providers", R.string.inspect_providers),
    Rules("rules", R.string.inspect_rules),
    Dns("dns", R.string.nav_dns_tools),
    Geo("geo", R.string.nav_resources),
}

// Keep resource-backed UI labels out of the standalone JVM pairing protocol.
internal val OpenWrtCapabilities.tools get() = Tool.entries.filter { allows("tools.${it.key}") }

internal class Source(val offset: Int, val kind: String, val ref: String, val name: String,
    val parent: Browser, val query: String, val view: String)

internal data class Browser(
    val tool: Tool = Tool.Overview, val choice: Int = 0, val search: String = "",
    val pages: List<Int> = listOf(0), val stamp: String = "", val source: Source? = null,
    val before: Int = 0,
) {
    val offset get() = pages.last()
    val table get() = tool == Tool.Groups || tool == Tool.Providers || tool == Tool.Ranking
    val op get() = if (source != null) "tools.nodes" else "tools.${tool.key}"
    fun select(tab: Tool) = if (tab == tool) source?.parent ?: this else Browser(tab)
    fun searchFor(next: Browser, input: String) = when {
        source != null && next === source.parent -> source.query
        tool != next.tool || source !== next.source -> ""
        else -> input
    }
    fun firstPage(query: String = search) = copy(search = query, pages = listOf(0), stamp = "", before = 0)
    fun previous(data: JSONObject): Browser {
        // Live ranks shrink as connections close. Bound a backward read by the
        // current snapshot slot, not by its rank or a fixed page length.
        val history = if (tool == Tool.Connections)
            connectionPrevious(pages, data.optInt("prior", offset - 1)) else pages.dropLast(1)
        return if (history.size <= 1) firstPage()
            else copy(pages = history, before = if (tool == Tool.Connections) offset else 0)
    }
    fun advance(data: JSONObject): Browser? {
        val next = data.optInt("next")
        val cursor = data.optInt("cursor", next)
        if (next >= data.optInt("total") || cursor <= offset) return null
        val token = when (tool) {
            Tool.Connections -> {
                val snapshot = data.opt("snapshot") as? String ?: return null
                if (!validToolSnapshot(snapshot) || offset > 0 && snapshot != stamp) return null
                snapshot
            }
            Tool.Ranking -> data.optString("generation")
            else -> ""
        }
        return copy(pages = pages + cursor, stamp = token, before = 0)
    }
    fun args(): JSONObject {
        val a = JSONObject().put("offset", offset)
        if (source != null) return a.put("source", source.offset).put("owner", source.ref).put("kind", source.kind)
        return when (tool) {
            Tool.Connections -> a.put("q", search).put("traffic", choice == 1).put("snapshot", stamp)
                .apply { if (before > 0) put("before", before) }
            Tool.Rules -> a.put("q", search)
            Tool.History -> a.put("period", UsagePeriod.entries[choice].name)
            Tool.Ranking -> a.put("group", listOf("app", "domain", "node")[choice]).put("generation", stamp)
            Tool.Groups, Tool.Providers -> a
            else -> JSONObject()
        }
    }
}

private class Request(val op: String, val args: JSONObject) {
    val count get() = args.optJSONArray("targets")?.length() ?: 1
}
private class Confirmation(val label: Int, val detail: String, val commands: List<Request>)

// A cancellation belongs to this batch even while no screen is collecting.
internal class ToolBatch(val planned: Int) {
    var completed by mutableIntStateOf(0)
    var cancelled by mutableStateOf(false)
        private set
    fun cancel() { cancelled = true }
}

private class ToolScreen(private val remote: RemoteDevice, private val writes: RemoteCommands) {
    val tabs = remote.openWrt?.tools ?: Tool.entries
    val router = remote.router

    private var committed: Deferred<Boolean>? = null
    val batch get() = writes.batch
    var browser by mutableStateOf(Browser(writes.tool.takeIf { it in tabs } ?: tabs.first(), writes.choice),
        referentialEqualityPolicy())
        private set
    var result by mutableStateOf<JSONObject?>(null)
        private set
    var rates by mutableStateOf(emptyMap<String, ConnectionRate>())
    var error by mutableIntStateOf(0)
    var paused by writes::paused
    var busy by mutableStateOf(false)
    var writing by mutableStateOf(false)
    var progress by mutableStateOf("")
    var feedback by mutableStateOf(ToolBatchFeedback())
    var confirmation by mutableStateOf<Confirmation?>(null)
    var detail by mutableStateOf<JSONObject?>(null)
    var search by mutableStateOf("")
    var level by writes::level
    var dnsType by writes::dnsType
    val delays = mutableStateMapOf<String, Int>()
    private var queue: Channel<List<Request>>? = null

    fun show(next: Browser) {
        if (writing || browser === next || next.tool !in tabs) return
        search = browser.searchFor(next, search)
        if (browser.tool != next.tool || browser.source !== next.source) {
            level = 0
            dnsType = 0
            paused = false
        }
        detail = null
        confirmation = null
        delays.clear()
        feedback = ToolBatchFeedback()
        result = null
        error = 0
        // Never carry a search, cursor, source, row or view into a new window.
        writes.tool = next.tool
        writes.choice = next.choice
        browser = next
        queue?.trySend(emptyList())
    }

    fun refresh() {
        if (writing) return
        if (error != 0 && browser.offset > 0) {
            show(browser.firstPage())
        } else queue?.trySend(emptyList())
    }

    fun ask(label: Int, text: String, op: String, args: JSONObject = JSONObject()) {
        val data = result ?: return
        if (busy || writing || error != 0) return
        confirmation = Confirmation(label, text, listOf(Request("tools.$op",
            args.put("confirm", true).put("view", data.optString("view")))))
    }

    fun updateProviders(rows: List<JSONObject>) {
        val data = result ?: return
        if (busy || writing || error != 0 || rows.isEmpty()) return
        confirmation = Confirmation(R.string.inspect_update_all,
            "(${rows.size})\n" + rows.take(3).joinToString("\n") { it.optString("name") } +
                if (rows.size > 3) "\n…" else "",
            object : AbstractList<Request>() {
                override val size = rows.size
                override fun get(index: Int): Request {
                    val row = rows[index]
                    return Request("tools.update", JSONObject().put("source", row.getInt("position"))
                        .put("owner", row.getString("owner")).put("view", data.getString("view")).put("confirm", true))
                }
            })
    }

    fun submit(commands: List<Request>) {
        val requests = queue ?: return
        if (writing || busy || error != 0 || result == null || commands.isEmpty()) return
        writing = true
        feedback = ToolBatchFeedback(planned = when (commands.first().op) {
            "tools.delay" -> commands.sumOf { it.count }
            "tools.update" -> commands.size
            else -> 0
        })
        // The resumed consumer can disappear before receiving the batch. Start
        // a confirmed write now; it remains the consumer's only pending work.
        if (confirmation?.commands === commands) {
            val view = result?.optString("view")
            val batch = ToolBatch(feedback.planned)
            committed = writes.commit(batch) { execute(commands, view, batch) }
        }
        if (!requests.trySend(commands).isSuccess) {
            feedback = ToolBatchFeedback()
            writing = false
        }
    }

    fun probe(rows: List<JSONObject>) {
        submit(toolProbes(rows).map {
            Request("tools.delay", browser.args().put("offset", it.offset).put("targets", JSONArray(it.targets)))
        })
    }

    private suspend fun read(page: Browser): JSONObject {
        val first = call(page.op, page.args())
        if (!page.table) return first
        page.source?.let { controlCheck(first.opt("view") == it.view) }
        if (page.tool == Tool.Ranking && page.offset > 0) controlCheck(first.opt("generation") == page.stamp)
        return withContext(Dispatchers.Default) {
            toolTable(page.op, page.offset, first, { offset, total ->
                progress = "$offset / $total"
                !feedback.cancelled && browser === page
            }) { offset, generation ->
                val args = page.args().put("offset", offset)
                if (page.tool == Tool.Ranking) args.put("generation", generation)
                call(page.op, args)
            }
        }
    }

    private suspend fun call(op: String, args: JSONObject) = withContext(Dispatchers.IO) {
        remote.call(op, args).also { reply ->
            // Reject malformed tables here, before composing any rows.
            if (reply.has("rows")) reply.inspectRows()
        }
    }

    private suspend fun execute(batch: List<Request>, view: String?, accepted: ToolBatch? = null) {
        for (action in batch) {
            currentCoroutineContext().ensureActive()
            if (accepted?.cancelled ?: feedback.cancelled) break
            if (accepted == null && batch.size > 1) progress = "${feedback.completed} / ${feedback.planned}"
            val reply = call(action.op, action.args)
            if (action.op == "tools.delay" || action.op == "tools.update")
                controlCheck(reply.opt("view") == view)
            if (action.op == "tools.lookup") result = reply
            if (action.op == "tools.delay") {
                val targets = action.args.getJSONArray("targets")
                val values = reply.getJSONArray("delays")
                controlCheck(values.length() == targets.length() &&
                    (0 until values.length()).all { (values.opt(it) as? Int)?.let { ms -> ms >= 0 } == true })
                for (i in 0 until targets.length()) {
                    delays[targets.getString(i)] = values.getInt(i)
                }
            }
            if (accepted != null) accepted.completed += action.count
            // The active batch disappears before readback. Keep this screen's
            // count current without taking the receipt from a future observer.
            if (feedback.planned > 0) feedback = feedback.copy(
                completed = accepted?.completed ?: (feedback.completed + action.count)
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run(atTop: () -> Boolean) {
        writes.awaitWrite()
        feedback = ToolBatchFeedback()
        val requests = Channel<List<Request>>(Channel.CONFLATED)
        queue = requests
        val samples = ConnectionRates()
        var session = ""
        requests.trySend(emptyList())
        try {
            while (currentCoroutineContext().isActive) {
                val commands = select<List<Request>?> {
                    requests.onReceive { it }
                    onTimeout(2500L) { null }
                }
                val page = browser
                if (commands == null && (!page.tool.live || paused || page.offset != 0 ||
                        confirmation != null || detail != null || error != 0 || !atTop())) continue
                busy = true
                error = 0
                try {
                    val batch = commands.orEmpty()
                    val view = result?.optString("view")
                    val write = committed
                    if (write != null && batch.isNotEmpty()) write.await() else execute(batch, view)
                    if (batch.firstOrNull()?.op in listOf("tools.delay", "tools.lookup")) continue
                    if (batch.isNotEmpty() && page.tool in listOf(Tool.Ranking, Tool.Connections)) {
                        browser = page.firstPage()
                        result = null
                    }
                    val requested = browser
                    progress = ""
                    feedback = feedback.forRead(afterWrite = batch.isNotEmpty())
                    val data = read(requested)
                    if (browser !== requested) continue
                    if (requested.tool == Tool.Connections) {
                        if (requested.offset > 0 && data.optJSONArray("rows")?.length() == 0) {
                            show(requested.previous(data))
                            continue
                        }
                        if (session != data.optString("view")) {
                            session = data.optString("view")
                            samples.sample(JSONObject(), 0)
                        }
                        rates = samples.sample(data, SystemClock.elapsedRealtime())
                    }
                    if (requested.source != null) delays.clear()
                    result = data
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (browser === page || !commands.isNullOrEmpty()) {
                        error = if (router && e is DeviceControlFailure && e.code == "offline")
                            R.string.idle else remoteError(e)
                        result = null
                    }
                } finally {
                    progress = ""
                    // Keep the count until a live observer has read back the
                    // matching tool. A cancelled observer must not consume it.
                    if (currentCoroutineContext().isActive) writes.takeReceipt(browser.tool)?.let { feedback = it }
                    if (feedback.cancelled) feedback = feedback.copy(cancelled = false)
                    if (!commands.isNullOrEmpty()) {
                        committed = null
                        writing = false
                    }
                    busy = false
                }
            }
        } finally {
            queue = null
            requests.cancel()
            writing = false
            delays.clear()
            feedback = ToolBatchFeedback()
            committed = null
            progress = ""
            detail = null
            confirmation = null
            result = null
        }
    }
}

@Composable
internal fun RemoteToolsPage(remote: RemoteDevice, back: () -> Unit) {
    key(remote) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            val activity = LocalActivity.current as ComponentActivity
            val writes = remember(activity, remote) { remote.bind(ViewModelProvider(activity)[RemoteWrites::class.java]) }
            writes.Feedback()
            val screen = remember(remote, writes) { ToolScreen(remote, writes) }
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val list = rememberLazyListState()
            val page = screen.browser
            val data = screen.result
            val haptic = LocalHapticFeedback.current
            LaunchedEffect(lifecycle, screen) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    screen.run { !list.isScrollInProgress && list.firstVisibleItemIndex == 0 }
                }
            }
            // This is a new data set. Reset the empty list under the loading
            // state; animate the result only when it is ready, not each poll.
            LaunchedEffect(page) { list.requestScrollToItem(0) }
            val query = screen.search
            LaunchedEffect(query, page.tool, screen.writing) {
                if (!screen.writing && (page.tool == Tool.Connections || page.tool == Tool.Rules)) {
                    delay(400)
                    if (page.tool == screen.browser.tool && query == screen.search && query != screen.browser.search)
                        screen.show(screen.browser.firstPage(query))
                }
            }
            val resources = LocalResources.current
            val matches = remember(data, query, page, resources) { mutableStateOf<List<JSONObject>?>(null) }
            LaunchedEffect(data, query, page, resources) {
                if (data != null && page.table) matches.value = withContext(Dispatchers.Default) {
                    val terms = SearchTerms(query)
                    val numbered: (Int) -> String = { resources.getString(R.string.device_control_group_number, it) }
                    data.inspectRows().filter {
                        ensureActive()
                        terms.matchesToolRow(it, numbered)
                    }
                }
            }
            val rows = remember(data, query, screen.level, page, matches.value) {
                if (page.table) return@remember matches.value.orEmpty()
                val all = data?.inspectRows().orEmpty()
                when {
                    page.tool == Tool.Logs -> {
                        val level = listOf("", "debug", "info", "warning", "error")[screen.level]
                        val terms = SearchTerms(screen.search)
                        all.filter { (level.isEmpty() || it.optString("level") == level) &&
                            terms.matches(it.optString("level"), it.optString("text")) }
                    }
                    else -> all
                }
            }
            val destination = Triple(page.tool to page.source, page.choice, page.offset)
            val ready = screen.error != 0 || data != null && (!page.table || matches.value != null)
            Page(stringResource(R.string.inspect_tools), Modifier.contentEntrance(destination, ready), list,
                back = back, actions = {
                val refresh = HeaderAction(R.string.inspect_refresh, Icons.Rounded.Refresh,
                    !screen.busy && !screen.writing, screen::refresh)
                if (!page.tool.live) HeaderActions(refresh)
                else HeaderActions(
                    HeaderAction(if (screen.paused) R.string.inspect_resume else R.string.inspect_pause,
                        if (screen.paused) Icons.Rounded.PlayArrow else ImageVector.vectorResource(R.drawable.playback_pause),
                        !screen.writing) {
                        screen.paused = !screen.paused
                        if (!screen.paused) screen.refresh()
                    },
                    refresh,
                )
            }) {
                item {
                    Section(remote.name)
                    val activeChip = remember { BringIntoViewRequester() }
                    val strip = rememberScrollState()
                    Row(Modifier.horizontalScroll(strip), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        screen.tabs.forEach { tab ->
                            val selected = page.tool == tab
                            FilterChip(selected, {
                                haptic.step()
                                screen.show(screen.browser.select(tab))
                            }, { Text(stringResource(tab.title)) },
                                modifier = if (selected) Modifier.bringIntoViewRequester(activeChip) else Modifier,
                                enabled = !screen.writing)
                        }
                    }
                    // Overview shortcuts can open a tab beyond the visible chips.
                    LaunchedEffect(page.tool, strip.viewportSize) {
                        if (strip.viewportSize > 0) activeChip.bringIntoView()
                    }
                    AnimatedContent(page.tool, label = "Runtime filters") { tab ->
                        if (tab == page.tool) ToolFilters(screen, page)
                    }
                    if (screen.error != 0) Text(stringResource(screen.error), color = MaterialTheme.colorScheme.error)
                    val feedback = screen.feedback
                    val batch = screen.batch
                    if (batch == null && feedback.planned > 0 && screen.progress.isEmpty())
                        SectionNote(stringResource(R.string.rt_completed, feedback.completed, feedback.planned))
                    if (batch != null || screen.writing || screen.busy && (data == null || page.table) ||
                        data != null && page.table && matches.value == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (batch != null && batch.planned > 1) BatchProgress(batch)
                        else if (screen.progress.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                            SectionNote(screen.progress)
                            Action(stringResource(android.R.string.cancel), Icons.Rounded.Close, !feedback.cancelled) {
                                screen.feedback = screen.feedback.copy(cancelled = true)
                            }
                        }
                    }
                }
                if (data != null && (!page.table || matches.value != null)) {
                    item { ToolHeader(screen, page, data, rows) }
                    if (rows.isEmpty() && data.has("rows")) item { SectionNote(stringResource(R.string.inspect_empty)) }
                    toolRows(screen, page, rows)
                    if (rows.size > 8 && data.has("next")) item { ToolPager(screen, page, data) }
                }
            }
            ToolConfirmation(screen, remote.name)
            screen.detail?.let { row ->
                ConnectionDetails(row, screen.rates[row.optString("id")], { screen.detail = null }) {
                    screen.search = it
                }
            }
        }
    }
}

@Composable
private fun ToolFilters(screen: ToolScreen, page: Browser) {
    Column {
        page.source?.let { source ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Action(stringResource(R.string.back), Icons.AutoMirrored.Rounded.ArrowBack, !screen.writing) {
                    screen.show(source.parent)
                }
                Text(source.name)
            }
        }
        val labels = when (page.tool) {
            Tool.Connections -> listOf(R.string.connection_sort_recent, R.string.connection_sort_traffic)
            Tool.History -> listOf(R.string.usage_day, R.string.usage_week, R.string.usage_month)
            Tool.Ranking -> listOf(R.string.session_usage_app, R.string.session_usage_domain, R.string.session_usage_node)
            else -> emptyList()
        }
        if (labels.isNotEmpty()) Choices(labels.map { stringResource(it) }, page.choice, enabled = !screen.writing) {
            if (page.choice != it) screen.show(page.firstPage().copy(choice = it))
        }
        if (page.tool == Tool.Logs && !screen.router) Choices(listOf(stringResource(R.string.inspect_all), "D", "I", "W", "E"),
            screen.level) { screen.level = it }
        if (page.tool !in listOf(Tool.History, Tool.Overview, Tool.Geo, Tool.Dns))
            InspectSearch(screen.search) { if (!screen.writing) screen.search = it }
    }
}

@Composable
private fun ToolPager(screen: ToolScreen, page: Browser, data: JSONObject) {
    val next = data.optInt("next")
    val total = data.optInt("total")
    val following = remember(page, data) { page.advance(data) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Action(stringResource(R.string.inspect_prev), Icons.AutoMirrored.Rounded.ArrowBack,
            !screen.writing && page.pages.size > 1) {
            if (screen.result === data && screen.browser === page)
                screen.show(page.previous(data))
        }
        Text("$next / $total", Modifier.weight(1f))
        Action(stringResource(R.string.inspect_next), Icons.AutoMirrored.Rounded.ArrowForward,
            !screen.writing && following != null) {
            if (following != null && screen.result === data && screen.browser === page) screen.show(following)
        }
    }
}

@Composable
private fun ToolHeader(screen: ToolScreen, page: Browser, data: JSONObject, rows: List<JSONObject>) {
    val enabled = !screen.busy && !screen.writing
    val gap = if (page.tool == Tool.Overview || page.tool == Tool.History) CardGap else 0.dp
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        if (page.table) {
            if (data.has("next")) SectionNote(stringResource(R.string.rt_page_only, rows.size, data.getInt("total")))
            else SectionNote("${rows.size} / ${data.getInt("total")}")
        }
        if (data.has("next")) ToolPager(screen, page, data)
        when {
            page.source != null -> {
                val count = remember(rows) { rows.mapTo(hashSetOf()) { it.getString("ref") }.size }
                TextButton(enabled = enabled && count > 0, onClick = { screen.probe(rows) }) {
                    Text("${stringResource(R.string.inspect_test_all)} ($count)")
                }
            }
            page.tool == Tool.Providers -> {
                val updatable = remember(rows) { rows.filter { it.optBoolean("update") } }
                TextButton(enabled = enabled && updatable.isNotEmpty(), onClick = {
                    screen.updateProviders(updatable)
                }) { Text("${stringResource(R.string.inspect_update_all)} (${updatable.size})") }
            }
            page.tool == Tool.Overview -> {
                if (!data.optBoolean("running")) SectionNote(stringResource(R.string.idle))
                else {
                    if (data.has("uptime")) {
                        val uptime = android.text.format.DateUtils.formatElapsedTime(data.optLong("uptime") / 1000)
                        SectionNote("${stringResource(R.string.inspect_uptime)} · $uptime")
                    }
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        for ((key, label) in listOf("up" to R.string.upload, "down" to R.string.download)) {
                            val total = if (data.has(key)) "\n" + size(data.optLong(key)) else ""
                            InspectRow(stringResource(label), speedText(data.optLong(key + "Rate")) + total,
                                Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                    if (data.has("rss")) InspectRow(stringResource(R.string.home_widget_rss), size(data.optLong("rss")))
                    for (tool in listOf(Tool.Connections, Tool.Rules, Tool.Providers)) {
                        if (!data.has(tool.key)) continue
                        if (tool !in screen.tabs) {
                            InspectRow(stringResource(tool.title), data.optInt(tool.key).toString())
                            continue
                        }
                        InspectRow(stringResource(tool.title), data.optInt(tool.key).toString(),
                            contentModifier = Modifier.roundedInput().clickable { screen.show(Browser(tool)) }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.padding(end = 10.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            page.tool == Tool.Connections -> {
                if (data.optInt("total") > ConnectionOrders.LIMIT)
                    Text(stringResource(R.string.connection_limit_hint), style = MaterialTheme.typography.bodyMedium)
                val warning = stringResource(R.string.inspect_confirm_close)
                TextButton(enabled = enabled, onClick = {
                    screen.ask(R.string.inspect_close_all, warning, "closeAll")
                }) { Text(stringResource(R.string.inspect_close_all), color = MaterialTheme.colorScheme.error) }
            }
            page.tool == Tool.Logs -> SectionNote("${rows.size} · ${stringResource(R.string.inspect_redacted)}")
            page.tool == Tool.Dns -> {
                val types = listOf("A", "AAAA", "CNAME")
                var type by screen::dnsType
                val name = remember(screen.search) { dnsToolsName(screen.search) }
                OutlinedTextField(screen.search, { screen.search = it.take(512) }, Modifier.fillMaxWidth(),
                    enabled = !screen.writing, singleLine = true, label = { Text(stringResource(R.string.dns_name)) },
                    isError = screen.search.isNotBlank() && name == null)
                Choices(types, type, enabled = enabled) { type = it }
                Button(onClick = {
                    screen.submit(listOf(Request("tools.lookup", JSONObject().put("view", data.optString("view"))
                        .put("name", name).put("type", types[type]))))
                }, enabled = enabled && name != null) { Text(stringResource(R.string.dns_query)) }
                val clear = stringResource(R.string.dns_clear_warning)
                val flush = stringResource(R.string.dns_flush_warning)
                if (data.optBoolean("cache")) TextButton(enabled = enabled, onClick = {
                    screen.ask(R.string.dns_clear, clear, "clearDns")
                }) { Text(stringResource(R.string.dns_clear)) }
                if (data.optBoolean("fakeIp")) TextButton(enabled = enabled, onClick = {
                    screen.ask(R.string.dns_flush, flush, "flushFakeIp")
                }) { Text(stringResource(R.string.dns_flush)) }
                if (data.has("rcode")) Section("${stringResource(R.string.dns_answers)} · RCODE ${data.optInt("rcode")}")
            }
            page.tool == Tool.History -> {
                val date = rows.firstOrNull()?.optInt("day") ?: 0
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Action(stringResource(R.string.usage_previous), Icons.AutoMirrored.Rounded.ArrowBack,
                        !screen.writing && page.offset < 3650) { screen.show(page.copy(pages = listOf(page.offset + 1))) }
                    Text(dayLabel(date) + if (rows.size > 1 && page.choice != 0)
                        " – " + dayLabel(rows.last().optInt("day")) else "", Modifier.weight(1f))
                    Action(stringResource(R.string.usage_next), Icons.AutoMirrored.Rounded.ArrowForward,
                        !screen.writing && page.offset > 0) { screen.show(page.copy(pages = listOf(page.offset - 1))) }
                }
                InspectRow(stringResource(R.string.usage_chart_total), amounts(data), checked = true)
                val record = data.optBoolean("recording")
                val chart = data.optBoolean("chart")
                HistorySwitch(screen, R.string.usage_record, record, "historyRecord")
                HistorySwitch(screen, R.string.usage_chart, chart, "historyChart")
                val warning = stringResource(R.string.rt_clear)
                TextButton(enabled = enabled, onClick = {
                    screen.ask(R.string.usage_clear, warning, "historyClear")
                }) { Text(stringResource(R.string.usage_clear), color = MaterialTheme.colorScheme.error) }
            }
            page.tool == Tool.Ranking -> {
                val active = data.optBoolean("enabled")
                val warning = stringResource(if (active) R.string.session_usage_confirm else R.string.session_usage_notice)
                ToolSwitch(R.string.session_usage_record, active, enabled) {
                    screen.ask(if (active) R.string.session_usage_stop else R.string.session_usage_record,
                        warning, "rankRecord", JSONObject().put("enabled", it))
                }
            }
        }
    }
}

@Composable
private fun HistorySwitch(screen: ToolScreen, label: Int, active: Boolean, op: String) {
    val change = stringResource(if (active) R.string.rt_disable else R.string.rt_enable)
    ToolSwitch(label, active, !screen.writing && !screen.busy) {
        screen.ask(label, change, op, JSONObject().put("enabled", it))
    }
}

@Composable
private fun ToolSwitch(label: Int, active: Boolean, enabled: Boolean, request: (Boolean) -> Unit) {
    InspectRow(stringResource(label), "", contentModifier = Modifier.roundedInput()
        .toggleable(active, enabled, Role.Switch, onValueChange = request)) {
        Switch(active, enabled = enabled, onCheckedChange = null)
    }
}

private fun dayLabel(day: Int) = "${day / 10000}-${(day / 100 % 100).toString().padStart(2, '0')}-" +
    (day % 100).toString().padStart(2, '0')

@Composable
private fun size(bytes: Long) = Formatter.formatShortFileSize(LocalContext.current, bytes)

@Composable
private fun amounts(row: JSONObject) = "↑ ${size(row.optLong("up"))}    ↓ ${size(row.optLong("down"))}"

private fun LazyListScope.toolRows(screen: ToolScreen, page: Browser, rows: List<JSONObject>) {
    // A poll can reorder live connections under a focused Close button. The
    // peer's reference includes the session; start distinguishes reused IDs.
    val keys = if (page.tool != Tool.Connections) null else {
        val seen = HashSet<String>()
        rows.mapIndexed { index, row ->
            val ref = row.optString("ref")
            val key = "live:$ref:${row.connectionNumber("start")}"
            if (ref.isNotBlank() && seen.add(key)) key else "unidentified:$index"
        }
    }
    itemsIndexed(rows, key = keys?.let { ids -> { i, _ -> ids[i] } }) { index, row ->
        if (index > 0 || page.tool == Tool.Ranking) PageCardGap()
        ToolRow(screen, page, row)
    }
}

@Composable
private fun ToolRow(screen: ToolScreen, page: Browser, row: JSONObject) {
    val kind = row.optString("kind")
    val name = if (page.tool == Tool.Groups && page.source == null)
        remoteGroupTitle(row.optString("name"), row.getInt("position")) else row.optString("name")
    val enabled = !screen.busy && !screen.writing
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    when {
        page.source != null -> {
            val delay = screen.delays[row.optString("ref")] ?: row.optInt("ms", -1)
            ProbeNodeRow(InspectNode(name, row.optString("type"), delay.takeIf { it >= 0 }), enabled) {
                screen.probe(listOf(row))
            }
        }
        page.tool == Tool.Groups || page.tool == Tool.Providers -> {
            val detail = if (kind == "Group") "${row.optString("type")} · ${row.optString("now")}"
            else listOf(kind, row.optString("behavior"), row.optString("vehicle"), row.optLong("count").toString())
                .filter(String::isNotEmpty).joinToString(" · ") +
                if (row.has("updated")) "\n${date.format(Date(row.optLong("updated")))}" else ""
            InspectRow(name, detail) {
                if (row.optBoolean("update")) Action(inspectAction(R.string.inspect_update, name), Icons.Rounded.Refresh, enabled) {
                    screen.ask(R.string.inspect_update, name, "update",
                        JSONObject().put("owner", row.optString("owner")).put("source", row.getInt("position")))
                }
                if (kind == "Proxy" || kind == "Group") {
                    Action(inspectAction(R.string.probe_title, name), Icons.AutoMirrored.Rounded.ArrowForward, enabled) {
                        val view = screen.result?.getString("view") ?: return@Action
                        screen.show(Browser(page.tool, source = Source(row.getInt("position"), kind,
                            row.getString("owner"), name, page, screen.search, view)))
                    }
                }
            }
        }
        page.tool == Tool.Connections -> {
            val target = row.optString("target")
            val rates = screen.rates[row.optString("id")]
            val rate = if (rates?.up != null && rates.down != null)
                "\n↑ ${speedText(rates.up)}    ↓ ${speedText(rates.down)}" else ""
            val route = listOf("network", "process", "rule", "chain").map { row.optString(it) }
                .filter(String::isNotEmpty).joinToString(" · ")
            InspectRow(target, "$route\n${amounts(row)}$rate", Modifier.roundedInput().clickable(enabled = enabled) {
                screen.detail = row
            }) {
                Action(inspectAction(R.string.inspect_close, target), Icons.Rounded.Close, enabled) {
                    screen.ask(R.string.inspect_close, "$target\n$route", "close",
                        JSONObject().put("target", row.optString("ref")).put("id", row.optString("id")))
                }
            }
        }
        page.tool == Tool.Logs -> InspectRow(row.optString("text"),
            "${date.format(Date(row.optLong("time")))} · ${row.optString("level")}")
        page.tool == Tool.Rules -> InspectRow("${row.optInt("number")} · ${row.optString("type")}",
            "${row.optString("payload")} → ${row.optString("adapter")}")
        page.tool == Tool.Dns -> InspectRow(row.optString("data"),
            "${row.optString("name")} · ${dnsRecordTypes[row.optInt("rtype")]} · TTL ${row.optLong("ttl")}")
        page.tool == Tool.History -> {
            val hour = row.optInt("hour")
            InspectRow(if (hour >= 0) hour.toString().padStart(2, '0') + ":00" else dayLabel(row.optInt("day")),
                amounts(row))
        }
        page.tool == Tool.Ranking -> {
            val label = if (name.isBlank()) stringResource(R.string.session_usage_unknown) else name
            InspectRow("${row.optInt("rank")} · $label", amounts(row)) {
                Text(NumberFormat.getPercentInstance().format(row.optDouble("share", 0.0)), Modifier.padding(8.dp))
            }
        }
        page.tool == Tool.Geo -> InspectRow(geoTitle(name), if (row.has("bytes"))
            geoSummary(row.optLong("bytes"), row.optLong("modified"), row.opt("cached") == true, row.opt("global") == true)
            else stringResource(R.string.geo_missing))
    }
}

@Composable
private fun ToolConfirmation(screen: ToolScreen, name: String) {
    screen.confirmation?.let { confirm ->
        val motion = rememberDialogMotion { screen.confirmation = null }
        KakushiAlertDialog(scrollBody = true, modifier = motion.modifier, onDismissRequest = { motion.close() },
            title = { Text(stringResource(confirm.label)) },
            text = {
                motion.BackPreview()
                Text(name + "\n\n" + confirm.detail)
            },
            confirmButton = {
                TextButton(onClick = {
                    if (!motion.closing) {
                        motion.close()
                        if (screen.confirmation === confirm) screen.submit(confirm.commands)
                    }
                }) {
                    Text(stringResource(confirm.label))
                }
            }, dismissButton = {
                TextButton(onClick = { motion.close() }) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}

@Composable
private fun BatchProgress(batch: ToolBatch) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionNote("${batch.completed} / ${batch.planned}")
        Action(stringResource(android.R.string.cancel), Icons.Rounded.Close, !batch.cancelled) { batch.cancel() }
    }
}
