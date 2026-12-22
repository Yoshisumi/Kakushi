package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.util.concurrent.TimeUnit

class ConcordTelemetryTest {
    @get:Rule val folder = TemporaryFolder()

    private class Frames : ConcordFrames {
        lateinit var receiver: FrameReceiver
        val calls = mutableListOf<String>()
        val cancelled = mutableListOf<Long>()
        var stall = false
        var trafficSnapshot: String? = null
        override fun open(receiver: FrameReceiver) { this.receiver = receiver }
        override fun close() {}
        fun reply(text: String) = receiver.onFrame(text.encodeToByteArray())
        override fun send(frame: ByteArray): Boolean {
            val request = JSONObject(frame.decodeToString())
            val id = request.optLong("id")
            return when (val method = request.getString("method")) {
                "core.hello" -> reply("""{"id":$id,"result":{"protocol":1,"limits":{"maxMessage":1024},
                    "methods":["config.apply","engine.start","traffic.watch"]}}""")
                "log.watch", "traffic.watch" -> {
                    calls += method
                    val snapshot = trafficSnapshot?.takeIf { method == "traffic.watch" }
                        ?: """{"up":$id,"down":${id + 1},"totalUp":4294967297,"totalDown":6442450944}"""
                    stall || reply("""{"id":$id,"result":{"sub":$id,"snapshot":$snapshot}}""")
                }
                "\$/cancel" -> cancelled.add(request.getJSONObject("params").getLong("id"))
                "\$/credit" -> true
                else -> reply("""{"id":$id,"result":{}}""")
            }
        }
    }

    @Test fun invalidOrIncompleteTotalsLeaveModeAndRatesIntact() {
        fun checkMissing(snapshot: JSONObject) {
            val status = snapshot.put("up", 17).put("down", 23).concordStatus("direct")
            assertEquals("direct", status.getString("mode"))
            assertEquals(17, status.getInt("up"))
            assertEquals(23, status.getInt("down"))
            assertFalse(status.has("upTotal"))
            assertFalse(status.has("downTotal"))
        }
        checkMissing(JSONObject())
        for (invalid in listOf(null, JSONObject.NULL, -1, "42", 1.5, true, JSONObject())) {
            checkMissing(JSONObject().put("totalUp", invalid).put("totalDown", 4))
            checkMissing(JSONObject().put("totalUp", 4).put("totalDown", invalid))
        }
    }

