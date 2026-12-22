package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectLogReadingTest {
    @Test fun readingFreezesDuringDragAndUntilSettledAtTop() {
        assertEquals(LogReading.Automatic, logReading(true, false, away = false, scrolling = true))
        assertEquals(LogReading.Automatic, logReading(true, false, away = true, scrolling = false))
        assertEquals(LogReading.Live, logReading(true, false, away = false, scrolling = false))
    }

    @Test fun manualPauseSurvivesScrollingToTop() {
        assertEquals(LogReading.Manual, logReading(true, true, away = true, scrolling = true))
        assertEquals(LogReading.Manual, logReading(true, true, away = false, scrolling = false))
    }

    @Test fun restoredPauseOrScrollNeverBlocksInitialData() {
        assertEquals(LogReading.Live, logReading(false, true, away = true, scrolling = false))
        assertEquals(LogReading.Live, logReading(false, false, away = true, scrolling = true))
    }

    @Test fun copiedPlaceholderMatchesFilteredExportWithoutRawArguments() {
        val logs = ConcordInspectLogs()
        logs.add(JSONObject().put("time", 123L).put("level", "warning").put("text", "unrecognized\nexample.invalid"))
        val row = logs.snapshot().getJSONArray("rows").getJSONObject(0)
        val line = InspectLine(row.getLong("time"), row.getString("level"), row.getString("text"))
        val snapshot = listOf(line, InspectLine(1, "info", "Concord […]"))
        val filtered = inspectFilter(snapshot, "warning", "concord")
        assertEquals(listOf(line), filtered)
        val copied = line.copyText()
        assertTrue(copied.matches(Regex("""\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.123 [+-]\d{4} \[warning] Concord \[…]""")))
        assertFalse(copied.contains("example.invalid"))
        assertEquals("$copied\n", inspectReport(filtered))
    }
}
