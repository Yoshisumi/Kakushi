package app.yoshisumi.kakushi

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class InterfaceMode(val label: Int) {
    Auto(R.string.tv_auto), Phone(R.string.tv_phone), Tv(R.string.tv_television);

    internal fun resolve(leanback: () -> Boolean, television: () -> Boolean): Boolean = when (this) {
        Auto -> leanback() || television()
        Phone -> false
        Tv -> true
    }
}

internal fun Context.isTelevision(mode: InterfaceMode): Boolean = mode.resolve(
    { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) },
    { getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION },
)

@Composable
internal fun InterfaceModeRow(options: Appearance, first: Boolean = false, last: Boolean = false) {
    val activity = LocalActivity.current
    val haptics = LocalHapticFeedback.current
    var show by remember { mutableStateOf(false) }
    val title = stringResource(R.string.tv_interface)
    SettingRow(Icons.Rounded.Settings, title, stringResource(options.interfaceMode.label), first, last) {
        show = true
    }
    if (!show) return
    val motion = rememberDialogMotion { show = false }
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() }, title = { Text(title) }, text = {
        motion.BackPreview()
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
            InterfaceMode.entries.forEach { mode ->
                val selected = options.interfaceMode == mode
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).roundedInput()
                    .selectable(selected, role = Role.RadioButton) {
                        if (selected) motion.close()
                        else if (!motion.closing) {
                            haptics.step()
                            motion.close { activity?.finish() }
                            options.changeInterfaceMode(mode)
                        }
                    }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, null)
                    Text(stringResource(mode.label), Modifier.padding(start = 16.dp))
                }
            }
        }
    }, confirmButton = {
        TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
    })
}

// Input is the safe window in dp. TV firmware often reports the same logical
// viewport for 1080p and 4K. Never infer viewing distance from physical DPI.
internal class TvLayout(width: Float, height: Float, fontScale: Float, overscan: Boolean = true) {
    // A handset showing the TV interface has a cutout and system insets,
    // not another 10% of unavailable screen. Keep ordinary side gutters there.
    val insetX = if (overscan) width * .05f else minOf(16f, width * .04f)
    val insetY = if (overscan) height * .05f else 0f
    val scale = minOf(width / 960f, height / 540f).coerceIn(1f, 2.5f)
    val safeWidth = (width - 2 * insetX) / scale
    val safeHeight = (height - 2 * insetY) / scale
    val frame = safeWidth.coerceAtLeast(0f)
    private val text = fontScale.coerceAtLeast(1f)
    val compact = frame < 714f * text
    // Settings pins this width on wide windows. Its shortcut drawer still
    // overlays other pages without reflowing grids or changing the QR budget.
    val rail = minOf(frame * .9f, maxOf(236f * text, frame * .31f).coerceAtMost(356f))
    val content = frame
    val qr = minOf(content * .88f, safeHeight * .60f, 300f)
    val inlineQr = !compact && content - qr >= 280f * text
    // In a short window a multiline fixed action can consume the entire
    // space below the title. Keep it reachable at the end of the directory.
    val restartInRail = safeHeight < 320f * text

    // Leave room under the last focused action even in immersive mode. A
    // larger TV overscan or system inset already supplies that breathing room.
    fun bottom(systemEnd: Float) = maxOf(16f, (systemEnd + insetY) / scale)
}

// Use the measured space remaining *after* the common title and any restart
// action. Keep seven intact rows on a standard TV, five on shorter displays.
internal class TvRailSize(height: Float) {
    val spacing = when {
        height >= 420f -> 7
        height >= 402f -> 4
        height >= 390f -> 2
        height >= 302f -> 7
        height >= 290f -> 4
        else -> 2
    }
    val button = if (height >= 282f) 54 else 48
}

// Already excludes the dialog margins and content padding. Keep the code
// at the top of a single viewport even when the instructions span pages.
internal class TvGeoLayout(width: Float, height: Float, fontScale: Float) {
    val side = minOf(240f, width - 2f, height - 2f).coerceAtLeast(0f)
    val inline = width - side - 16f >= 220f * fontScale.coerceAtLeast(1f)
}

internal val LocalTvEnd = compositionLocalOf { 0.dp }

// Centre the ink, whose midpoint is 26.5/56 rather than half the viewport.
internal fun tvHeadingTop(header: Float, height: Float) = header / 2f - height * 26.5f / 56f

// kakushi_wordmark.xml: the visible strokes run from y=1 to y=52
// in a 56-unit viewport. Font bounds are relative to the first baseline.
internal class TvTitleInk(height: Float, top: Float, bottom: Float) {
    private val scale = (height * 51f / 56f / (bottom - top).coerceAtLeast(1f)).coerceAtMost(1.1f)
    val fontSize = height * scale
    val baseline = height / 56f - top * scale
}

internal fun tvRestScale(selected: Boolean) = if (selected) .975f else .95f

// Start moving immediately, including when the remote repeats faster than
// the duration. The Compose clock also applies the system's motion scale.
internal val tvScrollSpec = tween<Float>(210, easing = LinearOutSlowInEasing)
internal suspend fun ScrollableState.tvScrollBy(delta: Float) = animateScrollBy(delta, tvScrollSpec)

// A remote may send several steps before the next frame. Accumulate them
// against the intended position, but animate from the actual scroll offset.
internal class TvReader {
    private var destination = 0
    private var motion: Job? = null
    val moving get() = motion?.isActive == true
    fun cancel() { motion?.cancel() }

