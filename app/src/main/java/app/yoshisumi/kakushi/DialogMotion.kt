package app.yoshisumi.kakushi

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// Leave the dialog readable until the gesture commits.
internal fun dialogPreview(progress: Float, start: Float = 1f): Float =
    start * (1f - .45f * FastOutLinearInEasing.transform(progress.coerceIn(0f, 1f)))

// Keep the real dialog window (focus, IME, accessibility and secure flag)
// mounted through its exit. Compose supplies the system duration scale.
internal class DialogMotion {
    private val progress = Animatable(0f)
    private var afterDismiss by mutableStateOf<(() -> Unit)?>(null)
    private var dismissed = false
    val closing get() = afterDismiss != null
    val entered get() = !closing && progress.value == 1f
    val modifier = Modifier.frame(editor = false)
    val editorModifier get() = Modifier.frame(editor = true)
    private fun Modifier.frame(editor: Boolean) = graphicsLayer {
        val amount = progress.value
        alpha = amount
        scaleX = .92f + .08f * amount
        scaleY = scaleX
        // Only the full-window editor exposes the window corners as it scales.
        if (editor) {
            shape = RoundedCornerShape(24.dp * (1f - amount))
            clip = amount < 1f
        }
    }

    fun close(after: () -> Unit = {}) {
        if (!closing) afterDismiss = after
    }

    // Register in the dialog's own composition, never on the activity.
    // Scrub the existing animation, then finish or rewind from the last frame.
    @Composable
    fun BackPreview(canDismiss: () -> Boolean = { true }) {
        val scope = rememberCoroutineScope()
        val latest by rememberUpdatedState(canDismiss)
        fun rebound() {
            scope.launch {
                if (!closing) progress.animateTo(1f, tween(180, easing = LinearOutSlowInEasing))
            }
        }
        PredictiveBackHandler(enabled = !closing) { events ->
            val motion = currentCoroutineContext()[MotionDurationScale]?.scaleFactor != 0f
            var start: Float? = null
            try {
                events.collect { event ->
                    if (motion && !closing) {
                        // A second swipe can interrupt entry or a cancelled swipe's rebound.
                        val initial = start ?: progress.value.also { start = it }
                        progress.snapTo(dialogPreview(event.progress, initial))
                    }
                }
                if (!closing) {
                    if (latest()) close() else rebound()
                }
            } catch (cancelled: CancellationException) {
                rebound()
                throw cancelled
            }
        }
    }

    @Composable
    fun Animate(dismiss: () -> Unit, retainedDraft: Boolean = false) {
        val onDismiss by rememberUpdatedState(dismiss)
        val action = afterDismiss
        // A new Activity must not reopen a draft that was already dismissed.
        // Drop it on an interrupted exit, without replaying the queued action.
        if (retainedDraft) DisposableEffect(this) {
            onDispose { if (closing && !dismissed) onDismiss() }
        }
        LaunchedEffect(action) {
            if (action == null) {
                progress.animateTo(1f, tween(220, easing = LinearOutSlowInEasing))
            } else {
                progress.animateTo(0f, tween((140 * progress.value).roundToInt(), easing = FastOutLinearInEasing))
                dismissed = true
                onDismiss()
                action()
            }
        }
    }
}

@Composable
internal fun rememberDialogMotion(dismiss: () -> Unit): DialogMotion {
    val motion = remember { DialogMotion() }
    motion.Animate(dismiss)
    return motion
}

@Composable
internal fun rememberDraftMotion(dismiss: () -> Unit): DialogMotion {
    val motion = remember { DialogMotion() }
    motion.Animate(dismiss, retainedDraft = true)
    return motion
}

internal class DialogLayout(width: Dp, height: Dp, fontScale: Float) {
    private val scale = fontScale.coerceAtLeast(1f)
    // Two lines of title, pager, Cancel, progress, padding and one full row.
    val pickerHeight = maxOf(height, 288.dp * scale)
    val wholeScroll = height < pickerHeight || width < 256.dp * scale
    // Under whole-dialog scrolling, give a nested list at least two rows.
    val bodyHeight = maxOf(96.dp * scale, height - 112.dp * scale)
}

