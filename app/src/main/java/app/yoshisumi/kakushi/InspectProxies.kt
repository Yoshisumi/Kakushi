package app.yoshisumi.kakushi

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private class NodeResult(val filter: NodeFilter, val rows: NodeRows)

@Composable
internal fun InspectNodes(
    proxy: ProxyClient, title: String, group: Group?, back: () -> Unit,
    visits: GroupVisits, select: (String) -> Unit,
) {
    val kind = if (group == null) "Proxy" else "Group"
    val context = LocalContext.current.applicationContext
    val probeEditor = rememberProbeEditor()
    var probeError by remember { mutableStateOf(false) }
    if (probeEditor.open) ProbeSettingsDialog(probeEditor) { probeError = false }
    fun args() = JSONObject().put("kind", kind).put("name", title)
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val groups = if (group != null) proxy.state.groups else emptyList()
    val routes = remember(groups) { GroupRoutes(groups) }
    val haptics = LocalHapticFeedback.current
    val visit = remember(visits, title) { visits[title] }
    var search by remember(visits, title) { mutableStateOf(NodeSearch(visit?.query.orEmpty(), initial = true)) }
    val prefs = rememberNodePreferences()
    val columns = prefs.columns
    val order = prefs.order
    val hideFailed = prefs.hideFailed
    val input = search
    var settled by remember(input) { mutableStateOf(input.debounceMillis == 0L) }
    // Delay patches replace the filter but never restart the typing timer.
    LaunchedEffect(input) {
        if (!settled) {
            delay(input.debounceMillis)
            settled = true
        }
    }
    var refresh by remember { mutableIntStateOf(0) }
    val placeholder = remember { InspectSnapshot(emptyList()) }
    var snapshot by remember { mutableStateOf(placeholder) }
    val filter = remember(snapshot, input, order, hideFailed) {
        NodeFilter(snapshot, input, order, hideFailed)
    }
    var displayed by remember { mutableStateOf<NodeResult?>(null) }
    LaunchedEffect(filter, settled) {
        if (!settled) return@LaunchedEffect
        displayed = withContext(Dispatchers.Default) {
            NodeResult(filter, NodeRows(filter.source.nodes, input.terms, order, hideFailed) { ensureActive() })
        }
    }
    val rendered = displayed
    val rows = rendered?.rows
    val selectedMember = group?.selectedMember
    val selection = remember(rows, selectedMember) { rows?.selection(selectedMember) }
    val visible = selection?.visible.orEmpty()
    val matched = rows?.targets.orEmpty()
    var membersValid by remember { mutableStateOf(false) }
    val ready = membersValid && rendered?.filter === filter
    // A delay patch may reorder or hide a row. Until its replacement is displayed,
    // the visible cell still identifies the same member by name.
    fun canSelect() = membersValid && rendered != null && displayed === rendered &&
        rendered.filter.canSelect(snapshot, search, prefs.order, prefs.hideFailed)
    val selectionEnabled = group?.selectable == true && canSelect()
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var testing by remember { mutableStateOf<Job?>(null) }
    var probeId by remember { mutableLongStateOf(0L) }
    var batch by remember { mutableStateOf(emptySet<String>()) }
    var progress by remember { mutableStateOf("") }
    fun clearProbe() {
        testing = null
        batch = emptySet()
        progress = ""
    }
    LifecycleResumeEffect(title, kind, proxy.state.running) {
        onPauseOrDispose {
            membersValid = false
            probeId++
            testing?.cancel()
            clearProbe()
        }
    }
    InspectWhileVisible(title, refresh, proxy.state.running) {
        if (testing != null) return@InspectWhileVisible
        membersValid = false
        loading = true
        val loaded = withContext(Dispatchers.Default) {
            val rows = proxy.inspectAll("inspectNodes", args()) ?: return@withContext null
            InspectSnapshot(rows.map { row ->
                InspectNode(row.getString("name"), row.optString("type"), if (row.has("ms")) row.optInt("ms") else null)
            }.distinctBy { it.name })
        }
        failed = loaded == null
        if (loaded != null) {
            snapshot = loaded
            membersValid = true
        }
        loading = false
    }
    fun current() = scope.isActive && proxy.state.running && lifecycle.currentState == Lifecycle.State.RESUMED &&
        testing == null && !loading && membersValid && displayed?.filter === filter && snapshot === filter.source &&
        search === filter.search && prefs.order == filter.order && prefs.hideFailed == filter.hideFailed
    fun probe(targets: List<InspectNode>) {
        if (!current() || targets.isEmpty()) return
        val id = ++probeId
        val session = proxy.state.overviewCache
        fun sameProbe() = id == probeId && session === proxy.state.overviewCache && scope.isActive
        val pending = mutableMapOf<String, Int>()
        suspend fun publish() {
            if (pending.isEmpty() || !sameProbe()) return
            val source = snapshot
            val updated = withContext(Dispatchers.Default) { source.updated(pending) }
            if (sameProbe() && snapshot === source) snapshot = updated
            pending.clear()
        }
        val job = scope.nodeProbeJob(::sameProbe, ::publish, ::clearProbe) {
            failed = false
            val settings = context.readProbeSettings()
            ensureActive()
            probeError = settings == null
            if (settings == null) return@nodeProbeJob
            var done = 0
            var lastUpdate = System.nanoTime()
            for (part in targets.asSequence().chunked(8)) {
                ensureActive()
                val names = part.map { it.name }
                batch = names.toSet()
                progress = "$done / ${targets.size}"
                val reply = proxy.inspect("inspectDelay", settings.applyTo(args()).put("nodes", JSONArray(names)))
                ensureActive()
                val result = reply.optJSONArray("delays")
                if (result == null || result.length() != names.size) {
                    failed = true
                    break
                }
                names.forEachIndexed { i, name -> pending[name] = result.getInt(i) }
                done += names.size
                if (System.nanoTime() - lastUpdate >= 250_000_000L) {
                    publish()
                    lastUpdate = System.nanoTime()
                }
            }
            publish()
            ensureActive()
            if (group != null && sameProbe()) proxy.reloadGroups()
        }
        testing = job
        job.start()
    }
    val showingProgress = loading || rendered?.filter !== filter && visible.isEmpty()
    val showingError = failed
    val status = showingProgress || showingError || visible.isEmpty()
    val largeTitle = group == null && LocalNothing.current
    // Never measure the restored list against a loading/error-only layout.
    val hasResult = rendered?.filter?.source?.let { it !== placeholder } == true
    val focus = LocalFocusManager.current
    var locating by remember { mutableStateOf<Job?>(null) }
    NodePage(title, back, columns, group != null, listState = {
        val grid = NodeGrid(columns, largeTitle, status)
        val viewport = remember(visits, title, hasResult) { NodeViewport() }
        val list = remember(viewport) {
            val saved = viewport.bookmark() ?: visit?.takeIf {
                hasResult && it.query == input.query && input === rendered.filter.search
            }?.bookmark
            if (saved == null || visible.isEmpty()) LazyGridState()
            else LazyGridState(grid.restoreItem(saved, visible.size), saved.offset)
        }
        DisposableEffect(list, filter, selectedMember, status, ready, columns) {
            onDispose { locating?.cancel() }
        }
        SideEffect {
            viewport.commit(rendered?.filter?.search?.query) {
                grid.itemBookmark(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
            }
        }
        DisposableEffect(viewport) {
            onDispose {
                visits.save(title, search.query, hasResult && viewport.renderedQuery == search.query,
                    viewport.bookmark() ?: NodeBookmark())
            }
        }
        list
    }) { list, resize, cellContent ->
        nodeHeader {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    InspectSearch(search.query) { if (it != search.query) search = NodeSearch(it) }
                }
                Action(stringResource(nodeColumnsLabel(columns)), ImageVector.vectorResource(nodeColumnsIcon(columns))) {
                    haptics.step()
                    prefs.cycleColumns()
                }
            }
            Choices(listOf(stringResource(R.string.inspect_original), stringResource(R.string.inspect_name),
                stringResource(R.string.inspect_delay)), order.ordinal) { prefs.sortBy(NodeOrder.entries[it]) }
            val count = if (visible.size == matched.size) visible.size.toString() else "${visible.size}/${matched.size}"
            val subtitle = listOfNotNull(group?.type, count,
                if (group?.selectable == false) stringResource(R.string.inspect_readonly) else null)
            NodeToolbar(subtitle.joinToString(" · "), testing != null) {
                if (group != null) {
                    val index = nodeListIndex(selection?.selectedIndex ?: -1, columns, largeTitle, status)
                    val enabled = ready && !loading && testing == null && index != null
                    NodeAction(stringResource(R.string.node_locate), R.drawable.node_locate, enabled) {
                        if (index != null && current() && prefs.columns == columns && failed == showingError) {
                            haptics.step()
                            focus.clearFocus()
                            locating?.cancel()
                            locating = scope.launch {
                                if (current() && prefs.columns == columns && failed == showingError)
                                    list.animateScrollToItem(index)
                            }
                        }
                    }
                }
                Action(stringResource(if (hideFailed) R.string.node_show_failed else R.string.node_hide_failed),
                    ImageVector.vectorResource(if (hideFailed) R.drawable.node_show else R.drawable.node_hide)) {
                    haptics.step()
                    prefs.toggleFailed()
                }
                val runningProbe = testing
                if (runningProbe != null) {
                    Text(progress, Modifier.weight(1f, fill = false))
                    Action(stringResource(android.R.string.cancel), Icons.Rounded.Close) { runningProbe.cancel() }
                } else {
                    Action(stringResource(R.string.probe_title), Icons.Rounded.Settings) {
                        haptics.step()
                        probeEditor.show()
                    }
                    NodeAction(stringResource(R.string.inspect_test_all), R.drawable.node_test_all,
                        !loading && ready && matched.isNotEmpty()) {
                        haptics.step()
                        probe(matched)
                    }
                }
            }
            if (group?.selectionMissing == true) {
                Text(stringResource(R.string.group_selection_missing), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            if (probeError) Text(stringResource(R.string.probe_error), color = MaterialTheme.colorScheme.error)
        }
        if (status) item(span = { GridItemSpan(maxLineSpan) }, contentType = "status") {
            InspectStatus(showingProgress, showingError, snapshot.nodes.isEmpty()) { refresh++ }
        }
        // The grid, headers and search field survive a column change. Each node
        // owns its position across rows; neither outgoing nor incoming fades.
        items(visible, key = { it.name }, contentType = { "node" }) { node ->
            val checked = selectedMember == node.name
            val cell = Modifier.animateItem(fadeInSpec = null, placementSpec = tween(NODE_REFLOW_MS),
                fadeOutSpec = null).then(resize)
            val cellInput = if (group?.selectable == true) {
                cell.roundedInput(16.dp).selectable(checked, enabled = selectionEnabled, role = Role.RadioButton) {
                    if (!scope.isActive || lifecycle.currentState != Lifecycle.State.RESUMED ||
                        !canSelect()) return@selectable
                    if (!checked) haptics.step()
                    select(node.name)
                }
            } else if (checked) cell.semantics { selected = true } else cell
            NodeCell(node, routes.selection(node.name, node.type), cellInput, cellContent, columns, checked, node.name in batch,
                testing == null && !loading && ready) {
                haptics.step()
                probe(listOf(node))
            }
        }
    }
}

private fun LazyGridScope.nodeHeader(content: @Composable ColumnScope.() -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }, contentType = "toolbar") {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun NodeToolbar(subtitle: String, testing: Boolean, actions: @Composable RowScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = testing || maxWidth < 192.dp + 140.dp * LocalDensity.current.fontScale
        Column {
            if (stacked) Text(subtitle, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                if (!stacked) Text(subtitle, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                actions()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NodeAction(label: String, drawable: Int, enabled: Boolean, click: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconButton(onClick = click, enabled = enabled) { Icon(ImageVector.vectorResource(drawable), label) }
    }
}

@Composable
private fun NodePage(
    title: String, back: () -> Unit, columns: Int, embedded: Boolean,
    listState: @Composable () -> LazyGridState,
    content: LazyGridScope.(LazyGridState, Modifier, Modifier) -> Unit,
) {
    val list = listState()
    val scroll = remember(list) {
        { if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE else list.firstVisibleItemScrollOffset }
    }
    val body: @Composable (Boolean, Float) -> Unit = { large, handoff ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val target = nodeCellWidth(maxWidth.value, columns).dp
            val width = animateDpAsState(target, tween(NODE_REFLOW_MS), label = "Node width")
            // Measure text at its destination width once. Rewrapping it at
            // every intermediate pixel would repeatedly move all later rows.
            val cellContent = Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(target)
            // Animate the card's width alongside its keyed placement. Report
            // the final lane width to the grid, including pixel remainders.
            val resize = Modifier.layout { measurable, constraints ->
                val px = if (width.value == target) constraints.maxWidth else width.value.roundToPx().coerceAtLeast(1)
                val card = measurable.measure(constraints.copy(minWidth = px, maxWidth = px))
                layout(constraints.maxWidth, card.height) { card.placeRelative(0, 0) }
            }
            LazyVerticalGrid(GridCells.Fixed(columns), Modifier.fillMaxSize(), state = list,
                contentPadding = pageContentPadding(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(if (LocalNothing.current) 1.dp else 2.dp),
            ) {
                if (large) item(span = { GridItemSpan(maxLineSpan) }, contentType = "largeTitle") {
                    LargeTitle(title, handoff, scroll)
                }
                content(list, resize, cellContent)
            }
        }
    }
    if (embedded) body(false, 0f)
    else PageFrame(title, back, null, scroll, expanded = true) { large, handoff -> body(large, handoff) }
}

@Composable
private fun NodeCell(
    node: InspectNode, choice: String?, modifier: Modifier, content: Modifier, columns: Int, checked: Boolean,
    probing: Boolean, canProbe: Boolean, probe: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val latency: @Composable () -> Unit = {
        if (!probing) node.ms?.let { ms ->
            if (ms == 0) Text(stringResource(R.string.inspect_unreachable),
                color = if (checked) LocalContentColor.current else colors.error,
                style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            else Text("$ms ms", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val action: @Composable () -> Unit = {
        if (probing) CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
        else if (canProbe) Action(stringResource(R.string.inspect_test, node.name), Icons.Rounded.Refresh, probe)
    }
    if (columns == 1) {
        InspectRow(if (choice == null) node.name else "${node.name} → $choice", node.type, modifier, checked, content) {
            if (checked) Icon(Icons.Rounded.Check, null, Modifier.padding(end = 6.dp))
            latency()
            action()
        }
        return
    }
    val background = inspectRowColor(checked)
    val ink = readableForeground(background, if (checked) colors.onPrimaryContainer else colors.onSurface)
    val detail = if (checked) ink else readableForeground(background, colors.onSurfaceVariant)
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = background, contentColor = ink) {
        Column(content.padding(start = if (columns == 3) 8.dp else 12.dp, top = 10.dp, end = 4.dp)) {
            Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (choice == null) node.name else "${node.name} → $choice",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (checked) Icon(Icons.Rounded.Check, null, Modifier.size(16.dp))
            }
            Text(node.type, style = MaterialTheme.typography.labelMedium, color = detail,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlowRow(Modifier.fillMaxWidth().heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                latency()
                action()
            }
        }
    }
}

@Composable
internal fun InspectProviders(proxy: ProxyClient, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val time = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var kind by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var sources by remember { mutableStateOf(emptyList<JSONObject>()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf<JSONObject?>(null) }
    var errors by remember { mutableStateOf(emptySet<Pair<String, String>>()) }
    fun id(row: JSONObject) = row.getString("kind") to row.getString("name")
    InspectWhileVisible(refresh) {
        loading = true
        val rows = proxy.inspectAll("inspectProviders")
        failed = rows == null
        if (rows != null) sources = rows
        loading = false
    }
    fun update(rows: List<JSONObject>) {
        if (updating != null) return
        scope.launch {
            try {
                for (row in rows) {
                    updating = row
                    val key = id(row)
                    val args = JSONObject().put("kind", key.first).put("name", key.second)
                    val result = proxy.inspect("inspectUpdate", args)
                    errors = if (result.has("error")) errors + key else errors - key
                    if (result.optString("error") == "offline") break
                }
            } finally {
                updating = null
                refresh++
                proxy.reloadGroups()
            }
        }
    }
    val terms = remember(query) { SearchTerms(query) }
    val visible = remember(kind, sources, terms) {
        val category = if (kind == 0) "Proxy" else "Rule"
        sources.filter { it.getString("kind") == category &&
            (terms.isEmpty || terms.matches(it.getString("name"), it.optString("vehicle"), it.optString("behavior"))) }
    }
    val updatable = remember(visible) { visible.filter { it.optBoolean("update") } }
    Page(stringResource(R.string.inspect_providers), Modifier.contentEntrance(kind), back = back) {
        item {
            Choices(listOf(stringResource(R.string.inspect_proxies), stringResource(R.string.inspect_rules)), kind) { kind = it }
            InspectSearch(query) { query = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(visible.size.toString(), Modifier.weight(1f))
                TextButton(enabled = !loading && updating == null && updatable.isNotEmpty(),
                    onClick = { update(updatable) }) { Text(stringResource(R.string.inspect_update_all)) }
            }
        }
        inspectStatus(loading, failed, visible.isEmpty(), terms.isEmpty && updating == null) { refresh++ }
        items(visible, key = { "${it.getString("kind")}:${it.getString("name")}" }) { row ->
            val name = row.getString("name")
            val input = if (kind == 0) Modifier.roundedInput(16.dp).clickable {
                context.openInspection("nodes", name)
            } else Modifier
            val detail = listOf(row.optString("vehicle"), row.optString("behavior"), row.optString("count"))
                .filter(String::isNotBlank).joinToString(" · ") +
                if (row.has("updated")) "\n${time.format(Date(row.getLong("updated")))}" else ""
            InspectRow(name, detail, input) {
                if (id(row) in errors) Icon(Icons.Rounded.Warning, stringResource(R.string.inspect_failed),
                    tint = MaterialTheme.colorScheme.error)
                if (updating?.let { id(it) } == id(row)) {
                    CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
                } else if (updating == null && row.optBoolean("update")) {
                    Action(stringResource(R.string.inspect_update), Icons.Rounded.Refresh) { update(listOf(row)) }
                }
            }
        }
    }
}
