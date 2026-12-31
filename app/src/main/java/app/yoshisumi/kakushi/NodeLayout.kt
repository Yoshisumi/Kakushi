package app.yoshisumi.kakushi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// The user's column count is explicit. On narrow cells move actions below the
// label instead of silently changing the number of nodes per row.
internal fun nodeCellWidth(widthDp: Float, columns: Int, gapDp: Float = 6f): Float =
    ((widthDp - gapDp * (columns - 1)) / columns).coerceAtLeast(0f)

internal fun stackNodeActions(widthDp: Float, columns: Int, fontScale: Float) =
    columns > 1 || widthDp < 112f + 208f * fontScale

internal const val NODE_REFLOW_MS = 280

internal fun nodeRowCount(count: Int, columns: Int): Int =
    count / columns + if (count % columns == 0) 0 else 1

internal fun nodeListIndex(selectedIndex: Int, columns: Int, largeTitle: Boolean, status: Boolean): Int? {
    if (selectedIndex < 0) return null
    return NodeGrid(columns, largeTitle, status).firstRow + selectedIndex / columns * columns
}

internal enum class NodeHeader { Top, Toolbar, Status }

internal data class NodeBookmark(
    val nodeIndex: Int? = null, val offset: Int = 0, val header: NodeHeader = NodeHeader.Top,
)

// Keep a reader, not a sampled scroll position: scrolling need not recompose the page.
internal class NodeViewport {
    var renderedQuery: String? = null
        private set
    private var read: (() -> NodeBookmark)? = null

    fun commit(query: String?, bookmark: () -> NodeBookmark) {
        renderedQuery = query
        read = bookmark
    }

    fun bookmark() = read?.invoke()
}

internal data class NodeGrid(val columns: Int, val largeTitle: Boolean, val status: Boolean) {
    private val toolbar = if (largeTitle) 1 else 0
    val firstRow = toolbar + 1 + if (status) 1 else 0

    // Full-span headings each occupy one item. Every node has its own item
    // so it keeps its key even when it moves to a different row or column.
    fun itemBookmark(index: Int, offset: Int) = if (index < firstRow) bookmark(index, offset)
        else NodeBookmark(index - firstRow, offset)

    fun restoreItem(saved: NodeBookmark, count: Int): Int {
        val index = restoreIndex(saved, count)
        return if (index < firstRow) index else firstRow + (index - firstRow) * columns
    }

    fun bookmark(index: Int, offset: Int) = when {
        index >= firstRow -> NodeBookmark((index - firstRow) * columns, offset)
        index == 0 -> NodeBookmark(offset = offset)
        index == toolbar -> NodeBookmark(offset = offset, header = NodeHeader.Toolbar)
        else -> NodeBookmark(offset = offset, header = NodeHeader.Status)
    }

    fun restoreIndex(saved: NodeBookmark, count: Int): Int = when {
        saved.nodeIndex != null -> if (count == 0) 0 else firstRow + saved.nodeIndex.coerceAtMost(count - 1) / columns
        saved.header == NodeHeader.Top -> 0
        saved.header == NodeHeader.Status && status -> toolbar + 1
        else -> toolbar
    }
}

internal enum class NodeOrder(val value: String) {
    Original("original"), Name("name"), Delay("delay");

    companion object {
        fun from(value: String?) = entries.firstOrNull { it.value == value } ?: Original
    }
}

internal data class InspectNode(val name: String, val type: String = "", val ms: Int? = null)

// Only a delay patch preserves membership. A fresh inspection always invalidates
// the previous rows, even when it happens to return the same names.
internal class InspectSnapshot private constructor(val nodes: List<InspectNode>, private val membership: Any) {
    constructor(nodes: List<InspectNode>) : this(nodes, Any())

    fun sameMembers(other: InspectSnapshot) = membership === other.membership

    fun updated(delays: Map<String, Int>) = InspectSnapshot(nodes.map { node ->
        delays[node.name]?.let { node.copy(ms = it) } ?: node
    }, membership)
}

