package app.yoshisumi.kakushi

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// The list can draw under transparent or translucent system navigation. The
// IME, cutouts and freeform caption really do take space away from the window.
// Keep the full navigation/tappable area clear of the last row and controls.
internal class PageEdges(safe: WindowInsets, blocking: WindowInsets) {
    val viewport = safe.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
        .union(blocking.only(WindowInsetsSides.Bottom))
    val end = safe.exclude(viewport).only(WindowInsetsSides.Bottom)
}

@Composable
internal fun pageEdges(fixedBottom: Boolean = false): PageEdges {
    val safe = pageInsets()
    val blocking = if (fixedBottom) safe else WindowInsets.ime
        .union(WindowInsets.displayCutout).union(WindowInsets.waterfall).union(WindowInsets.captionBar)
    return remember(safe, blocking) { PageEdges(safe, blocking) }
}

// Bottom overlays never participate in list indexing. Read their measured
// heights in the padding pass so animation doesn't recompose the entire list.
internal class PagePadding(
    private val density: Density, private val end: Dp, private val overlay: RestartOverlay?,
) : PaddingValues by PaddingValues(top = 6.dp) {
    var footerPx by mutableIntStateOf(0)
    val reservedPx get() = with(density) { end.roundToPx() } + (overlay?.heightPx ?: 0)
    override fun calculateBottomPadding() = with(density) {
        // Round the dp gap before adding pixel measurements. At 420 dpi
        // 36 dp is 94.5 px; converting the footer to dp first can lose 1 px.
        val gap = maxOf(36.dp.roundToPx(), end.roundToPx() + 16.dp.roundToPx())
        (gap + footerPx + (overlay?.heightPx ?: 0)).toDp()
    }
}

internal fun footerViewport(height: Int, reserved: Int, row: Int): Int {
    val remaining = (height - reserved).coerceAtLeast(0)
    return remaining - minOf(row, remaining / 2)
}

// Keep the system handle legible without substituting an opaque strip for
// the last part of the list. This is a draw layer, never a touch target.
internal fun Modifier.scrollEdge(end: Dp, surface: Color): Modifier = if (end <= 0.dp) this else drawWithCache {
    val brush = Brush.verticalGradient(listOf(surface.copy(alpha = 0f), surface.copy(alpha = .64f)),
        startY = (size.height - end.toPx()).coerceAtLeast(0f), endY = size.height.coerceAtLeast(1f))
    onDrawWithContent {
        drawContent()
        drawRect(brush)
    }
}

// Breakpoints still use the safe height, not the extended drawing area.
@Immutable
internal class PageLayout(width: Float, height: Float, fontScale: Float, val scrollEnd: Float = 0f) {
    val margin = when {
        width >= 1600f -> 48
        width >= 1200f -> 36
        width >= 840f -> 28
        width >= 600f -> 22
        else -> 0
    }
    val gap = if (width >= 1200f) 24 else 16
    val maxWidth = if (width >= 1600f) 1440 else 1320
    val readingWidth = if (width >= 840f) 820 else 780
    private val usable = minOf(width, maxWidth.toFloat()) - 2 * margin
    private val scale = fontScale.coerceAtLeast(1f)
    private val safeHeight = height - scrollEnd
    val restartInHeader = safeHeight < 256f || safeHeight < 320f * scale && width < 480f * scale
    // Keep Back, at least one title slot and the transient restart action
    // clear, even if a window shrinks while the reminder is already visible.
    private val actionSpace = width - 2 * gutter(false) - if (restartInHeader) 144 else 96
    fun overflowActions(count: Int) = count > 1 && count * 48 > actionSpace
    val split = width >= 840f && safeHeight >= 480f && usable >= 2 * (208f + 156f * scale) + gap
    val groups = when {
        !split -> 1
        width >= 1200f && usable >= 3 * (176f + 154f * scale) + 2 * gap -> 3
        else -> 2
    }
    fun gutter(nothing: Boolean) = if (margin > 0) margin else if (nothing) 12 else 16
}

internal val LocalPageLayout = staticCompositionLocalOf { PageLayout(0f, 0f, 1f) }

@Composable
internal fun Modifier.pageWidth(nothing: Boolean, expanded: Boolean = false): Modifier {
    val layout = LocalPageLayout.current
    return widthIn(max = (if (expanded) layout.maxWidth else layout.readingWidth).dp)
        .fillMaxWidth().padding(horizontal = layout.gutter(nothing).dp)
}

// The entire page has one entering layer. Never keep a departing composition
// (and its group subscriptions, scan callbacks or editors) alive for a fade.
@Composable
internal fun EnteringPage(destination: Any, content: @Composable () -> Unit) {
    EnteringPageWithProgress(destination) { content() }
}

