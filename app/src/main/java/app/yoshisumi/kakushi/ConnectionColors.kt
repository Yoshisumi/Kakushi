package app.yoshisumi.kakushi

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

private fun Color.contrastAgainst(background: Color): Float {
    val a = luminance() + .05f
    val b = background.luminance() + .05f
    return maxOf(a, b) / minOf(a, b)
}

internal fun Color.hasGraphicContrast(background: Color) = contrastAgainst(background) >= 3f

internal fun readableForeground(background: Color, preferred: Color): Color {
    if (preferred.contrastAgainst(background) >= 4.5f) return preferred
    val bg = background.luminance() + .05f
    return if (bg / .05f >= 1.05f / bg) Color.Black else Color.White
}

// Resolve against the actual animation frame. Dynamic palettes can cross from
// light to dark even when the system theme stays light.
internal fun ColorScheme.connectionColors(background: Color, connected: Boolean): ColorScheme {
    val content = readableForeground(background, if (connected) onPrimaryContainer else onSurface)
    val label = if (onSurfaceVariant.contrastAgainst(background) >= 4.5f) onSurfaceVariant else content
    val accent = if (primary.hasGraphicContrast(background)) primary else content
    // LiveTraffic reads these roles directly for its peaks and two traces.
    return copy(onSurface = content, onSurfaceVariant = label, onPrimaryContainer = content, primary = accent)
}
