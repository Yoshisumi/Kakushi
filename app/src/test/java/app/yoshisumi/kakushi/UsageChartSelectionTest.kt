package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class UsageChartSelectionTest {
    @Test fun tapTogglesButHoldAndDragKeepSelection() {
        val gesture = UsageChartGesture(24, 240, 45f, 0f, 8f)
        assertTrue(gesture.move(51f, 1f, 10) { fail() })
        assertEquals(4, gesture.release(-1, false))
        assertEquals(-1, gesture.release(4, false))
        assertEquals(4, gesture.release(4, true))
        assertTrue(gesture.move(56f, 1f, 20) {})
        assertTrue(gesture.move(45f, 120f, 100) {})
        assertEquals(4, gesture.release(4, false))
    }

    @Test fun verticalScrollWinsBeforeHorizontalLock() {
        for (dx in listOf(0f, 8f, 10f)) {
            val gesture = UsageChartGesture(31, 217, 45f, 10f, 8f)
            assertFalse(gesture.move(45f + dx, 0f, 10) { fail() })
            assertFalse(gesture.dragging)
        }
    }

    @Test fun rapidScrubsClampAtEdgesAndLimitTicksWithoutSkippingSelection() {
        for (count in listOf(7, 24, 28, 29, 30, 31)) {
            val gesture = UsageChartGesture(count, 317, 0f, 0f, 4f)
            var ticks = 0
            fun move(x: Float, time: Long) {
                assertTrue(gesture.move(x, 0f, time) { ticks++ })
            }
            move(5f, 5)
            assertEquals(0, ticks)
            move(317f, 10)
            assertEquals(count - 1, gesture.bar)
            move(-20f, 20)
            assertEquals(0, gesture.bar)
            assertEquals(1, ticks)
            move(158.5f, 90)
            assertEquals(count / 2, gesture.bar)
            move(158.5f, 200)
            assertEquals(2, ticks)
        }
    }

    @Test fun accessibilityHasTotalAndEveryBar() {
        assertEquals(-1, usageProgressIndex(0f, 24))
        assertEquals(0, usageProgressIndex(1f, 24))
        assertEquals(23, usageProgressIndex(23.6f, 24))
        assertEquals(6, usageProgressIndex(31f, 7))
        assertEquals(-1, usageProgressIndex(Float.NaN, 7))
    }
}
