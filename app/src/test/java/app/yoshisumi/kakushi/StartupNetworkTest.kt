package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference

class StartupNetworkTest {
    private val wifi = Uplink(1, listOf("192.0.2.53:53"))
    private val cell = Uplink(2, listOf("[2001:db8::53]:53"))

    @Test fun establishingTunRefreshesNetworkBeforeTheFirstPacketEvenWithoutCallback() {
        for (notify in listOf(false, true)) {
            var current = wifi.copy(platform = PlatformDns(true, "first.test"))
            val links = SessionUplink { current }
            val events = mutableListOf<Pair<Long, Boolean>>()
            fun publish(link: Uplink, changed: Boolean) {
                events += link.dnsNetwork to changed
            }
            links.listen {}
            links.refresh(publish = ::publish)
            links.finishStartup()
            links.refresh(publish = ::publish)
            SessionWorker().use { session ->
                session.attach({
                    current = cell.copy(platform = PlatformDns(true, "second.test"))
                    if (notify) links.changedDuringStartup()
                    Closeable {}
                }) {
                    links.refreshActive(session.active, ::publish)
                    assertEquals(listOf(1L to false, 2L to true), events)
                }
                links.refreshActive(session.active, ::publish)
                assertEquals(2, events.size)
            }
        }
    }

    @Test fun stopDuringFinalUplinkReadOrPublicationLeavesTunOwnedByFramework() {
        for (stopInRead in listOf(false, true)) {
            SessionWorker().use { session ->
                val links = SessionUplink {
                    if (stopInRead) session.stop()
                    wifi
                }
                var closed = 0
                var updates = 0
                assertThrows(CancellationException::class.java) {
                    session.attach({ Closeable { closed++ } }) {
                        links.refreshActive(session.active) { _, _ ->
                            updates++
                            session.stop()
                        }
                        fail("descriptor transferred after stop")
                    }
                }
                assertEquals(if (stopInRead) 0 else 1, updates)
                assertEquals(1, closed)
            }
        }
    }

    @Test fun concordWithoutProvidersPublishesChangesDuringApplyAndBeforeStarting() {
        var current = wifi
        val links = SessionUplink { current }
        val calls = mutableListOf<String>()
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                calls += method
                return when (method) {
                    "config.apply" -> {
                        current = cell
                        links.changedDuringStartup()
                        JSONObject("""{"warnings":[]}""")
                    }
                    "config.general" -> {
                        current = wifi
                        links.changedDuringStartup()
                        JSONObject("""{"mode":"rule","port":0,"socksPort":0,"mixedPort":0,
                            "allowLan":false,"redirPort":0,"tproxyPort":0}""")
                    }
                    "engine.start" -> JSONObject()
                    "engine.state" -> JSONObject("""{"snapshot":{"state":"running"}}""")
                    else -> error(method)
                }
            }
        }
        fun refresh() = links.refresh { link, _ -> calls += "network:${link.network}" }
        links.listen {}
        refresh()
        startConcord(rpc, Ports(0, 0, 0), refreshNetwork = ::refresh)
        links.finishStartup()
        assertEquals(listOf("network:1", "config.apply", "network:2", "config.general",
            "network:1", "engine.start", "engine.state"), calls)
    }

    @Test fun handoffDuringConcordStartupWakesTheProviderWorkerAndRechecksTheNewNetwork() {
        val current = AtomicReference(wifi)
        val links = SessionUplink { current.get() }
        val providers = ConcordProviders(1)
        val first = CountDownLatch(1)
        val sent = mutableListOf<Pair<List<String>, Boolean>>()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result = pool.submit<Unit> {
                val owner = Thread.currentThread()
                val rpc = object : ConcordRpc {
                    override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                        assertSame(owner, Thread.currentThread())
                        return when (method) {
                            "provider.list" -> {
                                first.countDown()
                                if (sent.last().first == cell.dns) JSONObject("""{"providers":[{"count":1,"updatedAt":1}]}""")
                                else JSONObject("""{"providers":[{"count":0}]}""")
                            }
                            "core.lastWarnings" -> JSONObject("""{"warnings":[]}""")
                            else -> error(method)
                        }
                    }
                }
                links.listen(providers::networkChanged)
                providers.await(rpc, 10_000) {
                    links.refresh { link, changed ->
                        assertSame(owner, Thread.currentThread())
                        sent += link.dns to changed
                    }
                }
                links.finishStartup()
            }
            assertTrue(first.await(4, SECONDS))
            current.set(cell)
            links.changedDuringStartup()
            // The fallback provider recheck takes five seconds: this must wake
            // on the new link, without waiting for a resource event.
            result.get(4, SECONDS)
            assertEquals(listOf(wifi.dns to false, cell.dns to true), sent)
        } finally { pool.shutdownNow() }
    }

    @Test fun networkBeforeRegistrationIsReadAndFailedDeliveryCanBeRetried() {
        val links = SessionUplink { wifi }
        links.changedDuringStartup()
        links.listen { error("not part of listener registration") }
        assertThrows(CoreFailure::class.java) { links.refresh { _, _ -> throw CoreFailure("failed") } }
        var delivered = false
        links.refresh { link, replaced -> delivered = link == wifi && !replaced }
        assertTrue(delivered)
        links.finishStartup()
    }

    @Test fun startupPublishesAChangedHandleEvenWithIdenticalDnsAndOnlyFlushesOnce() {
        val first = wifi.copy(network = 1L shl 54, platform = PlatformDns(true, "first.test"))
        val second = first.copy(network = Long.MIN_VALUE)
        var current = first
        val links = SessionUplink { current }
        val sent = mutableListOf<Long>()
        links.listen {
            links.refresh { up, _ -> sent += up.dnsRequest("dnsServers").getLong("dnsNetwork") }
        }
        links.changedDuringStartup()
        current = second
        repeat(2) { links.changedDuringStartup() }
        assertEquals(listOf(first.network, second.network), sent)
        links.finishStartup()
        val runtime = mutableListOf<Pair<Long, Boolean>>()
        fun refresh() = links.refresh(forceRead = true) { up, changed ->
            runtime += up.dnsRequest("dnsServers").getLong("dnsNetwork") to changed
        }
        repeat(2) { refresh() }
        current = second.copy(platform = PlatformDns(true, "second.test"))
        refresh()
        current = current.copy(dns = cell.dns)
        refresh()
        current = Uplink(null, emptyList())
        refresh()
        assertEquals(listOf(Long.MIN_VALUE to false,
            Long.MIN_VALUE to false, 0L to false), runtime)
    }
}