// One identity per edit, including A -> B -> A. Probe updates reuse the same search.
internal class NodeSearch(val query: String, initial: Boolean = false) {
    val terms = SearchTerms(query)
    val debounceMillis = if (initial || terms.isEmpty) 0L else 135L
}

internal class NodeFilter(
    val source: InspectSnapshot, val search: NodeSearch, val order: NodeOrder, val hideFailed: Boolean,
) {
    fun canSelect(current: InspectSnapshot, search: NodeSearch, order: NodeOrder, hideFailed: Boolean) =
        source.sameMembers(current) && this.search === search && this.order == order && this.hideFailed == hideFailed
}

// Completion also runs if a lazy job is cancelled before its body starts.
// Flush in the page scope, keeping the slot occupied until publication finishes.
internal fun CoroutineScope.nodeProbeJob(
    current: () -> Boolean, publish: suspend () -> Unit, clear: () -> Unit,
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val job = launch(start = CoroutineStart.LAZY, block = block)
    job.invokeOnCompletion {
        launch {
            if (!current()) return@launch
            try {
                publish()
            } finally {
                if (current()) clear()
            }
        }
    }
    return job
}

internal fun inspectSorted(nodes: List<InspectNode>, query: String, order: Int): List<InspectNode> =
    inspectSorted(nodes, SearchTerms(query), NodeOrder.entries.getOrNull(order) ?: NodeOrder.Original)

private fun inspectSorted(
    nodes: List<InspectNode>, terms: SearchTerms, order: NodeOrder, checkActive: () -> Unit = {},
): List<InspectNode> {
    val filtered = if (terms.isEmpty) nodes else nodes.filterIndexed { index, node ->
        if (index % 128 == 0) checkActive()
        terms.matches(node.name, node.type)
    }
    checkActive()
    val sorted = when (order) {
        NodeOrder.Name -> filtered.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        NodeOrder.Delay -> filtered.sortedBy { node -> node.ms?.takeIf { it > 0 } ?: Int.MAX_VALUE }
        NodeOrder.Original -> filtered
    }
    checkActive()
    return sorted
}

private val protectedTypes = setOf(
    "Selector", "URLTest", "Fallback", "LoadBalance", "Relay", "Smart",
    "Reject", "RejectDrop", "Pass", "PassRule", "Rematch", "Compatible", "Dns",
)

internal class NodeRows(
    nodes: List<InspectNode>, terms: SearchTerms, order: NodeOrder, hideFailed: Boolean,
    checkActive: () -> Unit = {},
) {
    val targets = inspectSorted(nodes, terms, order, checkActive)
    private class Position(val index: Int, val hidden: InspectNode?)
    private val positions = HashMap<String, Position>(targets.size)
    private val kept: List<InspectNode>

    init {
        // InspectNodes deduplicates names before filtering. Record where a hidden
        // failure would reappear if it becomes the current selection.
        val shown = if (hideFailed) ArrayList<InspectNode>() else null
        targets.forEachIndexed { index, node ->
            if (index % 128 == 0) checkActive()
            val hide = hideFailed && node.ms == 0 && node.type !in protectedTypes
            positions[node.name] = Position(shown?.size ?: index, if (hide) node else null)
            if (!hide) shown?.add(node)
        }
        kept = shown ?: targets
    }

    class Selection(val visible: List<InspectNode>, val selectedIndex: Int)

    fun selection(selected: String?): Selection {
        val position = selected?.let { positions[it] }
        val index = if (selected.isNullOrEmpty()) -1 else position?.index ?: -1
        val failed = position?.hidden ?: return Selection(kept.ifEmpty { targets }, index)
        val insertion = position.index
        return Selection(object : AbstractList<InspectNode>() {
            override val size = kept.size + 1
            override fun get(index: Int) = when {
                index < insertion -> kept[index]
                index == insertion -> failed
                else -> kept[index - 1]
            }
        }, index)
    }
}
