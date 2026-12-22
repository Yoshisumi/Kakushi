package app.yoshisumi.kakushi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class NodeFiltersTest {
    @Test fun manualStopKeepsTheProbeBusyUntilCompletedBatchesArePublished() = runBlocking {
        withTimeout(3000) {
            val started = CompletableDeferred<Unit>()
            val publishing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val cleared = CompletableDeferred<Unit>()
            var snapshot = InspectSnapshot(nodes)
            val job = nodeProbeJob({ true }, {
                publishing.complete(Unit)
                release.await()
                snapshot = snapshot.updated(mapOf("Tokyo B" to 8))
            }, { cleared.complete(Unit) }) {
                started.complete(Unit)
                awaitCancellation()
            }
            job.start()
            started.await()
            job.cancel()
            publishing.await()
            assertEquals(false, cleared.isCompleted)
            release.complete(Unit)
            cleared.await()
            assertEquals(8, snapshot.nodes[1].ms)
        }
    }

    @Test fun leavingBeforeProbeStartsDiscardsItsCleanup() = runBlocking {
        var current = true
        val job = nodeProbeJob({ current }, { error("stale publish") }, { error("stale clear") }) {
            error("cancelled before start")
        }
        current = false
        job.cancel()
        job.join()
    }

    @Test fun leavingDuringPublicationCannotClearTheNextProbe() = runBlocking {
        var current = true
        val job = nodeProbeJob({ current }, { current = false }, { error("cleared a newer probe") }) {}
        job.start()
        job.join()
        kotlinx.coroutines.yield()
        assertEquals(false, current)
    }

    @Test fun filteringAndIndexingStopBeforeTraversingTheWholeList() {
        for (query in listOf("tokyo", "")) {
            var reads = 0
            val source = object : AbstractList<InspectNode>() {
                override val size = 10000
                override fun get(index: Int) = nodes[index % nodes.size].also { reads++ }
            }
            assertThrows(CancellationException::class.java) {
                NodeRows(source, SearchTerms(query), NodeOrder.Original, true) {
                    if (reads >= 100) throw CancellationException()
                }
            }
            assertEquals(true, reads in 100..512)
        }
    }

    private val nodes = listOf(
        InspectNode("Tokyo Z", "Trojan", 0),
        InspectNode("Tokyo B", "Trojan", 40),
        InspectNode("Osaka", "Trojan", 5),
        InspectNode("Tokyo A", "Trojan", 40),
        InspectNode("Tokyo C", "Trojan"),
        InspectNode("Tokyo D", "Vmess", 1),
    )

    @Test fun onlyNonemptyEditsDebounceAndReenteringTheSameTextExpiresOldRows() {
        val source = InspectSnapshot(nodes)
        val initial = NodeSearch("Tokyo", initial = true)
        val shown = NodeFilter(source, initial, NodeOrder.Delay, true)
        val edited = NodeSearch("Tokyo")
        assertEquals(0L, initial.debounceMillis)
        assertEquals(0L, NodeSearch("").debounceMillis)
        assertEquals(0L, NodeSearch("  ").debounceMillis)
        assertEquals(true, edited.debounceMillis in 120L..150L)
        assertEquals(false, shown.canSelect(source, edited, shown.order, shown.hideFailed))
    }

    @Test fun onlyDelayUpdatesCanReuseTheVisibleSelectionWhileFiltering() {
        val initial = InspectSnapshot(nodes)
        val shown = NodeFilter(initial, NodeSearch("Tokyo Trojan"), NodeOrder.Delay, true)
        val updated = initial.updated(mapOf("Tokyo B" to 0)).updated(mapOf("Tokyo A" to 1))
        val pending = NodeFilter(updated, shown.search, shown.order, shown.hideFailed)
        assertSame(shown.search, pending.search)
        fun first(filter: NodeFilter) = NodeRows(filter.source.nodes, filter.search.terms,
            filter.order, filter.hideFailed).selection(null).visible.first().name
        assertEquals(false, shown === pending)
        assertEquals("Tokyo B", first(shown))
        assertEquals("Tokyo A", first(pending))
        fun accepts(snapshot: InspectSnapshot, search: NodeSearch = shown.search, order: NodeOrder = NodeOrder.Delay,
                    hide: Boolean = true) = shown.canSelect(snapshot, search, order, hide)
        assertEquals(true, accepts(initial))
        assertEquals(true, accepts(updated))
        assertEquals(false, accepts(InspectSnapshot(nodes)))
        assertEquals(false, accepts(InspectSnapshot(nodes.drop(2))))
        assertEquals(false, accepts(updated, search = NodeSearch("Osaka")))
        assertEquals(false, accepts(updated, order = NodeOrder.Name))
        assertEquals(false, accepts(updated, hide = false))
    }

    @Test fun hiddenMatchesStayInTheRetestBatch() {
        val sorted = NodeRows(nodes, SearchTerms(" tROj  TOKYO "), NodeOrder.Delay, true)
        val rows = sorted.selection("Tokyo C")
        assertEquals(listOf(nodes[1], nodes[3], nodes[0], nodes[4]), sorted.targets)
        assertEquals(listOf(nodes[1], nodes[3], nodes[4]), rows.visible)
        assertEquals(2, rows.selectedIndex)
        assertEquals(3, nodeListIndex(rows.selectedIndex, 2, false, false))
        assertEquals(3, nodeListIndex(rows.selectedIndex, 1, false, false))
    }

    @Test fun selectedFailedNodeSurvivesFilteringButNotAnUnmatchedQuery() {
        val rows = NodeRows(nodes, SearchTerms("Tokyo"), NodeOrder.Name, true).selection("Tokyo Z")
        assertEquals(4, rows.selectedIndex)
        assertEquals(nodes.first(), rows.visible.last())
        val missed = NodeRows(nodes, SearchTerms("Osaka"), NodeOrder.Name, true).selection("Tokyo Z")
        assertNull(nodeListIndex(missed.selectedIndex, 1, true, true))
    }

    @Test fun allFailedFallsBackToTheSearchMatches() {
        val rows = NodeRows(listOf(nodes.first(), nodes[1].copy(ms = 0)), SearchTerms(""), NodeOrder.Original, true)
        assertSame(rows.targets, rows.selection(null).visible)
        assertSame(rows.targets, rows.selection("absent").visible)
        assertEquals(listOf(rows.targets.last()), rows.selection("Tokyo B").visible)
        assertEquals(0, rows.selection("Tokyo B").selectedIndex)
        assertSame(nodes, NodeRows(nodes, SearchTerms(""), NodeOrder.Original, false).selection(null).visible)
    }

    @Test fun changingSelectionReusesSortedRowsAndReinsertsOnlyTheSelectedFailure() {
        val rows = NodeRows(nodes, SearchTerms("Tokyo"), NodeOrder.Delay, true)
        val a = rows.selection("Tokyo A")
        val b = rows.selection("Tokyo B")
        assertSame(a.visible, b.visible)
        assertEquals(2, a.selectedIndex)
        assertEquals(1, b.selectedIndex)
        val failed = rows.selection("Tokyo Z")
        assertEquals(3, failed.selectedIndex)
        assertEquals(rows.targets, failed.visible)
        assertSame(a.visible, rows.selection("Tokyo A").visible)
        assertEquals(-1, rows.selection("Osaka").selectedIndex)
    }

    @Test fun keepGroupsAndBuiltInPoliciesFromBothCores() {
        val keep = listOf("Selector", "Relay", "URLTest", "Smart", "LoadBalance", "Fallback",
            "Reject", "RejectDrop", "Pass", "PassRule", "Compatible", "Rematch", "Dns")
            .map { InspectNode(it, it, 0) }
        val rows = NodeRows(keep + InspectNode("leaf", "GostRelay", 0),
            SearchTerms(""), NodeOrder.Original, true).selection(null)
        assertEquals(keep, rows.visible)
    }

    @Test fun listHeadersAndBothColumnsUseTheCurrentLayout() {
        assertEquals(1, nodeListIndex(0, 1, false, false))
        assertEquals(2, nodeListIndex(1, 2, true, false))
        assertEquals(4, nodeListIndex(3, 2, false, true))
        assertEquals(5, nodeListIndex(3, 2, true, true))
        assertEquals(6, nodeListIndex(5, 3, true, true))
        assertEquals(6, nodeListIndex(3, 1, true, true))
    }

    @Test fun persistentOrderUsesStableStringsAndDefaultsToOriginal() {
        assertEquals(listOf("original", "name", "delay"), NodeOrder.entries.map { it.value })
        NodeOrder.entries.forEach { assertEquals(it, NodeOrder.from(it.value)) }
        assertEquals(NodeOrder.Original, NodeOrder.from(null))
        assertEquals(NodeOrder.Original, NodeOrder.from("2"))
    }
}
