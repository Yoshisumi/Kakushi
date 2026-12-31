package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Test

class NodeLayoutTest {
    @Test fun liveResizeUsesTheLatestScrollFromThePreviouslyCommittedGrid() {
        val viewport = NodeViewport()
        val single = NodeGrid(1, false, false)
        val double = NodeGrid(2, true, false)
        var index = 1
        viewport.commit("tokyo") { single.bookmark(index, 19) }
        index = 38 // node 37 becomes the second cell, so its old row key disappears.
        val saved = checkNotNull(viewport.bookmark())
        assertEquals(37, saved.nodeIndex)
        assertEquals(19, saved.offset)
        assertEquals(20, double.restoreIndex(saved, 80))
        viewport.commit("tokyo") { double.bookmark(20, 19) }
        assertEquals(37, single.restoreIndex(checkNotNull(viewport.bookmark()), 80))
    }

    @Test fun bookmarkTracksTheFirstNodeAcrossColumnsTitleAndStatusChanges() {
        val full = NodeGrid(1, largeTitle = true, status = true)
        val compact = NodeGrid(2, largeTitle = false, status = false)
        val saved = full.bookmark(14, 17)
        assertEquals(11, saved.nodeIndex)
        assertEquals(17, saved.offset)
        assertEquals(6, compact.restoreIndex(saved, 30))
        assertEquals(13, full.restoreIndex(compact.bookmark(6, 17), 30))
        assertEquals(3, compact.restoreIndex(saved, 5))
        assertEquals(0, compact.restoreIndex(saved, 0))
    }

    @Test fun toolbarAndStatusAreNeverRestoredAsNodes() {
        val large = NodeGrid(1, true, true)
        val small = NodeGrid(2, false, false)
        assertEquals(0, large.restoreIndex(small.bookmark(0, 0), 50))
        assertEquals(0, small.restoreIndex(large.bookmark(1, 0), 50))
        assertEquals(0, small.restoreIndex(large.bookmark(2, 0), 50))
        assertEquals(1, NodeGrid(2, false, true).restoreIndex(large.bookmark(2, 0), 50))
    }

    @Test fun fullRowsStaySingleColumn() {
        assertEquals(608f, nodeCellWidth(608f, 1), .001f)
    }

    @Test fun localAndRemoteLatencyNeverConsumeTheNameColumnAtLargeScale() {
        assertEquals(false, stackNodeActions(320f, 1, 1f))
        assertEquals(true, stackNodeActions(319f, 1, 1f))
        assertEquals(true, stackNodeActions(392f, 1, 1.6f))
        assertEquals(false, stackNodeActions(528f, 1, 2f))
        assertEquals(true, stackNodeActions(600f, 2, 1f))
    }

    @Test fun explicitColumnsFitPhoneWidthsWithoutChangingTheGutters() {
        for (width in listOf(176f, 280f, 312f, 360f, 390f, 608f)) for (columns in 1..3) {
            val cell = nodeCellWidth(width, columns)
            assertEquals(width, cell * columns + (columns - 1) * 6, .001f)
            assertEquals(true, cell >= 48f)
        }
    }

    @Test fun fullSpanHeaderAndNodeIdentitySurviveAllColumnTransitions() {
        for (from in 1..3) for (to in 1..3) for (large in listOf(false, true)) for (status in listOf(false, true)) {
            val first = NodeGrid(from, large, status)
            val next = NodeGrid(to, large, status)
            for (header in 0 until first.firstRow)
                assertEquals(header, next.restoreItem(first.itemBookmark(header, 10), 40))
            for (node in 0 until 40) {
                val saved = first.itemBookmark(first.firstRow + node, 8)
                val index = next.restoreItem(saved, 40)
                assertEquals(nodeListIndex(node, to, large, status), index)
                assertEquals(node / to * to, index - next.firstRow)
            }
        }
    }

    @Test fun rowsIncludeAnUnpairedLastNode() {
        assertEquals(0, nodeRowCount(0, 2))
        assertEquals(1, nodeRowCount(1, 2))
        assertEquals(2, nodeRowCount(4, 2))
        assertEquals(3, nodeRowCount(5, 2))
        assertEquals(5, nodeRowCount(5, 1))
    }
}
