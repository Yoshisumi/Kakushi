package app.yoshisumi.kakushi

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun TvBackdrop(progress: Float, drawerWidth: Dp, content: @Composable () -> Unit) {
    val effect = if (progress > 0f && drawerWidth > 0.dp) {
        val opacity = rememberUpdatedState(progress.coerceAtMost(1f))
        val surface = MaterialTheme.colorScheme.surface
        remember(drawerWidth, surface) {
            // Keep an independently updating display list inside the cache. Changes to
            // the page (including lazy items) then reach both the sharp and blurred draws.
            Modifier.tvBlur(drawerWidth, surface) { opacity.value }.graphicsLayer()
        }
    } else Modifier
    Box(Modifier.fillMaxSize().then(effect)) { content() }
}

// Keep the two transitions relative to the exposed part of the page. Leave a
// clear strip at the right edge even in narrow windows with a wide drawer.
internal class TvBlurPlan(width: Float, height: Float, drawer: Float) {
    private val scale = minOf(.5f, 640f / maxOf(width, height))
    val light = IntSize((width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1))
    val strong = IntSize((light.width / 3).coerceAtLeast(1), (light.height / 3).coerceAtLeast(1))
    val edge = (drawer / width).coerceIn(0f, .9f) * light.width
    val middle = edge + (light.width - edge) * .36f
    val clear = edge + (light.width - edge) * .84f
}

internal val TV_RESTART_FADE = 24.dp

// Start the fade immediately below the safe focus area. Sample an extra
// strip above it so the blur kernel has real pixels at the transition.
internal class TvRestartBand(height: Float, tail: Float, fade: Float) {
    private val covered = tail.coerceAtMost(height)
    val strip = (covered + fade).coerceAtMost(height)
    val top = height - strip
    val clear = strip - covered
    val strong = clear + minOf(covered, fade)
    val middle = (clear + strong) / 2f
}

internal fun Modifier.tvRestartBlur(tail: Dp, surface: Color) =
    tvBlur(tail, surface, bottom = true) { 1f }.graphicsLayer()

private fun DrawScope.drawFitted(layer: GraphicsLayer, height: Float = size.height) {
    scale(size.width / layer.size.width, height / layer.size.height, Offset.Zero) {
        drawLayer(layer)
    }
}

private fun Modifier.tvBlur(extent: Dp, surface: Color, bottom: Boolean = false, opacity: () -> Float) = drawWithCache {
    if (size.isEmpty()) return@drawWithCache onDrawWithContent { drawContent() }
    val band = if (bottom) TvRestartBand(size.height, extent.toPx(), TV_RESTART_FADE.toPx()) else null
    val plan = TvBlurPlan(size.width, band?.strip ?: size.height, extent.toPx())
    val page = obtainGraphicsLayer()
    page.record { drawContent() }

    // On API 24–30 the two hardware downsampling passes alone soften the image.
    // Keep every intermediate texture small, including the isolated mask target.
    val light = obtainGraphicsLayer()
    val strong = obtainGraphicsLayer()
    light.compositingStrategy = CompositingStrategy.Offscreen
    strong.blendMode = BlendMode.DstOver // Also forces offscreen rendering.
    if (Build.VERSION.SDK_INT >= 31) {
        val small = 4.dp.toPx() * plan.light.width / size.width
        val large = 16.dp.toPx() * plan.strong.width / size.width
        light.renderEffect = BlurEffect(small, small, TileMode.Clamp)
        strong.renderEffect = BlurEffect(large, large, TileMode.Clamp)
    }
    light.record(size = plan.light) {
        // TvHome's enclosing Surface is outside the recorded page. Fill transparent
        // areas before filtering so the original lettering can't show through.
        drawRect(surface)
        if (band == null) drawFitted(page)
        else scale(size.width / page.size.width, size.height / band.strip, Offset.Zero) {
            translate(top = -band.top) { drawLayer(page) }
        }
    }
    strong.record(size = plan.strong) { drawFitted(light) }

    val overlay = obtainGraphicsLayer()
    overlay.compositingStrategy = CompositingStrategy.Offscreen
    val fade = listOf(Color.Black, Color.Transparent)
    val heavyMask: Brush
    val pageMask: Brush
    val shade: Brush?
    if (band == null) {
        heavyMask = Brush.horizontalGradient(fade, plan.edge, plan.middle)
        pageMask = Brush.horizontalGradient(fade, plan.middle, plan.clear)
        shade = null
    } else {
        val ratio = plan.light.height / band.strip
        val down = fade.reversed()
        heavyMask = Brush.verticalGradient(down, band.middle * ratio, band.strong * ratio)
        pageMask = Brush.verticalGradient(down, band.clear * ratio, band.middle * ratio)
        shade = Brush.verticalGradient(
            0f to surface.copy(alpha = 0f), .32f to surface.copy(alpha = .52f),
            1f to surface.copy(alpha = .86f), startY = band.top + band.clear, endY = size.height)
    }
    overlay.record(size = plan.light) {
        drawLayer(light)
        drawRect(heavyMask, blendMode = BlendMode.DstOut)
        drawFitted(strong) // Fill the cutout behind the remaining light blur.
        drawRect(pageMask, blendMode = BlendMode.DstIn)
    }
    onDrawWithContent {
        drawLayer(page)
        if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
            overlay.alpha = opacity()
            if (band == null) drawFitted(overlay)
            else translate(top = band.top) { drawFitted(overlay, band.strip) }
        }
        if (shade != null) drawRect(shade)
    }
}
