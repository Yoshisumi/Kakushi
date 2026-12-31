package app.yoshisumi.kakushi

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch

private val LazyListItemInfo.center get() = offset + size / 2f

private class ProfileDrag(private val list: LazyListState) {
    var id by mutableStateOf<String?>(null)
        private set
    private var center by mutableFloatStateOf(0f)

    private fun item(key: String) = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    fun start(key: String) {
        center = item(key)?.center ?: return
        id = key
    }

    fun by(dy: Float) { center += dy }
    fun end() { id = null }
    fun translation(key: String) = item(key)?.let { center - it.center } ?: 0f

    // The pointer stays in viewport coordinates even as the list scrolls or
    // rows of different heights move around it. Only examine visible rows.
    fun settle(key: String, ids: List<String>, move: (String, Int) -> Unit): Boolean {
        if (id != key) return false
        val layout = list.layoutInfo
        val active = item(key) ?: return false
        val target = profileDropTarget(layout.visibleItemsInfo, active, center) { it.center }
        if (target != null) {
            if (ids.getOrNull(active.index) != key || ids.getOrNull(target.index) != target.key) return false
            if (list.firstVisibleItemIndex == minOf(active.index, target.index)) {
                list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
            }
            move(key, target.index)
            return true
        }
        return false
    }

    suspend fun scroll(key: String, step: Float) {
        val layout = list.layoutInfo
        val active = item(key) ?: return end()
        val edge = active.size * .65f
        val dy = when {
            center < layout.viewportStartOffset + edge -> -step
            center > layout.viewportEndOffset - edge -> step
            else -> return
        }
        list.scrollBy(dy)
    }
}

@Composable
internal fun ProfileOrderDialog(
    listing: ProfileListing, dismiss: () -> Unit, beforeCancel: () -> Unit = {},
    save: (String?, List<String>?) -> Unit,
) {
    val motion = rememberDialogMotion(dismiss)
    fun cancel(): Boolean {
        if (motion.closing) return false
        beforeCancel()
        return true
    }
    fun close() { if (cancel()) motion.close() }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val drag = remember(list) { ProfileDrag(list) }
    val haptics = LocalHapticFeedback.current
    val stamp = rememberSaveable { listing.stamp.orEmpty() }.ifEmpty { null }
    val custom = rememberSaveable { listing.custom }
    var draft by rememberSaveable { mutableStateOf(listing.rows.joinToString(",") { it.id }) }
    val rows = remember(listing.rows, draft) { listing.rows.arranged(draft.split(',')) }
    val ids = remember(rows) { rows.map { it.id } }
    val latestIds by rememberUpdatedState(ids)
    val speed = with(LocalDensity.current) { 420.dp.toPx() }
    fun move(id: String, to: Int) {
        val old = latestIds
        val updated = moveProfile(old, id, to)
        if (old === updated) return
        draft = updated.joinToString(",")
        haptics.step()
        if (drag.id == null) {
            val layout = list.layoutInfo
            val target = layout.visibleItemsInfo.firstOrNull { it.index == to }
            if (target == null || target.offset < layout.viewportStartOffset ||
                target.offset + target.size > layout.viewportEndOffset
            ) scope.launch { list.animateScrollToItem(to) }
        }
    }
    val moveLatest by rememberUpdatedState(::move)
    fun confirm(order: List<String>?) {
        if (motion.closing || drag.id != null) return
        haptics.step()
        motion.close()
        // Hand the confirmed action to the Activity model before animating.
        save(stamp, order)
    }
    LaunchedEffect(drag.id, speed) {
        val id = drag.id ?: return@LaunchedEffect
        var last = withFrameNanos { it }
        while (drag.id == id) {
            val now = withFrameNanos { it }
            if (drag.id != id) break
            if (!drag.settle(id, latestIds, moveLatest)) {
                drag.scroll(id, speed * ((now - last).coerceAtMost(32_000_000L) / 1e9f))
            }
            last = now
        }
    }
    Dialog(onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        motion.BackPreview(::cancel)
        Surface(motion.modifier.windowInsetsPadding(pageInsets()).widthIn(max = 660.dp).padding(14.dp),
            shape = MaterialTheme.shapes.extraLarge) {
            ProfileOrderFrame { viewport ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.p_order), Modifier.weight(1f).padding(12.dp),
                        style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (custom) Action(stringResource(R.string.p_order_default), Icons.Rounded.Refresh) {
                        confirm(null)
                    }
                }
                LazyColumn(viewport, state = list,
                    verticalArrangement = Arrangement.spacedBy(CardGap)) {
                    itemsIndexed(rows, key = { _, p -> p.id }) { index, p ->
                        val active = drag.id == p.id
                        val placement = if (!active) Modifier.animateItem() else Modifier.zIndex(1f)
                            .graphicsLayer { translationY = drag.translation(p.id) }
                        val colors = MaterialTheme.colorScheme
                        Surface(placement, shape = MaterialTheme.shapes.medium,
                            color = if (active) colors.primaryContainer else colors.surfaceContainer,
                            contentColor = if (active) colors.onPrimaryContainer else colors.onSurface) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(48.dp).pointerInput(drag, p.id) {
                                    detectDragGestures(
                                        onDragStart = { drag.start(p.id) },
                                        onDragEnd = {
                                            drag.settle(p.id, latestIds, moveLatest)
                                            drag.end()
                                        },
                                        onDragCancel = drag::end,
                                    ) { change, delta -> change.consume(); drag.by(delta.y) }
                                }, contentAlignment = Alignment.Center) {
                                    Icon(ImageVector.vectorResource(R.drawable.profile_grip), null)
                                }
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text(p.name, style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (p.active) Text(stringResource(R.string.p_selected),
                                        style = MaterialTheme.typography.labelMedium)
                                }
                                IconButton({ move(p.id, index - 1) }, enabled = index > 0 && drag.id == null) {
                                    Icon(Icons.Rounded.KeyboardArrowUp, "${stringResource(R.string.cp_up)} · ${p.name}")
                                }
                                IconButton({ move(p.id, index + 1) }, enabled = index < rows.lastIndex && drag.id == null) {
                                    Icon(Icons.Rounded.KeyboardArrowDown, "${stringResource(R.string.cp_down)} · ${p.name}")
                                }
                            }
                        }
                    }
                }
                FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(::close) { Text(stringResource(android.R.string.cancel)) }
                    TextButton({ confirm(ids) }, enabled = !motion.closing && drag.id == null) {
                        Text(stringResource(R.string.p_save))
                    }
                }
            }
        }
    }
}

// Keep headers out of the list: drag targets use the profile indices.
@Composable
private fun ProfileOrderFrame(content: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(12.dp)) {
        val layout = DialogLayout(maxWidth, maxHeight, LocalDensity.current.fontScale)
        val frame = rememberScrollState()
        Column(if (layout.wholeScroll) Modifier.verticalScroll(frame) else Modifier) {
            val viewport = if (layout.wholeScroll) Modifier.heightIn(max = layout.bodyHeight)
                else Modifier.weight(1f, fill = false)
            content(viewport)
        }
    }
}
