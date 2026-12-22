package app.yoshisumi.kakushi

import app.yoshisumi.kakushi.ConcordProcessTest.ProcessFrames
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class ConcordLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private val binary = System.getenv("KAKUSHI_CONCORD_CHECK")
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val ports = Ports(0, 0, 0)
    private val selected = JSONObject().put("Pick", "Saved")

    @Before fun requireCore() = assumeTrue(!binary.isNullOrBlank())

    private fun withCore(
        config: String = "rules: ['MATCH,REJECT']",
        lost: () -> Unit = {},
        block: (ConcordSession, ProcessFrames) -> Unit,
    ) {
        val home = temp.newFolder()
        File(home, CONFIG).writeText(config)
        val frames = ProcessFrames(requireNotNull(binary), home)
        ConcordSession(frames, lost).use { rpc ->
            rpc.open(androidTun = false)
            rpc.call("core.init", JSONObject().put("home", home.path).put("sdkInt", 37))
            rpc.call("network.update", JSONObject().put("interfaceChanged", false))
            block(rpc, frames)
        }
    }

    private fun withProvider(interval: Int, block: (ConcordSession, ServerSocket, ExecutorService) -> Unit) {
        ServerSocket(0, 4, loopback).use { server ->
            server.soTimeout = 10_000
            withCore("""
                proxy-providers:
                  remote:
                    type: http
                    url: http://127.0.0.1:${server.localPort}/nodes
                    path: nodes.yaml
                    interval: $interval
                    proxy: DIRECT
                    health-check: {enable: false}
                proxy-groups:
                  - {name: Pick, type: select, proxies: [REJECT], use: [remote], empty-fallback: REJECT}
                rules: ['MATCH,Pick']
            """.trimIndent()) { rpc, _ ->
                val worker = Executors.newSingleThreadExecutor { task ->
                    Thread(task, "concord-lifecycle").apply { isDaemon = true }
                }
                try {
                    block(rpc, server, worker)
                } finally {
                    worker.shutdownNow()
                    assertTrue(worker.awaitTermination(5, SECONDS))
                }
            }
        }
    }

    @Test(timeout = 15_000) fun localHealthChecksCoexistWithTheLongLivedEngineSubscription() {
        withCore { rpc, _ ->
            startConcord(rpc, ports)
            val stopped = CountDownLatch(1)
            rpc.watch("engine.state") { if (it.optString("state") != "running") stopped.countDown() }.use {
                val health = ConcordHealth(inheritedTun = false)
                repeat(3) { health.check(rpc) }
                assertEquals(1L, stopped.count)
                rpc.call("engine.stop")
                assertTrue(stopped.await(3, SECONDS))
                assertThrows(CoreFailure::class.java) { health.check(rpc) }
            }
        }
    }

    // The test owns the response gate; the core cannot load until the assertions finish.
    private fun ServerSocket.respond(node: String?, beforeReply: () -> Unit = {}) {
        accept().use { client ->
            client.soTimeout = 5_000
            val input = client.getInputStream().bufferedReader()
            assertTrue(input.readLine()?.startsWith("GET /nodes HTTP/") == true)
            while (requireNotNull(input.readLine()).isNotEmpty()) { /* headers */ }
            beforeReply()
            val status = if (node == null) "503 Service Unavailable" else "200 OK"
            val body = if (node == null) "" else
                "proxies: [{name: $node, type: socks5, server: 127.0.0.1, port: 19999}]\n"
            val bytes = body.encodeToByteArray()
            val headers = "HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(headers.encodeToByteArray() + bytes)
        }
    }

    @Test(timeout = 40_000) fun waitsThroughFailedFirstFetchAndRestoresSavedNodeBeforeStart() {
        withProvider(interval = 1) { rpc, server, worker ->
            val providers = ConcordProviders(1)
            val unloaded = CountDownLatch(1)
            val failed = CountDownLatch(1)
            val starts = AtomicInteger()
            val observed = object : ConcordRpc {
                override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                    if (method == "engine.start") {
                        starts.incrementAndGet()
                        providers.checkCurrent(rpc)
                        verifySelections(rpc, selected)
                    }
                    val result = rpc.call(method, params, timeoutMs)
                    if (method == "provider.list" && result.getJSONArray("providers")
                            .getJSONObject(0).isNull("updatedAt")) unloaded.countDown()
                    return result
                }
            }
            rpc.watch("events.watch") { event ->
                providers.event(event)
                if (event.optString("kind") == "proxyProvider" && event.optString("phase") == "failed")
                    failed.countDown()
            }.use {
                val start = worker.submit<String> { startConcord(observed, ports, selected, providers) }
                fun assertWaiting() {
                    assertFalse(start.isDone)
                    assertEquals(0, starts.get())
                    assertNotEquals("running", rpc.call("engine.state").getJSONObject("snapshot").getString("state"))
                }
                server.respond(null) {
                    assertTrue(unloaded.await(5, SECONDS))
                    assertWaiting()
                }
                assertTrue(failed.await(5, SECONDS))
                server.respond("Saved") { assertWaiting() }
                assertEquals("rule", start.get(10, SECONDS))
                assertEquals(1, starts.get())
                verifySelections(rpc, selected)
                rpc.call("engine.stop")
            }
        }
    }

    @Test(timeout = 45_000) fun failedRefreshKeepsSelectionButReplacementInvalidatesIt() {
        withProvider(interval = 3600) { rpc, server, worker ->
            val changes = Semaphore(0)
            val providers = ConcordProviders(1) { changes.release() }
            val phases = LinkedBlockingQueue<String>()
            rpc.watch("events.watch") { event ->
                providers.event(event)
                val phase = event.optString("phase")
                if (event.optString("kind") == "proxyProvider" && phase in setOf("updated", "failed", "unchanged"))
                    phases.offer(phase)
            }.use {
                val start = worker.submit<String> { startConcord(rpc, ports, selected, providers) }
                server.respond("Saved")
                assertEquals("rule", start.get(10, SECONDS))
                assertEquals("updated", phases.poll(5, SECONDS))
                changes.drainPermits()

                fun refresh(node: String?) {
                    val update = worker.submit<CoreFailure?> {
                        try {
                            rpc.call("provider.update", JSONObject().put("name", "remote"))
                            null
                        } catch (error: CoreFailure) { error }
                    }
                    server.respond(node)
                    val failure = update.get(10, SECONDS)
                    if (node == null) assertEquals("failed", failure?.reason) else assertNull(failure)
                    assertEquals(if (node == null) "failed" else "updated", phases.poll(5, SECONDS))
                    assertTrue(changes.tryAcquire(5, SECONDS))
                    // Revalidate off the session's reply thread, like the service worker.
                    providers.checkCurrent(rpc)
                }
                refresh(null)
                verifySelections(rpc, selected)
                refresh("Replacement")
                assertEquals("selection", assertThrows(CoreFailure::class.java) {
                    verifySelections(rpc, selected)
                }.reason)
                rpc.call("engine.stop")
            }
        }
    }

    @Test(timeout = 25_000) fun engineSubscriptionReportsListenerFaultWhileRunning() {
        ServerSocket(0, 1, loopback).use { occupied ->
            withCore { rpc, _ ->
                startConcord(rpc, ports)
                val states = LinkedBlockingQueue<JSONObject>()
                rpc.watch("engine.state") { states.offer(it) }.use {
                    checkConcordState(requireNotNull(states.poll(5, SECONDS)))
                    rpc.call("config.patch", JSONObject().put("mixedPort", occupied.localPort))
                    val fault = requireNotNull(states.poll(5, SECONDS))
                    assertEquals("running", fault.getString("state"))
                    assertEquals("ports", assertThrows(CoreFailure::class.java) { checkConcordState(fault) }.reason)
                    rpc.call("config.patch", JSONObject().put("mixedPort", 0))
                    checkConcordState(requireNotNull(states.poll(5, SECONDS)))
                }
                rpc.call("engine.stop")
            }
        }
    }

    @Test(timeout = 25_000) fun abruptExitWithActiveSubscriptionsSignalsLossOnce() {
        val losses = AtomicInteger()
        val disconnected = CountDownLatch(1)
        withCore(lost = { losses.incrementAndGet(); disconnected.countDown() }) { rpc, frames ->
            startConcord(rpc, ports)
            rpc.watch("engine.state") { }.use {
                rpc.watch("events.watch") { }.use {
                    frames.interruptCore()
                    assertTrue(disconnected.await(5, SECONDS))
                    assertEquals("core_lost", assertThrows(CoreFailure::class.java) {
                        rpc.call("config.general")
                    }.reason)
                }
            }
        }
        assertEquals(1, losses.get())
    }
}