// The host window includes any margins already supplied by the device. Apply
// a ceiling to the dialog's offer so a narrower platform layout stays intact.
internal fun Density.dialogLimits(
    window: IntSize, safe: WindowInsets, direction: LayoutDirection, offered: Constraints,
): Constraints {
    if (window.width <= 0 || window.height <= 0) return offered
    val width = (window.width - safe.getLeft(this, direction) - safe.getRight(this, direction)).coerceAtLeast(0)
    val height = (window.height - safe.getTop(this) - safe.getBottom(this)).coerceAtLeast(0)
    // Preserve Material's 280 dp minimum where possible, easing the side
    // margin from 8% to 5% on narrow phones and split-screen windows.
    val side = minOf(32.dp.roundToPx(), (width * .08f).roundToInt(),
        maxOf((width - 280.dp.roundToPx()) / 2, (width * .05f).roundToInt()))
    val vertical = minOf(16.dp.roundToPx(), (height * .04f).roundToInt())
    return offered.copy(
        maxWidth = (width - 2 * side).coerceIn(offered.minWidth, offered.maxWidth),
        maxHeight = (height - 2 * vertical).coerceIn(offered.minHeight, offered.maxHeight),
    )
}

// Capture the host before opening the dialog. Read insets during measurement
// so an IME animation can resize the content without rebuilding the dialog.
@Composable
internal fun Modifier.dialogBounds(): Modifier {
    val host = LocalWindowInfo.current
    val safe = if (LocalTelevision.current) tvWindowInsets() else pageInsets()
    return layout { measurable, constraints ->
        val child = measurable.measure(dialogLimits(host.containerSize, safe, layoutDirection, constraints))
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }
}

// Same single-pass window constraints as KakushiAlertDialog, for pickers
// and detail windows which draw their own Surface rather than an alert.
@Composable
internal fun BoundedDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    val bounds = Modifier.dialogBounds().widthIn(max = 560.dp)
    Dialog(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(bounds, propagateMinConstraints = true) { content() }
    }
}

@Composable
internal fun FormDialog(
    onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    title: @Composable () -> Unit, text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit, dismissButton: (@Composable () -> Unit)? = null,
) {
    KakushiAlertDialog(onDismissRequest, modifier, title, text = {
        Box(Modifier.fillMaxWidth()) { text() }
    }, confirmButton = confirmButton, dismissButton = dismissButton, scrollBody = true)
}

// Lists and existing scrolling forms own their scroll state. Set scrollBody
// for plain text and non-scrolling fields. Keep fields mounted as the IME moves.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KakushiAlertDialog(
    onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    title: (@Composable () -> Unit)? = null, text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit, dismissButton: (@Composable () -> Unit)? = null,
    dismissOnBackPress: Boolean = true, scrollBody: Boolean = false,
) {
    // A platform-width floating window can measure the same text field twice
    // with different widths on every pass (e.g. 272 and 281 dp). Let our safe
    // bounds and Material's width cap own the width in one pass instead.
    val properties = DialogProperties(dismissOnBackPress = dismissOnBackPress, usePlatformDefaultWidth = false)
    BasicAlertDialog(onDismissRequest, modifier.dialogBounds(), properties) {
        Surface(shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor) {
            BoxWithConstraints(propagateMinConstraints = true) {
                val layout = DialogLayout(maxWidth, maxHeight, LocalDensity.current.fontScale)
                val compact = layout.wholeScroll
                val scroll = rememberScrollState()
                val gap = if (compact) 12.dp else 24.dp
                val frame = if (compact) Modifier.verticalScroll(scroll) else Modifier
                Column(frame.padding(gap)) {
                    if (title != null) {
                        CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.titleContentColor) {
                            ProvideTextStyle(MaterialTheme.typography.headlineSmall, title)
                        }
                        Spacer(Modifier.height(if (compact) 8.dp else 16.dp))
                    }
                    val body = when {
                        compact && scrollBody -> Modifier
                        compact -> Modifier.heightIn(max = layout.bodyHeight)
                        scrollBody -> Modifier.weight(1f, fill = false).verticalScroll(scroll)
                        else -> Modifier.weight(1f, fill = false)
                    }
                    Box(body) {
                        CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
                            ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                        }
                    }
                    FlowRow(Modifier.align(Alignment.End).padding(top = gap),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}

// Lazy lists always need a finite height. In a short window let the title
// and pager scroll out of the way instead of allocating zero to the list.
@Composable
internal fun PagedPickerColumn(content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints {
        val layout = DialogLayout(maxWidth, maxHeight, LocalDensity.current.fontScale)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .heightIn(max = layout.pickerHeight).padding(16.dp), content = content)
    }
}
