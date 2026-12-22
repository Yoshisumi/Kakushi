package app.yoshisumi.kakushi

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class DialogBoundsTest {
    @Test fun normalPhoneKeepsItsExistingWidthAndHeight() {
        val window = IntSize(706, 1568)
        val original = Constraints(maxWidth = 538, maxHeight = 1120)
        for (density in listOf(1.75f, 2f, 2.625f, 3f)) with(Density(density)) {
            val result = dialogLimits(window, WindowInsets(0, 64, 0, 48), LayoutDirection.Ltr, original)
            assertEquals(original, result)
            assertEquals(84, (window.width - result.maxWidth) / 2)
        }
    }

    @Test fun overwideWindowsLeaveRoomWithoutCompoundingExistingGutters() {
        for (density in listOf(1f, 1.75f, 2.625f, 3.5f)) with(Density(density)) {
            for (width in listOf(176, 240, 280, 320, 360, 390, 412, 600, 840, 1200)) {
                val px = width.dp.roundToPx()
                val window = IntSize(px, 800.dp.roundToPx())
                val safe = WindowInsets(0, 0, 0, 0)
                for (native in listOf(px, px - 2, px * 76 / 100)) {
                    val offered = Constraints(maxWidth = native, maxHeight = window.height)
                    val limit = dialogLimits(window, safe, LayoutDirection.Ltr, offered)
                    assertTrue(limit.maxWidth <= native)
                    assertTrue(limit.maxWidth >= minOf(native, (width.dp * .84f).roundToPx() - 1))
                    if (native == px) {
                        val gap = (px - limit.maxWidth) / 2
                        assertTrue(gap >= minOf(32.dp, width.dp * .05f).roundToPx() - 1)
                        if (width >= 320) assertTrue(limit.maxWidth >= 280.dp.roundToPx() - 1)
                    }
                    assertEquals(limit, dialogLimits(window, safe, LayoutDirection.Ltr, limit))
                }
            }
        }
    }

    @Test fun cutoutAndKeyboardAreAccountedForOnlyOnce() = with(Density(1f)) {
        val window = IntSize(420, 360)
        val safe = WindowInsets(44, 24, 16, 244)
        val full = Constraints(maxWidth = 420, maxHeight = 360)
        val result = dialogLimits(window, safe, LayoutDirection.Ltr, full)
        assertTrue(result.maxWidth in 296..312)
        assertTrue(result.maxHeight in 80..90)
        val resized = Constraints(maxWidth = 280, maxHeight = 76)
        assertEquals(resized, dialogLimits(window, safe, LayoutDirection.Rtl, resized))
        assertEquals(full, dialogLimits(IntSize.Zero, safe, LayoutDirection.Ltr, full))
    }

    @Test fun compactScrollableContentAlwaysGetsAFiniteViewport() {
        for (scale in listOf(.85f, 1f, 1.5f, 2f)) for (height in 48..680 step 4) {
            val layout = DialogLayout(200.dp, height.dp, scale)
            assertTrue(layout.wholeScroll)
            assertTrue(layout.bodyHeight.value.isFinite())
            assertTrue(layout.bodyHeight >= 48.dp * maxOf(1f, scale))
        }
    }
}
