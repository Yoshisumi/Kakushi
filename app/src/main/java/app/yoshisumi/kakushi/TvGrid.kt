package app.yoshisumi.kakushi

import androidx.compose.animation.core.animate
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp

// Width is the usable pane in TV dp, including the gaps between tiles.
internal fun tvGridColumns(width: Float, fontScale: Float): Int {
    val text = fontScale.coerceAtLeast(1f)
    return when {
        width >= 720f * text -> 3
        width >= 480f * text -> 2
        else -> 1
    }
}

// Stay on the same line horizontally. Only a missing column in the next
// line may change the horizontal position of a vertical move.
internal fun tvGridNext(index: Int, count: Int, columns: Int, key: Key): Int? {
    val column = index % columns
    return when (key) {
        Key.DirectionLeft -> if (column == 0) index else index - 1
        Key.DirectionRight -> if (column + 1 == columns || index == count - 1) index else index + 1
        Key.DirectionUp -> if (index < columns) index else index - columns
        Key.DirectionDown -> if (index - column + columns >= count) index else minOf(index + columns, count - 1)
        else -> null
    }
}

internal fun TvNavigation.tvGridStart(
    ids: List<String>, rows: List<TvItem>, preferSelection: Boolean, inside: Boolean?, requested: String? = null,
): Int {
    if (inside == false || inRail) return -1
    if (requested != null) ids.indexOf(requested).takeIf { it >= 0 }?.let { return it }
    return target(ids, if (preferSelection) rows.indexOfFirst { it.selected } else 0)
}

// Compose near a distant bookmark from the very first measure. Leave one
// preceding row for context; reveal() handles the actual measured heights.
internal fun tvInitialRow(target: Int, columns: Int) = (target / columns - 1).coerceAtLeast(0) * columns

private val LazyGridLayoutInfo.safeHeight get() = viewportSize.height - afterContentPadding

private fun LazyGridLayoutInfo.cell(index: Int, id: String) =
    visibleItemsInfo.firstOrNull { it.index == index && it.key == id }

// Each press has its own identity, including two requests for the same cell
// in one frame. A cancelled scroll must not erase a more recent destination.
private class TvGridTarget(val index: Int, val restore: Boolean = false)

private class TvGridTile {
    val requester = FocusRequester()
    var contentHeight by mutableIntStateOf(0)
}

// Include the last partial line, but not a focused title being read in
// several steps. Its neighbours should remain compact and easy to reach.
internal inline fun tvGridLineHeight(
    first: Int, columns: Int, count: Int, viewport: Int, height: (Int) -> Int,
): Int = (first until minOf(first + columns, count)).maxOfOrNull { index ->
    height(index).takeIf { it <= viewport } ?: 0
} ?: 0

// The next line might not be composed yet. Estimate only until the first
// pixels appear, then use its actual height, including on a ragged last row.
private fun LazyGridLayoutInfo.remaining(index: Int, id: String, anchor: Boolean): Float {
    val cell = cell(index, id)
    if (cell != null) {
        val y = (cell.offset.y - viewportStartOffset).toFloat()
        return if (anchor) y else TvFocusBounds(afterContentPadding.toFloat()).calculateScrollDistance(
            y, cell.size.height.toFloat(), viewportSize.height.toFloat())
    }
    val first = visibleItemsInfo.firstOrNull() ?: return 0f
    val down = index > first.index
    val edge = if (down) visibleItemsInfo.last() else first
    val line = edge.index / maxSpan
    val height = visibleItemsInfo.maxOf { if (it.index / maxSpan == line) it.size.height else 0 }
    return tvUnmeasuredDistance(edge.offset.y - viewportStartOffset, height, mainAxisItemSpacing,
        safeHeight, index / maxSpan - line, anchor)
}

