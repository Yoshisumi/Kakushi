package app.yoshisumi.kakushi

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.withResumed
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

// Main-thread handoff. Only the opaque request id and result code cross
// Android's activity boundary. A restored task cannot revive a scan.
internal class QrLive : QrStep {
    val key = "scan-${UUID.randomUUID()}"
    private var started = false
    private var result: QrResult? = null

    fun begin(): Boolean {
        if (started) return false
        started = true
        active[key] = this
        return true
    }

    fun accept(text: String): Boolean {
        if (active[key] !== this || result != null || text.isBlank()) return false
        result = QrResult(text)
        return true
    }

    fun take(): QrResult? = result.also { close() }

    override fun close() {
        started = true
        active.remove(key)
        result = null
    }

    companion object {
        private val active = mutableMapOf<String, QrLive>()
        fun find(key: String?) = active[key]
    }
}

private const val DENIED = Activity.RESULT_FIRST_USER
private const val UNAVAILABLE = Activity.RESULT_FIRST_USER + 1

@Composable
internal fun QrCameraLauncher(activity: ComponentActivity, request: QrRequest, live: QrLive) {
    LaunchedEffect(activity, live) {
        val launcher = activity.activityResultRegistry.register(live.key, ActivityResultContracts.StartActivityForResult()) {
            if (request.step === live) request.move(live, when (it.resultCode) {
                Activity.RESULT_OK -> live.take()
                DENIED -> QrError(R.string.qr_permission)
                UNAVAILABLE -> QrError(R.string.camera_error)
                else -> null
            })
        }
        try {
            activity.lifecycle.withResumed {
                if (!activity.isFinishing && request.step === live && live.begin()) {
                    launcher.launch(Intent(activity, QrCaptureActivity::class.java).putExtra("request", live.key))
                }
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            request.move(live, QrError(R.string.camera_error))
        } finally {
            launcher.unregister()
        }
    }
}

class QrCaptureActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val live = QrLive.find(intent.getStringExtra("request"))
        if (live == null || television) return finish()
        setContent {
            KakushiTheme {
                val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
                var asked by rememberSaveable { mutableStateOf(false) }
                var granted by remember { mutableStateOf(hasCameraPermission()) }
                val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                    granted = it
                    if (!it) complete(DENIED)
                }
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = false
                        isAppearanceLightNavigationBars = false
                    }
                }
                LaunchedEffect(resumed) {
                    if (resumed && !isFinishing) {
                        if (QrLive.find(live.key) !== live) finish()
                        else if (hasCameraPermission()) granted = true
                        else if (granted) complete(DENIED)
                        else if (!asked) {
                            asked = true
                            try { permission.launch(Manifest.permission.CAMERA) }
                            catch (_: RuntimeException) { complete(UNAVAILABLE) }
                        }
                    }
                }
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    if (granted && resumed) Capture(live)
                }
            }
        }
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun complete(code: Int) {
        if (isFinishing) return
        setResult(code)
        finish()
    }

    @Composable
    private fun BoxScope.Capture(live: QrLive) {
        var torch by remember { mutableStateOf(false) }
        var available by remember { mutableStateOf(false) }
        var hit by remember { mutableStateOf<Pair<String, Rect>?>(null) }
        val progress = remember { Animatable(0f) }
        val bounce = rememberInfiniteTransition(label = "QR waiting").animateFloat(
            initialValue = 1f, targetValue = 1f,
            animationSpec = infiniteRepeatable(keyframes {
                durationMillis = 1500
                1f at 0 using LinearEasing
                PeakScale at 167 using CubicBezierEasing(.58f, 0f, .59f, 1f)
                .97f at 333 using CubicBezierEasing(.15f, 0f, .42f, 1f)
                1f at 500
            }), label = "QR corners")
        val lockedScale = remember(hit) { if (hit == null) null else bounce.value }
        val haptics = LocalHapticFeedback.current
        QrCamera(Modifier.fillMaxSize(), torch, hit != null, { available = it }, { text, rect ->
            if (hit == null && text.isNotBlank() && !isFinishing && lifecycle.currentState == Lifecycle.State.RESUMED)
                hit = text to rect
        }, {
            if (hit == null && lifecycle.currentState == Lifecycle.State.RESUMED) complete(UNAVAILABLE)
        })
        hit?.let { detected ->
            LaunchedEffect(detected) {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                progress.animateTo(1f, tween(310, easing = FastOutSlowInEasing))
                delay(110)
                if (!isFinishing && lifecycle.currentState == Lifecycle.State.RESUMED)
                    complete(if (live.accept(detected.first)) RESULT_OK else RESULT_CANCELED)
            }
        }
        QrCameraOverlay(available, torch, hit?.second, { progress.value }, { lockedScale ?: bounce.value },
            onTorch = { torch = it; haptics.step() })
    }
}

private const val PeakScale = 1.05f
private val TorchSize = 56.dp
private fun torchMargin(heightDp: Float) = (heightDp - 300f).coerceIn(8f, 44f).dp

private data class TorchLayout(val side: Boolean, val diameter: Float, val margin: Float)

private fun torchLayout(height: Float, safe: Rect, density: Float): TorchLayout {
    val margin = torchMargin(height / density).value * density
    val diameter = TorchSize.value * density
    // Switch before the two 10dp edges squeeze the guide below 48dp.
    if (safe.height >= diameter + margin + 68f * density)
        return TorchLayout(false, diameter, margin)
    val side = safe.width >= safe.height
    val length = maxOf(safe.width, safe.height).coerceAtLeast(0f)
    return TorchLayout(side, minOf(diameter, safe.minDimension, length * .5f).coerceAtLeast(0f),
        minOf(8f * density, length * .1f))
}

