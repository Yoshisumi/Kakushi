package app.yoshisumi.kakushi

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.google.zxing.common.BitMatrix

internal fun DrawScope.drawModules(modules: BitMatrix) {
    renderQr(modules, size.width.toInt(), size.height.toInt(),
        background = { radius -> drawRoundRect(Color.White, cornerRadius = CornerRadius(radius)) },
        module = { x, y, side ->
            drawRect(Color.Black, Offset(x.toFloat(), y.toFloat()), Size(side.toFloat(), side.toFloat()))
        })
}

internal inline fun renderQr(
    modules: BitMatrix, width: Int, height: Int,
    background: (radius: Float) -> Unit, module: (x: Int, y: Int, side: Int) -> Unit,
) {
    val scale = minOf(width / modules.width, height / modules.height)
    if (scale < 1) return
    val left = (width - modules.width * scale) / 2
    val top = (height - modules.height * scale) / 2
    // ZXing includes four quiet modules per side. Keep each arc outside both
    // spans of the symbol so even its corner modules have four modules of white.
    val margin = minOf(left, top) + 4 * scale
    background(minOf(minOf(width, height) * .08f, margin.toFloat()))
    for (y in 0 until modules.height) for (x in 0 until modules.width) {
        if (modules[x, y]) module(left + x * scale, top + y * scale, scale)
    }
}