internal fun tvUnmeasuredDistance(
    edgeTop: Int, height: Int, gap: Int, safeHeight: Int, lines: Int, anchor: Boolean,
): Float {
    val estimate = height.coerceIn(1, safeHeight.coerceAtLeast(1))
    val step = (estimate + gap).toFloat()
    if (lines <= 0) return minOf(-1f, edgeTop + lines * step)
    val top = edgeTop + height + gap + (lines - 1) * step
    return if (anchor) top else maxOf(1f, top + estimate - safeHeight)
}

// Re-read the remaining distance after each measure, without starting a
// second animation at the viewport edge. scroll{} keeps cancellation and
// user-drag priorities with Compose. A replacement key starts from this frame.
internal suspend fun ScrollableState.animateTvReveal(remaining: () -> Float) {
    if (remaining() == 0f) return
    scroll {
        var previous = 0f
        animate(0f, 1f, animationSpec = tvScrollSpec) { progress, _ ->
            if (progress > previous) {
                scrollBy(remaining() * ((progress - previous) / (1f - previous)))
                previous = progress
            }
        }
    }
}

private suspend fun LazyGridState.reveal(index: Int, id: String, initial: Boolean) {
    val before = layoutInfo
    // Leaving a very tall focused title collapses the previous line. Anchor
    // the new line directly so the old line's scroll offset cannot hide it.
    val collapse = before.visibleItemsInfo.any {
        it.size.height > before.safeHeight && it.offset.y < before.viewportStartOffset &&
            it.index / before.maxSpan < index / before.maxSpan
    }
    // Only the initial bookmark may jump, under the entry fade. A live
    // direction key must never use scrollToItem, even one row past the edge.
    if (initial) {
        if (before.cell(index, id) == null || before.remaining(index, id, collapse) != 0f) scrollToItem(index)
        return
    }
    animateTvReveal { layoutInfo.remaining(index, id, collapse) }
    // A distant pinned target or a large change of line height may still
    // require seeking beyond the estimated range.
    if (layoutInfo.cell(index, id) == null) animateScrollToItem(index)
}

