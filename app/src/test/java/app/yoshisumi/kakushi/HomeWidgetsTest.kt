package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeWidgetsTest {
    private suspend fun OverviewWidgetCache.sample(
        now: Long, selected: List<HomeMetric> = emptyList(), inspect: suspend () -> JSONObject,
    ) = sample(selected, { now }, inspect)

    private suspend fun OverviewWidgetCache.sample(
        selected: List<HomeMetric>, clock: () -> Long, inspect: suspend () -> JSONObject,
    ) = whileVisible({ selected }) { sample(clock, inspect) }

    private fun TodayWidget.received(id: Int, status: JSONObject) = received(id, status.put("todayAt", 0L), 0L)

    @Test fun dashboardBinderBudgetDoesNotShortenDiagnosticsOrManualTests() {
        val summary = JSONObject().put("summary", true)
        assertEquals(2000L, inspectionTimeout("inspectOverview", summary))
        assertEquals(65_000L, inspectionTimeout("inspectOverview", JSONObject()))
        assertEquals(65_000L, inspectionTimeout("inspectDelay", summary))
        assertEquals(65_000L, inspectionTimeout("inspectUpdate", JSONObject()))
    }

    @Test fun twoWindowsCanAlternateTheWinningSlotWithoutErasingEachOthersHistory() = runBlocking {
        val cache = OverviewWidgetCache()
        val memory = listOf(HomeMetric.Memory)
        val connections = listOf(HomeMetric.Connections)
        var visible = memory
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.whileVisible({ visible }) { awaitCancellation() }
        }
        val other = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.whileVisible({ connections }) { awaitCancellation() }
        }
        fun reply(value: Int) = JSONObject().put("rss", value).put("connections", value * 10)
        for (tick in 0..3) {
            val now = tick * 1000L
            val winning = if (tick % 2 == 0) memory else connections
            assertEquals(0L, cache.sample(now, winning) { reply(tick) })
            assertEquals(1000L, cache.sample(now, connections) { error("duplicate") })
        }
        assertEquals(listOf(0L, 1L, 2L, 3L), cache.snapshot!!.memory.points.map { it.value })
        assertEquals(listOf(0L, 10L, 20L, 30L), cache.snapshot!!.connections.points.map { it.value })
        val slow = CompletableDeferred<JSONObject>()
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.sample({ 4000L }) { slow.await() }
        }
        visible = listOf(HomeMetric.Uptime)
        other.cancelAndJoin()
        slow.complete(reply(4))
        request.join()
        assertTrue(cache.snapshot!!.connections.points.isEmpty())
        assertTrue(cache.snapshot!!.memory.points.isEmpty())
        visible = memory
        cache.sample({ 5000L }) { reply(5) }
        assertEquals(5L, cache.snapshot!!.memory.points.single().value)
        first.cancelAndJoin()
        cache.sample(6000L, connections) { reply(6) }
        assertTrue(cache.snapshot!!.memory.points.isEmpty())
        assertEquals(60L, cache.snapshot!!.connections.points.single().value)
    }

    @Test fun visibleSnapshotExpiresWhileTheNextRequestIsStillSuspended() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = listOf(HomeMetric.Memory, HomeMetric.Connections)
        var now = 0L
        fun reply(value: Int) = JSONObject().put("rss", value).put("connections", value).put("uptime", value)
        cache.sample(now, selected) { reply(1) }
        now = 1000
        cache.sample(selected, { now }) { now = 1700; reply(2) }
        val previous = checkNotNull(cache.snapshot)
        assertEquals(listOf(0L, 1700L), previous.memory.points.map { it.time })
        val wake = CompletableDeferred<Unit>()
        val timer = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.expire(previous, { now }) { wait ->
                assertEquals(2000L, wait)
                wake.await()
            }
        }
        now = 2000
        val result = CompletableDeferred<JSONObject>()
        val slow = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.sample(selected, { now }) { result.await() }
        }
        now = 3699
        assertEquals(2L, cache.current(now)?.response?.homeValue(HomeMetric.Uptime))
        now++
        wake.complete(Unit)
        timer.join()
        assertTrue(slow.isActive)
        assertNull(cache.snapshot)
        now = 4600
        result.complete(reply(3))
        slow.join()
        val fresh = checkNotNull(cache.snapshot)
        assertEquals(listOf(WidgetTrend.Point(now, 3)), fresh.memory.points)
        assertEquals(fresh.memory.points, fresh.connections.points)
    }

    @Test fun overlappingSlowWindowsPublishEachCompletedSlotInOrder() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = listOf(HomeMetric.Memory)
        var now = 0L
        val replies = List(5) { CompletableDeferred<JSONObject>() }
        val pending = mutableListOf<Job>()
        for (tick in replies.indices) {
            now = tick * 1000L
            pending += launch(start = CoroutineStart.UNDISPATCHED) {
                cache.sample(selected, { now }) { replies[tick].await() }
            }
            if (tick == 0) continue
            now += 200L // Each request completes 1.2 s after it was sent.
            replies[tick - 1].complete(JSONObject().put("rss", tick))
            pending[tick - 1].join()
            assertEquals((1L..tick.toLong()).toList(), cache.current(now)?.memory?.points?.map { it.value })
        }
        pending.last().cancelAndJoin()
    }

    @Test fun resumeChecksAgeEvenWhileAnotherWindowOwnsTheSlot() = runBlocking {
        val cache = OverviewWidgetCache()
        cache.sample(0) { JSONObject().put("uptime", 10) }
        val old = checkNotNull(cache.snapshot)
        val paused = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.expire(old, { 600L }) { assertEquals(1400L, it); awaitCancellation() }
        }
        paused.cancelAndJoin()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.sample(1800) { awaitCancellation() }
        }
        assertNull(cache.current(2000))
        assertEquals(800L, cache.sample(2000) { error("duplicate") })
        assertNull(cache.snapshot)
        pending.cancelAndJoin()
        cache.sample(2800) { JSONObject().put("uptime", 20) }
        cache.expire(old, { 2801L }) { error("already expired") }
        assertEquals(20L, cache.snapshot?.response?.homeValue(HomeMetric.Uptime))
        cache.sample(3800) { JSONObject() }
        assertNull(cache.snapshot)
    }

    @Test fun lateReplyCannotJoinExpiredHistoryEvenIfTheTimerHasNotRun() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = listOf(HomeMetric.Memory)
        cache.sample(0, selected) { JSONObject().put("rss", 1) }
        val old = checkNotNull(cache.snapshot)
        var now = 1000L
        cache.expire(old, { now }) { remaining ->
            assertEquals(1000L, remaining)
            cache.sample(selected, { now }) {
                now = 2000L
                JSONObject().put("rss", 2)
            }
        }
        assertEquals(listOf(WidgetTrend.Point(2000, 2)), cache.snapshot?.memory?.points)
        assertEquals(0L, cache.sample(now, selected) { JSONObject().put("error", "timeout") })
        assertNull(cache.snapshot)
    }

    @Test fun trendsShareTheWinningSlotAndHandleMissingFieldsIndependently() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = listOf(HomeMetric.Memory, HomeMetric.Connections)
        val reply = CompletableDeferred<JSONObject>()
        val slow = launch(start = CoroutineStart.UNDISPATCHED) { cache.sample(0, selected) { reply.await() } }
        cache.sample(1000, selected) { JSONObject("""{"rss":100,"connections":0}""") }
        reply.complete(JSONObject().put("error", "late"))
        slow.join()
        assertEquals(1L, cache.sample(1999, selected) { error("duplicate") })
        cache.sample(2000, selected) { JSONObject("""{"rss":101,"connections":-1}""") }
        assertEquals(listOf(100L, 101L), cache.snapshot!!.memory.points.map { it.value })
        assertTrue(cache.snapshot!!.connections.points.isEmpty())
        cache.sample(3000, listOf(HomeMetric.Connections)) { JSONObject("""{"rss":102,"connections":2}""") }
        assertTrue(cache.snapshot!!.memory.points.isEmpty())
        assertEquals(2L, cache.snapshot!!.connections.points.single().value)
        cache.sample(4000, selected) { JSONObject().put("error", "offline") }
        assertNull(cache.snapshot)
    }

    @Test fun recreatedItemsShareOneBudgetAndSnapshotPerSession() = runBlocking {
        val state = Dashboard()
        state.servicePhase("running", 42)
        val session = state.overviewCache
        val first = JSONObject().put("uptime", 1000)
        assertEquals(0L, session.sample(100) { first })
        state.phase = "checking" // activity rebind, not a different service
        state.servicePhase("running", 42)
        assertEquals(999L, state.overviewCache.sample(101) { error("recreated item") })
        assertEquals(1L, session.sample(1099) { error("too soon") })
        assertEquals(1000L, session.snapshot?.response?.homeValue(HomeMetric.Uptime))
        assertEquals(0L, session.sample(1100) { JSONObject().put("error", "offline") })
        assertNull(session.snapshot)

        state.phase = "checking"
        state.servicePhase("running", 43)
        val next = state.overviewCache
        assertNull(next.snapshot)
        assertEquals(0L, next.sample(1101) { JSONObject().put("uptime", 0) })
        assertEquals(0L, next.snapshot?.response?.homeValue(HomeMetric.Uptime))
    }

    @Test fun aLostBindingHidesTheOldSessionTotalsImmediately() {
        val state = Dashboard()
        state.servicePhase("running", 42)
        state.up = 80
        state.down = 90
        state.upTotal = 500
        state.downTotal = 600
        state.groups = listOf(Group("Primary", "A"))
        state.groupsLoaded = true
        state.phase = "checking"
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(state.up, state.down, state.upTotal, state.downTotal))
        assertTrue(state.groups.isEmpty() && !state.groupsLoaded)
    }

    @Test fun disposingAnInFlightItemDoesNotRefundItsRequest() = runBlocking {
        val session = OverviewWidgetCache()
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            session.sample(100) { awaitCancellation() }
        }
        request.cancelAndJoin()
        assertNull(session.snapshot)
        assertEquals(900L, session.sample(200) { error("duplicate request") })
    }

    @Test fun olderWindowCannotOverwriteANewerSampleAfterBinderDelay() = runBlocking {
        for (old in listOf(JSONObject().put("connections", 1), JSONObject().put("error", "timeout"))) {
            val cache = OverviewWidgetCache()
            val reply = CompletableDeferred<JSONObject>()
            val slow = launch(start = CoroutineStart.UNDISPATCHED) { cache.sample(100) { reply.await() } }
            assertEquals(1L, cache.sample(1099) { error("early duplicate") })
            assertEquals(0L, cache.sample(1100) { JSONObject().put("connections", 2) })
            reply.complete(old)
            slow.join()
            assertEquals(2L, cache.snapshot?.response?.homeValue(HomeMetric.Connections))
            assertEquals(999L, cache.sample(1101) { error("lost reservation") })
        }
    }

    @Test fun defaultsAndUnknownIdsNeverEnableNewCards() {
        assertTrue(HomeMetric.decode("").isEmpty())
        assertTrue(HomeMetric.decode("legacy,,unknown").isEmpty())
        assertEquals(listOf(HomeMetric.Memory, HomeMetric.Today, HomeMetric.Uptime),
            HomeMetric.decode("rss,legacy,today,rss,uptime,"))
    }

    @Test fun movesOnlySelectedCardsAndPreservesTheOriginal() {
        val cards = HomeMetric.decode("connections,uptime,today")
        val moved = cards.moved(HomeMetric.Uptime, 1)
        assertEquals(HomeMetric.decode("connections,today,uptime"), moved)
        assertEquals(cards, moved.moved(HomeMetric.Uptime, -1))
        assertEquals(cards, cards.moved(HomeMetric.Connections, -1))
        assertEquals(cards, cards.moved(HomeMetric.Today, 1))
        assertEquals(cards, cards.moved(HomeMetric.Memory, 1))
    }

    @Test fun summaryAcceptsZeroAndLongValuesWithoutInventingMissingData() {
        val data = JSONObject("""{"uptime":4294967296,"connections":0}""")
        assertEquals(4294967296L, data.homeValue(HomeMetric.Uptime))
        assertEquals(0L, data.homeValue(HomeMetric.Connections))
        assertNull(data.homeValue(HomeMetric.Memory))
        assertNull(data.put("today", 42).homeValue(HomeMetric.Today))
        for (value in listOf(JSONObject.NULL, -1, 0.5, "bad"))
            assertNull(data.put("rss", value).homeValue(HomeMetric.Memory))
        assertEquals(3221225472L, data.put("rss", 3221225472L).homeValue(HomeMetric.Memory))
        assertNull(data.put("error", "offline").homeValue(HomeMetric.Uptime))
    }

    @Test fun dailyTotalHonorsRecordingBoundariesAndBothDirections() {
        val history = UsageHistory(hours = mapOf(
            2026121823 to UsageBytes(90, 100),
            2026121900 to UsageBytes(1, 2),
            2026121923 to UsageBytes(3, 4),
            2026122000 to UsageBytes(50, 60),
        ))
        assertEquals(10L, history.recordedTotal(20261219))
        assertEquals(0L, history.recordedTotal(20261221))
        assertNull(history.copy(recording = false).recordedTotal(20261219))
        assertNull(UsageHistory(hours = mapOf(2026121900 to UsageBytes(Long.MAX_VALUE, 1)))
            .recordedTotal(20261219))
    }

    @Test fun dailyPreviewUsesBothStatusCountersAndNeverInterpretsMissingDataAsZero() {
        fun preview(up: Any?, down: Any?) = JSONObject().put("upTotal", up).put("downTotal", down)
        val ok = preview(0, 5_000_000_000L)
        assertSame(ok, ok.withToday { up, down ->
            assertEquals(0L, up)
            assertEquals(5_000_000_000L, down)
            5_000_000_123L
        })
        assertEquals(5_000_000_123L, ok.getLong("today"))
        assertEquals(5_000_000_000L, ok.getLong("downTotal"))
        assertTrue(!preview(1, 2).withToday { _, _ -> null }.has("today"))
        for (bad in listOf(null, JSONObject.NULL, -1, "0", 1.0)) {
            for (status in listOf(preview(1, bad), preview(bad, 2), preview(1, 2).put("error", "failed"))) {
                assertTrue(!status.withToday { _, _ -> error("invalid counters") }.has("today"))
            }
        }
    }

    @Test fun dailyPreviewIsRequestedOnlyWhileVisibleAndRejectsLateReplies() = runBlocking {
        val state = Dashboard()
        state.servicePhase("running", 1)
        val today = state.overviewCache.today
        val reply = JSONObject().put("today", 42)
        assertEquals(0, today.requestId)
        val first = launch(start = CoroutineStart.UNDISPATCHED) { today.observe() }
        val active = today.requestId
        assertTrue(active > 0)
        today.received(active, reply)
        assertEquals(42L, today.current(0))
        val other = launch(start = CoroutineStart.UNDISPATCHED) { today.observe() }
        first.cancelAndJoin()
        assertEquals(active, today.requestId)
        assertEquals(42L, today.current(0))
        other.cancelAndJoin()
        assertEquals(0, today.requestId)
        today.received(active, reply)
        assertNull(today.current(0))
        val resumed = launch(start = CoroutineStart.UNDISPATCHED) { today.observe() }
        val next = today.requestId
        assertTrue(next != active && next != 0)
        today.received(active, reply)
        today.received(0, reply)
        assertNull(today.current(0))
        for (missing in listOf(JSONObject(), JSONObject().put("today", -1), JSONObject().put("error", "failed"))) {
            today.received(next, JSONObject().put("today", 0))
            assertEquals(0L, today.current(0))
            today.received(next, missing)
            assertNull(today.current(0))
        }
        state.servicePhase("running", 2)
        today.received(next, reply)
        assertEquals(0, state.overviewCache.today.requestId)
        assertNull(state.overviewCache.today.current(0))
        resumed.cancelAndJoin()
    }

    @Test fun todayExpiresOnMissingStatusAndNeverRenewsAnOldReadingInTransit() = runBlocking {
        val today = TodayWidget()
        val window = launch(start = CoroutineStart.UNDISPATCHED) { today.observe() }
        val id = today.requestId
        fun status(at: Long, total: Long) = JSONObject().put("today", total).put("todayAt", at)
        today.received(id, status(500, 8), 1000)
        val first = checkNotNull(today.reading)
        assertEquals(8L, today.current(2499))
        assertNull(today.current(2500))
        today.expire(first, { 1000L }) { left ->
            assertEquals(1500L, left)
            today.received(id, status(1500, 9), 1590)
        }
        val second = checkNotNull(today.reading)
        today.received(id, status(600, 100), 1600)
        today.received(id, status(1700, 200), 1600)
        assertSame(second, today.reading)
        var now = 1590L
        today.expire(second, { now }) { left ->
            assertEquals(1910L, left)
            now += left
        }
        assertNull(today.reading)
        today.received(id, status(1500, 9), now)
        assertNull(today.reading)
        today.received(id, status(now, 11), now)
        assertEquals(11L, today.current(now))
        window.cancelAndJoin()
        assertNull(today.reading)
        assertEquals(0, today.requestId)
    }

    @Test fun foregroundCardsShareOneOverviewRequestPerSecond() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = HomeMetric.entries
        val requests = mutableListOf<Long>()
        for (now in 0L..3000L step 100L) {
            val wait = cache.sample(now, selected) {
                requests.add(now)
                JSONObject().put("uptime", now / 1000).put("rss", now).put("connections", now / 100)
            }
            val elapsed = now % 1000L
            assertEquals(if (elapsed == 0L) 0L else 1000L - elapsed, wait)
            assertEquals(now / 1000, cache.current(now)?.response?.homeValue(HomeMetric.Uptime))
        }
        assertEquals(listOf(0L, 1000L, 2000L, 3000L), requests)
        val snapshot = checkNotNull(cache.snapshot)
        assertEquals(requests.map { WidgetTrend.Point(it, it) }, snapshot.memory.points)
        assertEquals(requests.map { WidgetTrend.Point(it, it / 100) }, snapshot.connections.points)
    }

    @Test fun resumingAfterALongPauseSkipsMissedRequestsAndRestartsTrends() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = listOf(HomeMetric.Memory)
        cache.sample(0, selected) { JSONObject().put("rss", 1) }
        val resumed = 60_375L
        assertNull(cache.current(resumed))
        assertEquals(0L, cache.sample(resumed, selected) { JSONObject().put("rss", 2) })
        assertEquals(1000L, cache.sample(resumed, selected) { error("catch-up request") })
        assertEquals(1L, cache.sample(resumed + 999, selected) { error("early request") })
        assertEquals(0L, cache.sample(resumed + 1000, selected) { JSONObject().put("rss", 3) })
        assertEquals(listOf(WidgetTrend.Point(resumed, 2), WidgetTrend.Point(resumed + 1000, 3)),
            cache.snapshot?.memory?.points)
    }

    @Test fun cancelledRequestCannotPublishALateReplyEvenWithoutANewerRequest() = runBlocking {
        val cache = OverviewWidgetCache()
        val selected = listOf(HomeMetric.Memory)
        cache.sample(0, selected) { JSONObject().put("rss", 1) }
        val previous = checkNotNull(cache.snapshot)
        val reply = CompletableDeferred<JSONObject>()
        var returned = false
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.sample(1000, selected) {
                // Binder can finish even after the visible item leaves composition.
                withContext(NonCancellable) { reply.await() }.also { returned = true }
            }
        }
        request.cancel()
        reply.complete(JSONObject().put("rss", 2))
        request.join()
        assertTrue(request.isCancelled)
        assertTrue(returned)
        assertSame(previous, cache.current(1100))
        assertEquals(900L, cache.sample(1100, selected) { error("cancelled slot reused") })
    }
}
