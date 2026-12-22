package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectTest {
    @Test fun wordsAreLiteralInAnyOrderAcrossDisplayedFields() {
        assertTrue(SearchTerms("   \t\u3000").isEmpty)
        assertTrue(SearchTerms("").matches("a"))
        assertTrue(SearchTerms("vless  JP\u3000东京").matches("JP-01 东京", "VLESS"))
        assertTrue(SearchTerms("browser   浏览").matches("浏览器", "app.example.Browser"))
        assertTrue(SearchTerms("[1] /test").matches("[1] Tokyo/test"))
        assertFalse(SearchTerms("vless jp 03").matches("JP-01", "vless"))
        assertFalse(SearchTerms("jp01").matches("jp", "01"))
        assertFalse(SearchTerms(".*").matches("a", "b", "c"))
    }

    @Test fun latencySortPreservesTiesAndPutsUnmeasuredLast() {
        val nodes = listOf(InspectNode("z"), InspectNode("B", "Direct", 3), InspectNode("a", "Proxy", 3),
            InspectNode("d", "Proxy", 0), InspectNode("C", "Direct", 1))
        assertEquals(listOf("C", "B", "a", "z", "d"), inspectSorted(nodes, "", 2).map { it.name })
        assertEquals(listOf("B", "C"), inspectSorted(nodes, " DIRECT ", 1).map { it.name })
        assertEquals(nodes, inspectSorted(nodes, "", 0))
    }

    @Test fun reportExportsOnlyVisibleLinesInChronologicalOrder() {
        val lines = listOf(InspectLine(4, "info", "DNS last"), InspectLine(3, "debug", "DNS debug"),
            InspectLine(2, "info", "TCP hidden"), InspectLine(1, "info", "DNS first"))
        val visible = inspectFilter(lines, "info", "dns")
        assertEquals(2, visible.size)
        assertEquals(listOf(lines.first()), inspectFilter(lines, "", "LAST dns info"))
        assertTrue(inspectFilter(lines, "debug", "DNS info").isEmpty())
        val report = inspectReport(visible)
        assertFalse(report.contains("debug"))
        assertFalse(report.contains("hidden"))
        assertTrue(report.indexOf("first") in 0 until report.indexOf("last"))
    }
}
