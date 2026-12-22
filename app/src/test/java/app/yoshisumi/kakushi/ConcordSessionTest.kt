package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ConcordSessionTest {
    private class Frames : ConcordFrames {
        lateinit var receiver: FrameReceiver
        val sent = LinkedBlockingQueue<JSONObject>()
        var closed = false
        var reject = false
        var denyLog = false
        var ignoreState = false
        var traffic = 1

        override fun open(receiver: FrameReceiver) { this.receiver = receiver }
        override fun close() { closed = true }
        fun take() = requireNotNull(sent.poll(3, TimeUnit.SECONDS))
        fun reply(response: String) = receiver.onFrame(response.toByteArray())
        override fun send(frame: ByteArray): Boolean {
            if (reject) return false
            val request = JSONObject(frame.decodeToString())
            val id = request.optLong("id")
            return when (request.getString("method")) {
                "core.hello" -> reply("""{"id":$id,"result":{"protocol":1,"limits":{"maxMessage":1024},
                    "platform":{"capabilities":["host.protect","tun.inherited"]},
                    "methods":["tun.start","engine.start","config.apply","traffic.watch"]}}""")
                "engine.state", "traffic.watch" -> {
                    sent.add(request)
                    if (ignoreState && request.getString("method") == "engine.state") true
                    else reply("""{"id":$id,"result":{"sub":34,"snapshot":{"up":$traffic,"state":"running"}}}""")
                }
                "log.watch" -> {
                    sent.add(request)
                    if (denyLog) reply("""{"id":$id,"error":{"code":-32603}}""")
                    else reply("""{"id":$id,"result":{"sub":35}}""")
                }
                "config.apply" -> reply("""{"id":$id,"error":{"code":-32011,"data":{"fellBack":true}}}""")
                else -> sent.add(request)
            }
        }
    }

    @Test fun localOnlyHealthChecksDetectAnUnresponsiveReplyChannelAndReleaseTheirSubscriptions() {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(androidTun = false)
            val health = ConcordHealth(inheritedTun = false)
            fun sample(silent: Boolean) {
                frames.ignoreState = silent
                try {
                    health.check(rpc, timeoutMs = if (silent) 25 else 2_000)
                } finally {
                    val request = frames.take()
                    assertEquals("engine.state", request.getString("method"))
                    val cancel = frames.take()
                    assertEquals("\$/cancel", cancel.getString("method"))
                    assertEquals(request.getLong("id"), cancel.getJSONObject("params").getLong("id"))
                    assertTrue(frames.sent.isEmpty())
                }
            }
            sample(true)
            sample(false)
            sample(true)
            assertEquals("core_lost", assertThrows(CoreFailure::class.java) { sample(true) }.reason)
        }
    }

    @Test fun stoppingInterruptsAReadOnlyHealthCheckBeforeSerialCleanup() = runBlocking {
        for (tun in listOf(false, true)) {
            val frames = Frames().apply { ignoreState = true }
            ConcordSession(frames).use { rpc ->
                rpc.open(tun)
                val unexpected = AtomicInteger()
                SessionWorker { unexpected.incrementAndGet() }.use { worker ->
                    val health = ConcordHealth(tun)
                    val checking = worker.active.launch {
                        worker.checkHealth { health.check(rpc, timeoutMs = 8_000) }
                    }
                    val request = frames.take()
                    assertEquals(if (tun) "core.stats" else "engine.state", request.getString("method"))
                    worker.stop()
                    val cleaned = CompletableDeferred<Boolean>()
                    withTimeout(2_000) {
                        worker.finish { cleaned.complete(!Thread.currentThread().isInterrupted) }.join()
                        checking.join()
                        assertTrue(cleaned.await())
                    }
                    val cancel = frames.take()
                    assertEquals("\$/cancel", cancel.getString("method"))
                    assertEquals(request.getLong("id"), cancel.getJSONObject("params").getLong("id"))
                    assertTrue(frames.sent.isEmpty())
                    assertEquals(0, unexpected.get())
                    assertNull(worker.finalReason(null))
                }
            }
        }
    }

    @Test fun responsesMatchEvenWhenReorderedAndNonObjectsAreWrapped() {
        val frames = Frames()
        val pool = Executors.newFixedThreadPool(2)
        try {
            ConcordSession(frames).use { rpc ->
                rpc.open(true)
                val a = pool.submit<String> { rpc.call("slow").getString("name") }
                val one = frames.take().getLong("id")
                val b = pool.submit<Int> { rpc.call("fast").getInt("value") }
                val two = frames.take().getLong("id")
                assertTrue(frames.reply("""{"id":$two,"result":17}"""))
                assertTrue(frames.reply("""{"id":$one,"result":{"name":"a"}}"""))
                assertEquals(17, b.get(3, TimeUnit.SECONDS))
                assertEquals("a", a.get(3, TimeUnit.SECONDS))
            }
        } finally { pool.shutdownNow() }
        assertTrue(frames.closed)
    }

    @Test fun zeroCreditSnapshotIsCancelledByCallId() {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            assertEquals(34L, rpc.call("engine.state").getLong("sub"))
            val request = frames.take()
            assertEquals(0, request.getJSONObject("params").getInt("credit"))
            val stop = frames.take()
            assertEquals("\$/cancel", stop.getString("method"))
            assertEquals(request.getLong("id"), stop.getJSONObject("params").getLong("id"))
        }
    }

    @Test fun snapshotTimeoutReleasesItsCallOnlyOnce() {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            assertEquals("timeout", assertThrows(CoreFailure::class.java) {
                rpc.call("route.watch", timeoutMs = 30)
            }.reason)
            val request = frames.take()
            val cancel = frames.take()
            assertEquals("\$/cancel", cancel.getString("method"))
            assertEquals(request.getLong("id"), cancel.getJSONObject("params").getLong("id"))
            assertTrue(frames.sent.isEmpty())
        }
    }

    @Test fun throwingSnapshotHandlerDoesNotLeaveAZeroCreditSubscription() {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            assertThrows(IllegalArgumentException::class.java) {
                rpc.watch("traffic.watch") { throw IllegalArgumentException() }
            }
            val request = frames.take()
            assertEquals(1, frames.sent.size)
            val cancel = frames.take()
            assertEquals("\$/cancel", cancel.getString("method"))
            assertEquals(request.getLong("id"), cancel.getJSONObject("params").getLong("id"))
            assertEquals(34L, rpc.call("engine.state").getLong("sub"))
        }
    }

    @Test(timeout = 12_000) fun interruptedDelayBatchCancelsEveryRpcAndLeavesSessionAvailable() = runBlocking {
        val frames = Frames()
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            val names = JSONArray(List(8) { "n$it" })
            val inspect = ConcordInspect(object : ConcordRpc {
                override fun call(method: String, params: JSONObject, timeoutMs: Long) = when (method) {
                    "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":1}}""")
                    "proxy.groups" -> JSONObject().put("nodes", JSONArray()).put("groups", JSONArray()
                        .put(JSONObject().put("name", "g").put("type", "Selector").put("all", names)))
                    else -> rpc.call(method, params, timeoutMs)
                }
            })
            val args = JSONObject().put("name", "g").put("kind", "Group").put("nodes", names)
                .put("url", "https://probe.invalid/").put("timeoutMs", 15_000)
            val job = launch(Dispatchers.IO) {
                runInterruptible { inspect.query("inspectDelay", args) }
            }
            val ids = List(8) {
                val req = frames.take()
                assertEquals("delay.test", req.getString("method"))
                req.getLong("id")
            }
            job.cancelAndJoin()
            val stopped = List(8) {
                val req = frames.take()
                assertEquals("\$/cancel", req.getString("method"))
                req.getJSONObject("params").getLong("id")
            }
            assertEquals(ids.sorted(), stopped.sorted())
            assertEquals(34L, rpc.call("engine.state").getLong("sub"))
        }
    }

    @Test fun watchReplenishesOncePerBatchAndStops() {
        val frames = Frames()
        val sum = AtomicInteger()
        val done = CountDownLatch(3)
        ConcordSession(frames).use { rpc ->
            rpc.open(false)
            rpc.watch("traffic.watch") {
                sum.addAndGet(it.getInt("up"))
                done.countDown()
            }.use {
                frames.take()
                assertEquals(4, frames.take().getJSONObject("params").getInt("n"))
                frames.reply("""{"method":"${'$'}/event","params":{"sub":34,"data":[{"up":2},{"up":5}]}}""")
                assertTrue(done.await(3, TimeUnit.SECONDS))
                assertEquals(8, sum.get())
                assertEquals(1, frames.take().getJSONObject("params").getInt("n"))
            }
            assertEquals("\$/cancel", frames.take().getString("method"))
        }
    }

    @Test fun timeoutCancelsAndFailureIsReportedOnce() {
        val frames = Frames()
        val lost = AtomicInteger()
        ConcordSession(frames) { lost.incrementAndGet() }.use { rpc ->
            rpc.open(false)
            assertEquals("timeout", assertThrows(CoreFailure::class.java) { rpc.call("slow", timeoutMs = 30) }.reason)
            frames.take()
            assertEquals("\$/cancel", frames.take().getString("method"))
            assertEquals("large", assertThrows(CoreFailure::class.java) {
                rpc.call("large", JSONObject().put("blob", "x".repeat(2000)))
            }.reason)
            assertEquals("concord_rejected", assertThrows(CoreFailure::class.java) { rpc.call("config.apply") }.reason)
            frames.reject = true
            repeat(2) {
                assertEquals("core_lost", assertThrows(CoreFailure::class.java) { rpc.call("closed") }.reason)
            }
            assertEquals(1, lost.get())
        }
    }

    @Test fun startupFailureKeepsItsCauseEvenBeforeTheLossCallbackReturns() {
        val frames = Frames()
        val callback = CountDownLatch(1)
        val release = CompletableFuture<Unit>()
        val pool = Executors.newSingleThreadExecutor()
        try {
            ConcordSession(frames) {
                callback.countDown()
                release.join()
            }.use { rpc ->
                rpc.open(false)
                val waiting = pool.submit<String> {
                    assertThrows(CoreFailure::class.java) { rpc.call("core.init") }.reason
                }
                assertEquals("core.init", frames.take().getString("method"))
                assertTrue(frames.reply("not-json"))
                assertTrue(callback.await(3, TimeUnit.SECONDS))
                assertEquals("core_lost", waiting.get(3, TimeUnit.SECONDS))
                assertEquals("core_lost", assertThrows(CoreFailure::class.java) { rpc.call("core.init") }.reason)
                release.complete(Unit)
            }
        } finally {
            release.complete(Unit)
            pool.shutdownNow()
        }
    }

    @Test fun intentionalCloseEndsPendingRequestsWithoutReportingLoss() {
        val frames = Frames()
        val lost = AtomicInteger()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val rpc = ConcordSession(frames) { lost.incrementAndGet() }
            val waiting = rpc.use {
                it.open(false)
                val future = pool.submit<String> { assertThrows(CoreFailure::class.java) { rpc.call("slow") }.reason }
                assertEquals("slow", frames.take().getString("method"))
                future
            }
            assertEquals("offline", waiting.get(3, TimeUnit.SECONDS))
            assertEquals("offline", assertThrows(CoreFailure::class.java) { rpc.call("core.init") }.reason)
            assertEquals(0, lost.get())
        } finally { pool.shutdownNow() }
    }

    @Test fun subscriptionOverflowOnlyEndsThatStream() {
        val frames = Frames()
        val resync = CountDownLatch(1)
        val lost = AtomicInteger()
        ConcordSession(frames) { lost.incrementAndGet() }.use { rpc ->
            rpc.open(false)
            rpc.watch("traffic.watch", onResync = resync::countDown) {}.use {
                frames.take()
                frames.take()
                frames.reply("""{"method":"${'$'}/event","params":{"sub":34,"resync":true}}""")
                assertTrue(resync.await(3, TimeUnit.SECONDS))
            }
            assertEquals(1, rpc.call("engine.state").getJSONObject("snapshot").getInt("up"))
            assertEquals(0, lost.get())
        }
    }

    @Test fun telemetryReopensOnlyDetachedFeedsOnTheStatusWorker() {
        val frames = Frames()
        val lost = AtomicInteger()
        ConcordSession(frames) { lost.incrementAndGet() }.use { rpc ->
            rpc.open(false)
            fun watch(method: String) {
                val request = frames.take()
                assertEquals(method, request.getString("method"))
                assertEquals(0, request.getJSONObject("params").getInt("credit"))
                if (method == "traffic.watch") assertTrue(request.getJSONObject("params").getBoolean("changesOnly"))
                assertEquals("\$/credit", frames.take().getString("method"))
            }
            fun detach(sub: Int) {
                frames.reply("""{"method":"${'$'}/event","params":{"sub":$sub,"resync":true}}""")
                // A response on the same reader fences the resync callback.
                assertEquals("concord_rejected", assertThrows(CoreFailure::class.java) {
                    rpc.call("config.apply", timeoutMs = 1_000)
                }.reason)
                assertTrue(frames.sent.isEmpty())
            }
            val inspector = ConcordInspect(rpc)
            ConcordTelemetry(rpc, inspector).use { feeds ->
                feeds.watchLogs()
                watch("log.watch")
                feeds.watchTraffic()
                watch("traffic.watch")
                assertEquals(1, feeds.sample(false).getInt("up"))
                detach(35)
                frames.denyLog = true
                assertEquals(1, feeds.sample(false).getInt("up"))
                assertEquals("log.watch", frames.take().getString("method"))
                frames.denyLog = false
                feeds.sample(false)
                watch("log.watch")
                frames.reply("""{"method":"${'$'}/event","params":{"sub":35,"data":[
                    {"time":10,"level":"warning","text":"[DNS] resolve"}]}}""")
                assertEquals("\$/credit", frames.take().getString("method"))
                assertEquals(1, inspector.query("inspectLogs", JSONObject()).getJSONArray("rows").length())
                frames.traffic = 26
                detach(34)
                assertEquals(26, feeds.sample(false).getInt("up"))
                watch("traffic.watch")
                feeds.sample(false)
                assertTrue(frames.sent.isEmpty())
                detach(35)
                assertEquals(26, feeds.sample(true).getInt("up"))
                assertEquals("traffic.watch", frames.take().getString("method"))
                assertEquals("\$/cancel", frames.take().getString("method"))
            }
            assertEquals("\$/cancel", frames.take().getString("method"))
            assertTrue(frames.sent.isEmpty())
            assertEquals(0, lost.get())
        }
    }

    @Test fun engineStateResyncStillStopsTheSession() {
        val frames = Frames()
        val lost = CountDownLatch(1)
        ConcordSession(frames, lost::countDown).use { rpc ->
            rpc.open(false)
            rpc.watch("engine.state") {}.use {
                frames.reply("""{"method":"${'$'}/event","params":{"sub":34,"resync":true}}""")
                assertTrue(lost.await(3, TimeUnit.SECONDS))
                assertEquals("core_lost", assertThrows(CoreFailure::class.java) { rpc.call("config.general") }.reason)
            }
        }
    }

    @Test fun warningsAndListenerFailuresStopStartup() {
        val called = mutableListOf<String>()
        var result = JSONObject()
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                called.add(method)
                return when (method) {
                    "config.apply" -> result
                    "config.general" -> JSONObject("""{"mode":"rule","port":0,"socksPort":0,"mixedPort":0,
                        "allowLan":false,"redirPort":0,"tproxyPort":0}""")
                    "engine.state" -> JSONObject("""{"snapshot":{"state":"running","faults":[{}]}}""")
                    else -> JSONObject()
                }
            }
        }
        for (code in listOf("proxy_quarantined", "group_members_dropped", "provider_emptied", "group_refused",
            "group_default_ignored", "rule_never_matches", "rule_unknown_script", "not_applied", "listener_skipped", "out_of_range")) {
            result = JSONObject().put("warnings", JSONArray().put(JSONObject().put("code", code)))
            assertEquals("concord_incompatible", assertThrows(CoreFailure::class.java) {
                startConcord(rpc, Ports(0, 0, 0))
            }.reason)
        }
        assertFalse("engine.start" in called)
        result = JSONObject().put("warnings", JSONArray()).put("fellBack", true)
        assertThrows(CoreFailure::class.java) { startConcord(rpc, Ports(0, 0, 0)) }
        result.remove("fellBack")
        assertThrows(CoreFailure::class.java) { startConcord(rpc, Ports(0, 0, 7890)) }
        assertFalse("engine.start" in called)
        assertEquals("ports", assertThrows(CoreFailure::class.java) { startConcord(rpc, Ports(0, 0, 0)) }.reason)
        assertTrue("engine.start" in called)
    }

    @Test fun nativeTunParametersAndNumericAddresses() {
        val options = CoreOptions("bbr", mtu = 1420)
        val args = inheritedParameters(42, options, NetworkSettings(dnsHijacking = false))
        assertEquals(42, args.getJSONObject("source").getInt("handle"))
        assertEquals("inherited", args.getJSONObject("source").getString("kind"))
        assertEquals("bbr", args.getString("congestionController"))
        assertEquals(1420, args.getInt("mtu"))
        assertEquals(DNS6, args.getJSONArray("dns").getString(1))
        val v4 = inheritedParameters(42, options, NetworkSettings(ipv6 = false))
        assertEquals(1, v4.getJSONArray("address").length())
        assertEquals("0.0.0.0", v4.getJSONArray("dns").getString(0))
        assertEquals(80, socketAddress("192.0.2.1:80").port)
        assertEquals(443, socketAddress("[2001:db8::1]:443").port)
        assertThrows(IllegalArgumentException::class.java) { socketAddress("example.test:443") }
    }
}