    fun move(scope: CoroutineScope, scroll: ScrollableState, position: Int, step: (Int) -> Float): Boolean {
        val start = if (moving) destination else position
        val distance = step(start).roundToInt()
        if (distance == 0) return moving
        cancel()
        destination = start + distance
        val delta = destination - position
        motion = if (delta == 0) null else scope.launch { scroll.tvScrollBy(delta.toFloat()) }
        return true
    }
}

// The actual scroll viewport extends past the last safe focus position. Use
// the shortest correction so a visible item doesn't jump on every key press.
internal class TvFocusBounds(private val endPx: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val height = (containerSize - endPx).coerceAtLeast(1f)
        val overflow = offset + size - height
        return when {
            size > height -> offset.coerceAtLeast(0f) + overflow.coerceAtMost(0f)
            offset < 0f -> offset
            else -> overflow.coerceAtLeast(0f)
        }
    }
}

// A large-font row (or the overview attached to the first button) can be
// taller than the whole pane. Read it in both directions before moving on.
internal fun tvReadingStep(offset: Int, size: Int, height: Int, down: Boolean, header: Boolean = false): Float {
    // The first item's intro isn't focusable. Returning to the button may
    // expose only the button, even if both would fit in the viewport.
    if (height <= 0 || size <= height && (down || !header)) return 0f
    val step = maxOf(1f, height * .65f)
    return if (down) (offset + size - height).toFloat().coerceIn(0f, step)
        else offset.toFloat().coerceIn(-step, 0f)
}

// A header and its action share a lazy item. Reading the intro can leave the
// focused button outside the safe pane. For a very tall button require it to
// fill the pane instead of requiring an impossible fully visible position.
internal fun tvActionInView(bottom: Int, button: Int, height: Int): Boolean {
    if (height <= 0 || button <= 0) return false
    return bottom in minOf(button, height)..maxOf(button, height)
}

// The inline restart button is the last child immediately above the safe
// padding. Scrolling with PageUp or touch doesn't necessarily move focus.
internal fun tvRailEndInView(remaining: Int, button: Int, viewport: Int, tail: Int): Boolean {
    val height = viewport - tail
    if (height <= 0 || button <= 0) return false
    return remaining in 0..maxOf(0, button - height)
}

// Keep the end of exceptionally long provider names visible without feeding
// an entire oversized IPC row into an unlimited-height text layout.
internal fun tvReadableTitle(title: String): String {
    if (title.length <= 512) return title
    val head = if (title[255].isHighSurrogate()) 255 else 256
    val tail = if (title[title.length - 256].isLowSurrogate()) 255 else 256
    return title.take(head) + "…" + title.takeLast(tail)
}

internal enum class TvSection(val label: Int) {
    Home(R.string.tab_home), Groups(R.string.groups), Profiles(R.string.profile),
    Pair(R.string.paired_devices), Settings(R.string.settings),
}

internal enum class TvBack { CloseMenu, Groups, Home, Exit }

internal fun tvBack(section: TvSection, detail: Boolean, inRail: Boolean) = when {
    inRail -> TvBack.CloseMenu
    detail -> TvBack.Groups
    section != TvSection.Home -> TvBack.Home
    else -> TvBack.Exit
}

// Preserve identity across reordering. A removed row falls back to its
// successor, or its predecessor when removed from the bottom of the list.
internal fun tvFocusIndex(ids: List<String>, previous: String?, index: Int, selected: Int): Int {
    if (ids.isEmpty()) return -1
    if (previous == null) return selected.coerceIn(0, ids.lastIndex)
    return ids.indexOf(previous).takeIf { it >= 0 } ?: index.coerceIn(0, ids.lastIndex)
}

// TV Material couples its Release and click on key-up. If that key-up has
// to be suppressed, the same owner must also unwind the pressed appearance.
internal class TvPress(private val source: MutableInteractionSource = MutableInteractionSource()) {
    private var down: Long? = null
    private var keyCode = 0
    private var deviceId = 0
    private var active: PressInteraction.Press? = null
    private var timer: Job? = null

    fun begin(time: Long, enabled: Boolean, key: Int = 0, device: Int = 0) {
        clear()
        if (!enabled) return
        down = time
        keyCode = key
        deviceId = device
        active = PressInteraction.Press(Offset.Zero).also { source.tryEmit(it) }
    }

    fun clear() { finish(false) }

    // Do not depend on repeat events: many infrared remotes only send a
    // down/up pair. Consume the press before opening another focus owner.
    fun hold(scope: CoroutineScope, timeout: Long, allowed: () -> Boolean, action: () -> Unit) {
        val original = active ?: return
        timer?.cancel()
        timer = scope.launch {
            delay(timeout)
            if (active !== original) return@launch
            timer = null
            val perform = allowed()
            finish(perform)
            if (perform) action()
        }
    }

    fun release(time: Long, allowed: Boolean = true, key: Int = 0, device: Int = 0): Boolean {
        if (down != time || keyCode != key || deviceId != device) return false
        finish(allowed)
        return allowed
    }

    private fun finish(click: Boolean) {
        timer?.cancel()
        timer = null
        val press = active ?: return
        active = null
        down = null
        source.tryEmit(if (click) PressInteraction.Release(press) else PressInteraction.Cancel(press))
    }
}