@Composable
internal fun EnteringPageWithProgress(destination: Any, content: @Composable (State<Float>) -> Unit) {
    val entry = rememberPageEntrance(destination)
    Box(Modifier.fillMaxSize().pageEntrance(entry)) { content(entry) }
}

@Composable
internal fun rememberPageEntrance(destination: Any): State<Float> {
    val amount = remember(destination) { Animatable(0f) }
    LaunchedEffect(amount) { amount.animateTo(1f, tween(230, easing = LinearOutSlowInEasing)) }
    return amount.asState()
}

internal fun Modifier.pageEntrance(entry: State<Float>) = clipToBounds().graphicsLayer {
    alpha = entry.value
    translationY = 18.dp.toPx() * (1f - entry.value)
}

// A new data set replaces the old one immediately. Do not keep outgoing
// actions alive or replay the page entrance on first composition or polling.
@Composable
internal fun Modifier.contentEntrance(destination: Any?, ready: Boolean = true): Modifier {
    var shown by remember { mutableStateOf(destination) }
    val target = if (ready) destination else shown
    val amount = remember(target) { Animatable(if (target == shown) 1f else 0f) }
    SideEffect { shown = target }
    LaunchedEffect(amount) {
        if (amount.value < 1f) amount.animateTo(1f, tween(190, easing = LinearOutSlowInEasing))
    }
    return graphicsLayer {
        alpha = amount.value
        translationY = 10.dp.toPx() * (1f - amount.value)
    }
}

internal fun groupRowAfterResize(row: Int, oldColumns: Int, columns: Int, size: Int): Int =
    (row.toLong() * oldColumns).coerceIn(0, (size - 1).coerceAtLeast(0).toLong()).toInt() / columns

internal data class PanePosition(val row: Int, val offset: Int)

// The first list owns the entire sequence on a phone. Transfer the logical
// row, not its screen coordinate, when it moves to or from the second pane.
internal fun movePanePosition(
    splitting: Boolean, primarySize: Int, secondaryActive: Boolean, position: PanePosition,
): PanePosition? = when {
    primarySize <= 0 -> null
    splitting && position.row >= primarySize -> position.copy(row = position.row - primarySize)
    !splitting && secondaryActive -> position.copy(row = position.row + primarySize)
    else -> null
}

internal class TabPanes(val first: LazyListState, val second: LazyListState)

// Create both savers outside a peer list's private composition. Only integer
// positions and the last active side survive a tab switch or recreation.
@Composable
internal fun rememberTabPanes(primarySize: Int, ready: Boolean): TabPanes {
    val first = rememberLazyListState()
    val second = rememberLazyListState()
    val split = primarySize > 0 && LocalPageLayout.current.split
    var previousSize by rememberSaveable { mutableIntStateOf(0) }
    var wasSplit by rememberSaveable { mutableStateOf(false) }
    var secondaryActive by rememberSaveable { mutableStateOf(false) }
    if (ready) {
        SideEffect {
            if (previousSize > 0 && primarySize > 0 && wasSplit != split) {
                val from = if (split) first else second
                val anchor = PanePosition(from.firstVisibleItemIndex, from.firstVisibleItemScrollOffset)
                val target = movePanePosition(split, if (split) previousSize else primarySize, secondaryActive, anchor)
                if (target != null) {
                    (if (split) second else first).requestScrollToItem(target.row, target.offset)
                    if (split) first.requestScrollToItem(0)
                }
                secondaryActive = split && target != null
            }
            previousSize = primarySize
            wasSplit = split
        }
        if (split) LaunchedEffect(first, second) {
            snapshotFlow { first.isScrollInProgress to second.isScrollInProgress }.collect { (left, right) ->
                if (left != right) secondaryActive = right
            }
        }
    }
    return remember(first, second) { TabPanes(first, second) }
}

// One list on a phone. On wider windows split only at a meaningful boundary
// (connection / profile, controlling / controlled). Both panes can scroll.
@Composable
internal fun TabBody(
    list: LazyListState,
    other: LazyListState? = null,
    second: (LazyListScope.() -> Unit)? = null,
    grid: Boolean = false,
    content: LazyListScope.() -> Unit,
) {
    val layout = LocalPageLayout.current
    val nothing = LocalNothing.current
    val split = second != null && layout.split
    val padding = pageContentPadding()
    val spacing = Arrangement.spacedBy(if (nothing) 1.dp else 2.dp)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(contentAlignment = Alignment.TopCenter) {
            Row(Modifier.pageWidth(nothing, split || grid).fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(layout.gap.dp)) {
                LazyColumn(Modifier.weight(1f).fillMaxHeight(), state = list, contentPadding = padding,
                    verticalArrangement = spacing) {
                    content()
                    if (!split) second?.invoke(this)
                }
                if (split) LazyColumn(Modifier.weight(1f).fillMaxHeight(),
                    state = checkNotNull(other), contentPadding = padding, verticalArrangement = spacing, content = second)
            }
        }
    }
}