    @Test fun missingTotalsStayAbsentUntilTrafficResumes() {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            var now = 0L
            ConcordTelemetry(rpc, ConcordInspect(rpc)) { now }.use { feeds ->
                frames.trafficSnapshot = """{"up":5,"down":6,"totalUp":9}"""
                feeds.watchTraffic()
                assertFalse(feeds.sample(false).concordStatus("rule").has("upTotal"))
                frames.reply("""{"method":"${'$'}/event","params":{"sub":2,"resync":true}}""")
                rpc.call("fence")
                frames.stall = true
                val detached = feeds.sample(false)
                assertFalse(detached.has("totalUp"))
                assertFalse(detached.has("totalDown"))
                val status = detached.concordStatus("rule")
                assertEquals("rule", status.getString("mode"))
                assertEquals(0, status.getInt("up"))
                assertEquals(0, status.getInt("down"))
                assertFalse(status.has("upTotal"))
                assertFalse(status.has("downTotal"))

                frames.stall = false
                frames.trafficSnapshot = """{"up":7,"down":8,"totalUp":0,"totalDown":${Long.MAX_VALUE}}"""
                now += TimeUnit.SECONDS.toNanos(2)
                val resumed = feeds.sample(false).concordStatus("global")
                assertEquals("global", resumed.getString("mode"))
                assertEquals(7, resumed.getInt("up"))
                assertEquals(8, resumed.getInt("down"))
                assertEquals(0L, resumed.getLong("upTotal"))
                assertEquals(Long.MAX_VALUE, resumed.getLong("downTotal"))
            }
        }
    }

    @Test fun detachedTrafficCannotPrimeAClearedOrResumedRecorder() {
        for (clear in listOf(false, true)) {
            val base = folder.newFolder()
            val store = UsageFile(base)
            var now = 0L
            val recorder = UsageRecorder(base) { UsageTime(1_700_000_000_000L, 0L, java.util.TimeZone.getTimeZone("UTC")) }
            val frames = Frames()
            ConcordSession(frames).use { rpc ->
                rpc.open(false)
                ConcordTelemetry(rpc, ConcordInspect(rpc)) { now }.use { feeds ->
                    fun status() = feeds.sample(false).concordStatus("rule")
                    frames.trafficSnapshot = """{"totalUp":100,"totalDown":0}"""
                    feeds.watchTraffic()
                    recorder.sample(status())
                    frames.reply("""{"method":"${'$'}/event","params":{"sub":2,"resync":true}}""")
                    rpc.call("fence")
                    frames.stall = true
                    if (clear) store.clear() else {
                        store.recording(false)
                        store.recording(true)
                    }
                    val detached = status()
                    detached.withToday(recorder::previewToday)
                    recorder.sample(detached)
                    frames.stall = false
                    frames.trafficSnapshot = """{"totalUp":150,"totalDown":0}"""
                    now += TimeUnit.SECONDS.toNanos(2)
                    val resumed = status().withToday(recorder::previewToday)
                    val before = if (clear) 0L else 100L
                    assertEquals(before, resumed.getLong("today"))
                    assertFalse(detached.has("today"))
                    recorder.sample(152, 1)
                    assertEquals(UsageBytes(before + 2, 1), store.read().hours.values.single())
                }
            }
        }
    }

    @Test fun pauseBetweenTwoTrafficEventsDoesNotCountBytesFromThePausedInterval() {
        for (preview in listOf(true, false)) {
            val base = folder.newFolder()
            val store = UsageFile(base)
            val frames = Frames()
            ConcordSession(frames).use { rpc ->
                rpc.open(false)
                ConcordTelemetry(rpc, ConcordInspect(rpc)).use { feeds ->
                    fun status() = feeds.sample(false).concordStatus("rule")
                    val recorder = UsageRecorder(base, fresh = feeds::recordingBaseline) {
                        UsageTime(1_700_000_000_000L, 0L, java.util.TimeZone.getTimeZone("UTC"))
                    }
                    frames.trafficSnapshot = """{"totalUp":100,"totalDown":0}"""
                    feeds.watchTraffic()
                    recorder.sample(status())
                    store.recording(false)
                    // Rust's next one-second event hasn't reached the service yet.
                    frames.trafficSnapshot = """{"totalUp":150,"totalDown":0}"""
                    store.recording(true)
                    if (preview) assertEquals(100L, status().withToday(recorder::previewToday).getLong("today"))
                    else recorder.sample(status())
                    frames.reply("""{"method":"${'$'}/event","params":{"sub":2,"data":{"totalUp":110,"totalDown":0}}}""")
                    rpc.call("fence")
                    assertEquals(150L, status().getLong("upTotal"))
                    recorder.sample(152, 1)
                    assertEquals(UsageBytes(102, 1), store.read().hours.values.single())
                    assertEquals(listOf("traffic.watch", "traffic.watch"), frames.calls)
                }
            }
        }
    }

    @Test fun inFlightCallbacksFromRetiredFeedCannotDetachOrOverwriteItsReplacement() {
        val states = mutableListOf<ConcordTelemetry.Feed.State>()
        var cancelled = 0
        val feed = ConcordTelemetry.Feed({ 0L }) { _, state ->
            // The reader removed the old stream, but its resync callback did
            // not run until the worker was opening the replacement.
            states.firstOrNull()?.detach()
            states += state
            state.latest = JSONObject().put("totalUp", states.size * 100)
            Closeable { cancelled++ }
        }
        feed.subscribe(150)
        feed.subscribe(150)
        assertFalse(feed.ready())
        assertFalse(feed.detached)
        states.first().latest = JSONObject().put("totalUp", 110)
        assertEquals(200, feed.latest.getInt("totalUp"))
        states.last().detach()
        assertTrue(feed.ready())
        feed.close()
        feed.close()
        assertEquals(2, cancelled)
    }

    @Test fun simultaneousOverflowBoundsStatusWaitAndRetiresEachOpenOnce() {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            var now = 0L
            ConcordTelemetry(rpc, ConcordInspect(rpc)) { now }.use { feeds ->
                feeds.watchLogs()
                feeds.watchTraffic()
                val previous = feeds.sample(false)
                assertEquals(3, previous.getInt("up"))
                assertEquals(4, previous.getInt("down"))
                for (sub in 2..3) frames.reply("""{"method":"${'$'}/event","params":{"sub":$sub,"resync":true}}""")
                rpc.call("fence")
                frames.stall = true
                val start = System.nanoTime()
                fun checkDetached() {
                    val current = feeds.sample(false)
                    assertEquals(0, current.getInt("up"))
                    assertEquals(0, current.getInt("down"))
                    assertFalse(current.has("totalUp"))
                    assertFalse(current.has("totalDown"))
                    assertEquals(4294967297L, previous.getLong("totalUp"))
                    assertEquals(6442450944L, previous.getLong("totalDown"))
                    assertEquals(3, previous.getInt("up"))
                }
                checkDetached()
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_000)
                assertEquals(3, frames.calls.size)
                frames.stall = false
                checkDetached()
                assertEquals(listOf("traffic.watch", "log.watch"), frames.calls.drop(2))
                repeat(10) { checkDetached() }
                assertEquals(4, frames.calls.size)
                now += TimeUnit.SECONDS.toNanos(2)
                val resumed = feeds.sample(false)
                assertEquals(7, resumed.getInt("up"))
                assertEquals(8, resumed.getInt("down"))
                assertEquals(8, feeds.sample(true).getInt("up"))
            }
            assertEquals(listOf(5L, 8L, 6L, 7L), frames.cancelled)
        }
    }
}