@Composable
internal fun QrCameraOverlay(
    available: Boolean, torch: Boolean, target: Rect?, progress: () -> Float, bounce: () -> Float,
    insets: WindowInsets? = null, onTorch: (Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val direction = LocalLayoutDirection.current
        val density = LocalDensity.current
        val drawing = insets ?: WindowInsets.safeDrawing
        val safe = with(density) {
            Rect(drawing.getLeft(this, direction).toFloat(), drawing.getTop(this).toFloat(),
                constraints.maxWidth.toFloat() - drawing.getRight(this, direction),
                constraints.maxHeight.toFloat() - drawing.getBottom(this))
        }
        val baseLayout = torchLayout(constraints.maxHeight.toFloat(), safe, density.density)
        // Leave the system back gesture strip free when moving the button to the right.
        val layout = if (baseLayout.side && insets == null) {
            val extra = (WindowInsets.safeGestures.getRight(density, direction) - drawing.getRight(density, direction))
                .coerceAtLeast(0)
            baseLayout.copy(margin = baseLayout.margin + extra)
        } else baseLayout
        Canvas(Modifier.fillMaxSize()) {
            val t = progress()
            val frame = qrGuide(size, target, t, bounce(), safe, this.density, layout)
            if (frame.isEmpty) return@Canvas
            val radius = frame.minDimension * (.136f - .071f * t)
            val reach = .2334f + .2666f * t
            val x = frame.left
            val y = frame.top
            val corner = Path().apply {
                moveTo(x, y + frame.height * reach)
                lineTo(x, y + radius)
                arcTo(Rect(x, y, x + 2 * radius, y + 2 * radius), 180f, 90f, false)
                lineTo(x + frame.width * reach, y)
            }
            val thickness = (frame.minDimension * .02288f).coerceIn(2.dp.toPx(), 6.dp.toPx())
            val stroke = Stroke(thickness, cap = StrokeCap.Round, join = StrokeJoin.Round)
            repeat(4) { i ->
                scale(if (i % 2 == 0) 1f else -1f, if (i < 2) 1f else -1f, frame.center) {
                    drawPath(corner, Color.White, style = stroke)
                }
            }
        }
        if (available && target == null && !safe.isEmpty) {
            val label = stringResource(R.string.qr_torch)
            val margin = with(density) { layout.margin.toDp() }
            val diameter = with(density) { layout.diameter.toDp() }
            val placement = if (layout.side)
                Modifier.align(AbsoluteAlignment.CenterRight).windowInsetsPadding(drawing).absolutePadding(right = margin)
            else Modifier.align(Alignment.BottomCenter).windowInsetsPadding(drawing).padding(bottom = margin)
            IconToggleButton(checked = torch, onCheckedChange = onTorch,
                modifier = placement.size(diameter)
                    .semantics { contentDescription = label },
                shape = CircleShape, colors = IconButtonDefaults.iconToggleButtonColors(
                    containerColor = Color.Black.copy(alpha = .65f), checkedContainerColor = Color.White)) {
                Canvas(Modifier.size(25.dp)) {
                    val unit = size.width / 24f
                    val bolt = Path().apply {
                        moveTo(7 * unit, 2 * unit); lineTo(18 * unit, 2 * unit)
                        lineTo(13 * unit, 10 * unit); lineTo(18 * unit, 10 * unit)
                        lineTo(8 * unit, 22 * unit); lineTo(11 * unit, 13 * unit)
                        lineTo(6 * unit, 13 * unit); close()
                    }
                    drawPath(bolt, if (torch) Color.Black else Color.White,
                        style = Stroke(1.8f * unit, join = StrokeJoin.Round))
                    if (!torch) drawLine(Color.White, Offset(2f, 2f) * unit, Offset(22f, 22f) * unit,
                        2f * unit, StrokeCap.Round)
                }
            }
        }
    }
}

internal fun qrGuide(
    size: Size, target: Rect?, progress: Float, scale: Float = 1f,
    safe: Rect = Rect(Offset.Zero, size), density: Float = 1f,
): Rect = qrGuide(size, target, progress, scale, safe, density, torchLayout(size.height, safe, density))

private fun qrGuide(
    size: Size, target: Rect?, progress: Float, scale: Float,
    safe: Rect, density: Float, layout: TorchLayout,
): Rect {
    // Keep the same starting frame when stopping the camera clears torch availability.
    val reserve = layout.diameter + layout.margin
    val space = if (layout.side) safe.copy(right = safe.right - reserve)
        else safe.copy(bottom = safe.bottom - reserve)
    val room = space.deflate(minOf(10f * density, space.minDimension * .15f))
    val base = size.minDimension * (636f / 1080f)
    val peak = minOf(base * PeakScale, room.width, room.height).coerceAtLeast(0f)
    val side = peak * (scale / PeakScale)
    val desiredY = maxOf(size.height * .29625f, base * .64f)
    val travel = (room.height - peak).coerceAtLeast(0f) / 2f
    val x = if (layout.side) minOf(safe.center.x, room.right - peak / 2f) else room.center.x
    val center = Offset(x, room.center.y + (desiredY - room.center.y).coerceIn(-travel, travel))
    val initial = Rect(center - Offset(side, side) / 2f, Size(side, side))
    return if (target == null) initial else lerp(initial, target, progress.coerceIn(0f, 1f))
}
