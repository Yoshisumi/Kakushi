package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConnectionDetailsTest {
    private fun row(id: String, start: Long) = JSONObject().put("id", id).put("start", start)

    @Test fun aCloseWakesOnlyItsOwnPollAndDoesNotReplaceDetails() = runBlocking {
        val previous = ConnectionPoll()
        val current = ConnectionPoll()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { current.waitForUpdate() }
        previous.closed(JSONObject().put("error", "offline"))
        assertTrue(previous.closeFailed)
        assertFalse(current.closeFailed)
        previous.closed(JSONObject())
        assertTrue(waiting.isActive)
        val detail = requireNotNull(row("B", 8).connectionIdentity())
        current.closed(JSONObject())
        withTimeout(1_000) { waiting.join() }
        val updated = row("B", 8).put("up", 42)
        assertSame(updated, detail.find(listOf(updated)))
        current.closed(JSONObject().put("error", "failed"))
        assertTrue(current.closeFailed)
        current.closed(JSONObject())
        current.closed(JSONObject())
        assertFalse(current.closeFailed)
        withTimeout(1_000) { current.waitForUpdate() }
        val next = launch(start = CoroutineStart.UNDISPATCHED) { current.waitForUpdate() }
        assertTrue(next.isActive)
        next.cancelAndJoin()
    }

    @Test fun followsLiveRowAcrossReorderingButRejectsReuseAndAmbiguity() {
        val identity = requireNotNull(row("42", 10).connectionIdentity())
        val updated = row("42", 10).put("up", 256).put("chain", "DIRECT")
        val other = row("43", 10)
        assertSame(updated, identity.find(listOf(other, updated)))
        assertNull(identity.find(listOf(other)))
        assertNull(identity.find(listOf(row("42", 11))))
        assertNull(identity.find(listOf(updated, row("42", 10))))
        assertNull(identity.find(emptyList()))
    }

    @Test fun malformedIdentitiesCannotFollowAnotherConnection() {
        assertNull(row("", 10).connectionIdentity())
        assertNull(row("1", -1).connectionIdentity())
        assertNull(JSONObject().put("id", "1").connectionIdentity())
        assertNull(row("1", 10).put("start", "10").connectionIdentity())
    }

    @Test fun quickSearchPreservesLiteralTermsAndAllowsRefiningAcrossFields() {
        val process = connectionSearch("  Browser Helper\t")
        assertEquals("Browser Helper", process)
        val target = connectionSearch("[2001:db8::1]:443")
        assertEquals("[2001:db8::1]:443", target)
        val terms = SearchTerms("$process $target tcp")
        assertTrue(terms.matches(target, "browser helper", "TCP", "MATCH", "DIRECT"))
        assertFalse(terms.matches(target, process, "UDP", "MATCH", "DIRECT"))
        assertEquals("", connectionSearch(" \u0085\n"))
        assertEquals("", connectionSearch("[…]"))
        assertEquals("", connectionSearch("\t[…] "))
        assertEquals("DIRECT ← Pick", connectionSearch("DIRECT ← Pick"))
    }

    @Test fun quickSearchRespectsFieldLimitAndUnicodeBoundaries() {
        val prefix = "a".repeat(179)
        assertEquals(prefix, connectionSearch(prefix + "\uD840\uDC00"))
        assertEquals(prefix + "b", connectionSearch(prefix + "bc"))
    }

    @Test fun rebindRestoresOnlyTheSameSession() {
        val model = InspectBrowser()
        val dashboard = Dashboard()
        dashboard.servicePhase("running", 7L)
        val page = model.forSession(dashboard.overviewCache)
        page.query.value = "browser"
        page.byTraffic.value = true
        page.history.value = listOf(0, 80)
        page.snapshot.value = "order"
        page.before.intValue = 160
        dashboard.phase = "checking"
        dashboard.servicePhase("running", 7L)
        assertSame(page, model.forSession(dashboard.overviewCache))
        dashboard.servicePhase("running", 8L)
        val fresh = model.forSession(dashboard.overviewCache)
        assertEquals("", fresh.query.value)
        assertFalse(fresh.byTraffic.value)
        assertEquals(listOf(0), fresh.history.value)
        assertEquals("", fresh.snapshot.value)
        assertEquals(0, fresh.before.intValue)
    }
}
