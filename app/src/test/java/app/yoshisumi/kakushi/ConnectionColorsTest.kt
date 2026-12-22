package app.yoshisumi.kakushi

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionColorsTest {
    // A light system palette can still supply a dark primary container.
    private val dynamic = lightColorScheme(
        surfaceContainer = Color(0xFFFBFBFB), onSurface = Color(0xFF171717),
        onSurfaceVariant = Color(0xFF494949), primary = Color(0xFF171717),
        primaryContainer = Color(0xFF363636), onPrimaryContainer = Color.White,
    )

    @Test fun switchMarksUseTheThumbInsteadOfTheTrackOrPageAsBackground() {
        val thumb = Color(0xFF1D1D1D)
        assertEquals(Color.White, readableForeground(thumb, Color.Black))
        for (background in listOf(thumb, Color.White, Color(0xFF999999), Color(0xFF00382D))) {
            for (icon in listOf(Color.Black, Color.White, Color(0xFF414141))) {
                checkContrast(background, readableForeground(background, icon), 4.5f)
            }
        }
    }

    @Test fun darkContainerInLightThemeUsesItsOwnInkForTextAndBothTraces() {
        val card = dynamic.connectionColors(dynamic.primaryContainer, connected = true)
        assertEquals(Color.White, card.onSurface)
        assertEquals(Color.White, card.onSurfaceVariant)
        assertEquals(Color.White, card.onPrimaryContainer)
        assertEquals(Color.White, card.primary)
        val idle = dynamic.connectionColors(dynamic.surfaceContainer, connected = false)
        assertEquals(dynamic.onSurface, idle.onSurface)
        assertEquals(dynamic.onSurfaceVariant, idle.onSurfaceVariant)
        assertEquals(dynamic.primary, idle.primary)
    }

    @Test fun textPeaksTracesAndProgressKeepContrastThroughStateAndThemeChanges() {
        val palettes = listOf(
            dynamic, lightColorScheme(), darkColorScheme(),
            dynamic.copy(primaryContainer = Color(0xFFE4E4E4), onPrimaryContainer = dynamic.onSurface),
            darkColorScheme(surfaceContainer = Color(0xFF202020), primaryContainer = Color(0xFF363636),
                onSurface = Color.White, onSurfaceVariant = Color(0xFFC3C3C3),
                primary = Color.White, onPrimaryContainer = Color.White),
            darkColorScheme(primaryContainer = Color(0xFFFFE0AE), onPrimaryContainer = Color(0xFF331C00)),
        )
        for (scheme in palettes) for (connected in listOf(false, true)) {
            val target = if (connected) scheme.primaryContainer else scheme.surfaceContainer
            for (start in listOf(scheme.surfaceContainer, scheme.primaryContainer, Color.White, Color.Black)) {
                for (frame in 0..100) {
                    val background = lerp(start, target, frame / 100f)
                    val card = scheme.connectionColors(background, connected)
                    checkContrast(background, card.onSurface, 4.5f)
                    checkContrast(background, card.onSurfaceVariant, 4.5f)
                    checkContrast(background, card.onPrimaryContainer, 3f)
                    checkContrast(background, card.primary, 3f)
                }
            }
        }
    }

    private fun checkContrast(background: Color, ink: Color, minimum: Float) {
        val a = background.luminance() + .05f
        val b = ink.luminance() + .05f
        assertEquals(1f, ink.alpha, 0f)
        assertTrue("$ink on $background", maxOf(a, b) / minOf(a, b) >= minimum)
    }
}
