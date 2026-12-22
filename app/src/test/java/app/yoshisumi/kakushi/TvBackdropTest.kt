package app.yoshisumi.kakushi

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvBackdropTest {
    @Test fun restartBlurOnlyCoversTheReservedBottomRows() {
        for (density in listOf(1f, 1.68f, 2.625f, 4f)) {
            for (button in listOf(54f, 76f, 108f)) for (bottom in listOf(8f, 27f)) {
                val height = 430f * density
                val fade = TV_RESTART_FADE.value * density
                val tail = (button + bottom) * density + fade
                val band = TvRestartBand(height, tail, fade)
                assertEquals(height - tail, band.top + band.clear, .01f)
                assertEquals(height - (button + bottom) * density, band.top + band.strong, .01f)
                assertTrue(band.clear < band.middle && band.middle < band.strong)
                assertTrue(band.strip <= tail + fade + .01f)
                val bounds = TvFocusBounds(tail)
                val row = 54f * density
                val delta = bounds.calculateScrollDistance(height - row, row, height)
                assertEquals(band.top + band.clear, height - delta, .01f)
            }
        }
    }

    @Test fun restartBlurClampsItsSamplingAreaWhenTheViewportShrinks() {
        for (height in listOf(1f, 18f, 80f, 120f, 2160f)) {
            val band = TvRestartBand(height, 86f, 24f)
            assertTrue(band.top >= 0f && band.clear >= 0f)
            assertTrue(band.clear < band.middle && band.middle < band.strong)
            assertTrue(band.strong <= band.strip)
            assertEquals(height, band.top + band.strip, .001f)
        }
    }

    @Test fun blurTransitionsFollowTheDrawerInScreenCoordinates() {
        for (width in listOf(360f, 960f, 1365f, 1920f, 3840f)) {
            for (fraction in listOf(.16f, .3f, .52f, .8f)) {
                val plan = TvBlurPlan(width, width * .5625f, width * fraction)
                assertEquals(fraction, plan.edge / plan.light.width, .0001f)
                assertTrue(plan.edge < plan.middle && plan.middle < plan.clear)
                assertTrue(plan.clear < plan.light.width)
                val exposed = plan.light.width - plan.edge
                assertTrue(plan.light.width - plan.clear >= exposed * .1f)
            }
        }
    }

    @Test fun masksAndBlurLayersStaySmallAt4kAndAbove() {
        for (multiple in listOf(1, 2, 4)) {
            val plan = TvBlurPlan(1920f * multiple, 1080f * multiple, 540f * multiple)
            assertEquals(IntSize(640, 360), plan.light)
            assertEquals(IntSize(213, 120), plan.strong)
        }
    }

    @Test fun resizingPastTheDrawerKeepsValidTexturesAndMaskIntervals() {
        for (width in listOf(1f, 2f, 120f, 320f)) for (height in listOf(1f, 720f, 2160f)) {
            val plan = TvBlurPlan(width, height, 320f)
            for (size in listOf(plan.light, plan.strong)) {
                assertTrue(size.width in 1..640 && size.height in 1..640)
            }
            assertTrue(plan.edge >= 0f && plan.edge < plan.middle)
            assertTrue(plan.middle < plan.clear && plan.clear < plan.light.width)
        }
    }
}
