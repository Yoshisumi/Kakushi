package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class WidgetTrendTest {
    @Test fun keepsOnlyTheLatest36RealSamples() {
        var trend = WidgetTrend.Empty
        for (i in 0L..80L) trend = trend.append(i * 1_000, i)
        assertEquals((45L..80L).toList(), trend.points.map { it.value })
        assertEquals(45_000L, trend.points.first().time)
        assertTrue(WidgetTrend.Empty.points.isEmpty())
    }

    @Test fun missingOrInvalidValuesBreakTheLineButZerosAreReal() {
        val history = WidgetTrend.Empty.append(0, Long.MAX_VALUE).append(1_010, 0)
        assertEquals(listOf(Long.MAX_VALUE, 0L), history.points.map { it.value })
        for (bad in listOf(null, -1L, Long.MIN_VALUE)) {
            val cleared = history.append(2_020, bad)
            assertTrue(cleared.points.isEmpty())
            assertEquals(listOf(WidgetTrend.Point(3_020, 0)), cleared.append(3_020, 0).points)
        }
    }

    @Test fun missedSlotRestartsHistoryAndOlderSamplesAreIgnored() {
        val first = WidgetTrend.Empty.append(50, 2)
        assertSame(first, first.append(50, 9))
        assertSame(WidgetTrend.Empty, first.append(50, null))
        assertSame(first, first.append(49, null))
        assertTrue(first.isFresh(2_049))
        assertFalse(first.isFresh(2_050))
        assertEquals(listOf(WidgetTrend.Point(2_050, 5)), first.append(2_050, 5).points)
        assertEquals(2, first.append(1_100, 2).points.size)
    }
}