@Composable
internal fun TvGrid(
    nav: TvNavigation, rows: List<TvItem>, columns: Int, preferSelection: Boolean, rememberPosition: Boolean,
) {
    val scope = rememberCoroutineScope()
    val ids = remember(rows) { rows.map { it.id } }
    val first = remember { tvInitialRow(nav.tvGridStart(ids, rows, preferSelection, null), columns) }
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = first)
    val viewport = remember(grid) { derivedStateOf { grid.layoutInfo.safeHeight } }
    val request = nav.request
    val tail = LocalTvEnd.current
    val restart = LocalTvRestart.current
    val window = LocalWindowInfo.current
    val attached = remember { mutableStateMapOf<String, TvGridTile>() }
    fun active() = request == nav.request && !nav.inRail && window.isWindowFocused

    // null means a fresh navigation request. Capture ownership before the
    // lazy layout detaches a removed row; never pull focus back from Restart
    // on a background refresh. A data/column change resolves the ID again.
    var inside by remember(nav, request) { mutableStateOf<Boolean?>(null) }
    var placed by remember { mutableStateOf(false) }
    var requested by remember(nav, request) { mutableStateOf<String?>(null) }
    var pending by remember(nav, request, ids, columns, tail) {
        val initial = nav.tvGridStart(ids, rows, preferSelection, inside, requested)
        mutableStateOf(if (initial >= 0) TvGridTarget(initial, restore = ids[initial] != requested) else null)
    }
    val target = pending
    if (target == null) SideEffect { requested = null }
    fun move(index: Int) {
        requested = ids[index]
        pending = TvGridTarget(index)
    }
    LaunchedEffect(target, window.isWindowFocused) {
        if (target == null || pending !== target) return@LaunchedEffect
        if (!active()) {
            if (!target.restore) pending = null
            return@LaunchedEffect
        }
        val index = target.index
        val id = ids[index]
        try {
            grid.reveal(index, id, initial = target.restore && !placed)
            if (pending !== target || !active() || grid.layoutInfo.cell(index, id) == null) return@LaunchedEffect
            if (attached[id]?.requester?.requestFocus() == true) {
                placed = true
                if (rememberPosition) nav.rememberRow(id, index)
            }
        } finally {
            if (pending === target) pending = null
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns), state = grid,
        modifier = Modifier.fillMaxSize().onFocusChanged {
            if (it.hasFocus || inside == true) inside = it.hasFocus
            if (inside == false) pending = null
        }.focusGroup(),
        contentPadding = PaddingValues(bottom = tail),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
            val tile = remember(row.id) { TvGridTile() }
            val reader = remember(row.id, request) { TvReader() }
            DisposableEffect(reader) { onDispose { reader.cancel() } }
            DisposableEffect(row.id, tile) {
                attached[row.id] = tile
                onDispose { attached.remove(row.id, tile) }
            }
            // Only the padded content shrinks when an expanded title loses
            // focus. Measuring the stretched surface would lock in its height.
            val firstInLine = index - index % columns
            val lineHeight by remember(ids, columns, firstInLine) {
                derivedStateOf {
                    tvGridLineHeight(firstInLine, columns, ids.size, viewport.value) {
                        attached[ids[it]]?.contentHeight ?: 0
                    }
                }
            }
            val minimum = with(LocalDensity.current) { lineHeight.toDp() }
            val modifier = Modifier.heightIn(min = minimum).focusRequester(tile.requester).onFocusChanged {
                if (!it.isFocused) reader.cancel()
                if (it.isFocused && active() && rememberPosition && pending == null)
                    nav.rememberRow(row.id, index)
            }.onPreviewKeyEvent {
                val key = it.key
                // A pinned focus target many screens away can sit just outside
                // the measured lines. Reveal by ID before accepting another OK.
                if (key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter) {
                    // Let an old UP reach TvPress so it can cancel its timer.
                    if (pending != null || reader.moving || grid.isScrollInProgress)
                        return@onPreviewKeyEvent it.type == KeyEventType.KeyDown
                    if (it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount == 0 &&
                        active() && grid.layoutInfo.cell(index, row.id) == null) {
                        move(index)
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                // A second key can arrive before the first destination is
                // composed. Advance from the requested cell in that case.
                val from = pending?.index ?: index
                val next = tvGridNext(from, rows.size, columns, key) ?: return@onPreviewKeyEvent false
                if (it.type != KeyEventType.KeyDown || !active()) return@onPreviewKeyEvent true
                if (pending == null && (key == Key.DirectionDown || key == Key.DirectionUp)) {
                    val info = grid.layoutInfo
                    val cell = info.cell(index, row.id)
                    if (cell != null) {
                        val reading = reader.move(scope, grid, info.viewportStartOffset - cell.offset.y) { position ->
                            tvReadingStep(-position, cell.size.height, info.safeHeight, key == Key.DirectionDown)
                        }
                        if (reading) return@onPreviewKeyEvent true
                    }
                }
                when {
                    next != from -> {
                        // Scrolling to an offscreen cell suspends. Cancel the
                        // old OK now, before its response can steal focus.
                        nav.cancelOpening()
                        reader.cancel()
                        move(next)
                    }
                    key == Key.DirectionLeft -> nav.leftEdge(it.nativeKeyEvent.repeatCount)
                    key == Key.DirectionDown && pending == null && restart != null -> restart.requestFocus()
                    pending == null && grid.layoutInfo.cell(index, row.id) == null -> move(index)
                }
                true
            }
            TvButton(row, modifier, movingFocus = pending?.let { it.index == index },
                measureContent = { tile.contentHeight = it },
                inView = { height ->
                    val info = grid.layoutInfo
                    val cell = info.cell(index, row.id)
                    pending == null && !reader.moving && !grid.isScrollInProgress && active() && cell != null &&
                        tvActionInView(cell.offset.y - info.viewportStartOffset + cell.size.height, height, info.safeHeight)
                })
        }
    }
}
