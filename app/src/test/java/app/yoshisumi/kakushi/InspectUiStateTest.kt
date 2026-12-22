package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Test

class InspectUiStateTest {
    @Test fun previousIgnoresStaleOffsetsAndPreservesFirstPage() {
        val middle = inspectPrevious(listOf(0, 12, 29), 29)
        assertEquals(listOf(0, 12), middle)
        assertEquals(middle, inspectPrevious(middle, 29))
        val first = inspectPrevious(middle, 12)
        assertEquals(listOf(0), first)
        assertEquals(first, inspectPrevious(first, 12))
        assertEquals(first, inspectPrevious(first, 0))
        assertEquals(first, inspectPrevious(emptyList(), 0))
    }

    @Test fun partialDelayUpdatesKeepOriginalOrderAndEarlierResults() {
        val initial = InspectSnapshot(List(19) { InspectNode("n$it", "test") })
        val partial = initial.updated((0..15).associate { "n$it" to 20 - it })
        val final = partial.updated(mapOf("n16" to 0, "n17" to 1))
        assertEquals(initial.nodes.map { it.name }, final.nodes.map { it.name })
        assertEquals(null, initial.nodes.first().ms)
        assertEquals(null, partial.nodes[17].ms)
        assertEquals(5, final.nodes[15].ms)
        val sorted = inspectSorted(final.nodes, "TEST", 2)
        assertEquals("n17", sorted.first().name)
        assertEquals(listOf("n16", "n18"), sorted.takeLast(2).map { it.name })
    }
}
