package app.yoshisumi.kakushi

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

// The two hand-written (non-JNI-generated) fixtures use the upstream
// defaults: no users or exemptions, both IP families allowed, no denials.
internal fun openMixedPort(port: Int) = Ports(0, 0, port, MessageDigest.getInstance("SHA-256")
    .digest("\u0000\u00000.0.0.0/0\u0000::/0\u0000\u0000".toByteArray()).toHexString())

internal val inlineRules = """
    rule-providers:
      sites: {type: inline, behavior: domain, payload: [a.test, b.test]}
      other: {type: inline, behavior: domain, payload: [other.test]}
      nets: {type: inline, behavior: ipcidr, payload: [192.0.2.0/24, 198.51.100.0/24]}
      filters: {type: inline, behavior: classical, payload: ['DOMAIN,c.test', 'DOMAIN,d.test']}
    rules: ['RULE-SET,sites,REJECT', 'RULE-SET,nets,REJECT', 'RULE-SET,filters,REJECT', 'MATCH,DIRECT']
""".trimIndent()

internal fun mixedInvalidRules(config: String) = listOf(
    config.replace("b.test", "bad/path"),
    config.replace("198.51.100.0/24", "198.51.100.0/33"),
    config.replace("DOMAIN,d.test", "INVALID"),
)

// An optional Linux host integration test. Talk to FlClash's *real* embedded
// server over its authenticated socket instead of faking Android VpnService.
class ConcordProcessTest {
    @get:Rule val temp = TemporaryFolder()
    private val loopback = InetAddress.getByName("127.0.0.1")

    internal class ProcessFrames(val executable: String, val home: File) : ConcordFrames {
        private var child: Process? = null
        private var socket: SocketChannel? = null

        override fun open(receiver: FrameReceiver) {
            val random = SecureRandom()
            val key = ByteArray(16).also(random::nextBytes).toHexString().toByteArray()
            val path = File(home, "control.sock").path
            // Android's compile class path shadows the JDK 16 overload.
            val open = ServerSocketChannel::class.java.getMethod("open", java.net.ProtocolFamily::class.java)
            (open.invoke(null, StandardProtocolFamily.UNIX) as ServerSocketChannel).use { listener ->
                listener.bind(UnixDomainSocketAddress.of(path))
                val process = ProcessBuilder(executable, path).directory(home)
                    .redirectOutput(File("/dev/null")).redirectError(File("/dev/null"))
                    .apply { environment().clear(); environment()["HOME"] = home.path }.start()
                child = process
                process.outputStream.use { it.write(key); it.write(10) }
                listener.configureBlocking(false)
                Selector.open().use { selector ->
                    listener.register(selector, SelectionKey.OP_ACCEPT)
                    check(selector.select(10_000) > 0)
                    socket = listener.accept()
                }
            }
            // Closing a filesystem Unix listener leaves its name behind.
            // The accepted socket is independent; a restart reuses this home.
            check(File(path).delete())
            val nonce = receive()
            check(nonce.size == 16)
            val host = ByteArray(16).also(random::nextBytes)
            fun proof(role: Byte) = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal("concord-ipc/1".toByteArray() + role + nonce + host)
            }
            send(host + proof(2))
            check(MessageDigest.isEqual(proof(1), receive()))
            key.fill(0)
            thread(name = "concord-test-transport", isDaemon = true) {
                try {
                    while (receiver.onFrame(receive())) { /* Keep reading frames. */ }
                } catch (_: java.io.IOException) { receiver.onFrame(byteArrayOf()) }
            }
        }

        private fun receive(): ByteArray {
            fun read(size: Int): ByteBuffer {
                val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
                while (buffer.hasRemaining()) if (requireNotNull(socket).read(buffer) < 0) throw EOFException()
                buffer.flip()
                return buffer
            }
            val size = read(4).int
            check(size in 1..(1 shl 25))
            return read(size).array()
        }

        @Synchronized override fun send(frame: ByteArray): Boolean {
            val buf = ByteBuffer.allocate(4 + frame.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(frame.size).put(frame)
            buf.flip()
            while (buf.hasRemaining()) requireNotNull(socket).write(buf)
            return true
        }

        override fun close() {
            socket?.close()
            child?.let { if (!it.waitFor(2, TimeUnit.SECONDS)) it.destroyForcibly() }
        }

        fun interruptCore() { child?.destroyForcibly() }
    }

    private fun withCore(config: String, resources: Map<String, String> = emptyMap(), block: (ConcordSession) -> Unit) {
        val binary = System.getenv("KAKUSHI_CONCORD_CHECK")
        assumeTrue(!binary.isNullOrBlank())
        val home = temp.newFolder()
        File(home, CONFIG).writeText(config)
        resources.forEach { (name, text) -> File(home, name).writeText(text) }
        withHome(home, block)
    }

    private fun withHome(home: File, block: (ConcordSession) -> Unit) {
        val binary = System.getenv("KAKUSHI_CONCORD_CHECK")
        assumeTrue(!binary.isNullOrBlank())
        ConcordSession(ProcessFrames(requireNotNull(binary), home)).use { rpc ->
            rpc.open(androidTun = false)
            rpc.call("core.init", JSONObject().put("home", home.path).put("sdkInt", 37))
            rpc.call("network.update", JSONObject().put("interfaceChanged", false))
            block(rpc)
        }
    }

    @Test(timeout = 30_000) fun platformDnsSurvivesConcordConfigApplyAndNetworkChanges() {
        val config = """
            ipv6: false
            dns:
              enable: true
              nameserver: ['system://']
              default-nameserver: ['system://']
            rules: ['MATCH,REJECT']
        """.trimIndent()
        withCore(config) { rpc ->
            DatagramSocket(0, loopback).use { socket ->
                val hits = AtomicInteger()
                val responder = thread(isDaemon = true) {
                    try {
                        while (!socket.isClosed) {
                            val packet = DatagramPacket(ByteArray(2048), 2048)
                            socket.receive(packet)
                            hits.incrementAndGet()
                            var pos = 12
                            while (packet.data[pos].toInt() != 0) pos += 1 + packet.data[pos]
                            val reply = ByteBuffer.allocate(2048)
                                .put(packet.data, 0, 2).putShort(0x8180.toShort())
                                .putShort(1).putShort(1).putInt(0)
                                .put(packet.data, 12, pos + 5 - 12)
                                .putShort(0xc00c.toShort()).putShort(1).putShort(1)
                                .putInt(60).putShort(4).putInt(0xc000021b.toInt())
                            socket.send(DatagramPacket(reply.array(), reply.position(), packet.socketAddress))
                        }
                    } catch (e: java.net.SocketException) {
                        if (!socket.isClosed) throw e
                    }
                }
                try {
                    val explicit = Uplink(1, listOf("127.0.0.1:${socket.localPort}"))
                    fun update(link: Uplink) {
                        rpc.call("network.update", link.dnsRequest("dnsServers").put("interfaceChanged", false))
                    }
                    fun ask() = concordDns(rpc, DNS_QUERY,
                        JSONObject().put("name", "network.test").put("qtype", "A"))
                    update(explicit)
                    startConcord(rpc, Ports(0, 0, 0))
                    assertEquals("192.0.2.27", ask().getJSONArray("answers").getJSONObject(0).getString("data"))
                    assertEquals(1, hits.get())
                    // A Linux host has no Android resolver. A successful reply
                    // here would be either stale cache or an unsafe fallback.
                    val platform = explicit.copy(network = Long.MIN_VALUE, platform = PlatformDns(true, null))
                    update(platform)
                    assertEquals("dns", ask().getString("error"))
                    checkConcordWarnings(rpc.call("config.apply", JSONObject().put("selection", JSONObject())))
                    assertEquals("dns", ask().getString("error"))
                    update(Uplink(null, emptyList()))
                    assertEquals("dns", ask().getString("error"))
                    assertEquals(1, hits.get())
                    update(explicit)
                    assertEquals("192.0.2.27", ask().getJSONArray("answers").getJSONObject(0).getString("data"))
                    assertEquals(2, hits.get())
                    rpc.call("engine.stop")
                } finally {
                    socket.close()
                    responder.join(2_000)
                    assertFalse(responder.isAlive)
                }
            }
        }
    }

    @Test(timeout = 60_000) fun profileBridgeConvertsLegacyYamlAndConcordRestoresSelection() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        assumeTrue(!System.getenv("KAKUSHI_CONCORD_CHECK").isNullOrBlank())
        val source = temp.newFolder("mihomo")
        val home = temp.newFolder("concord", "mihomo")
        val name = "出口-𠮷"
        val original = """
            external-controller: 0.0.0.0:9090
            allow-lan: true
            mixed-port: 7890
            dns: {enable: false, listen: ':1053', enhanced-mode: fake-ip}
            proxy-groups:
              - {name: $name, type: select, proxies: [DIRECT, REJECT]}
            rules: ['MATCH,$name']
        """.trimIndent()
        File(source, CONFIG).writeText(original)
        ProfileBridge.query("validate", JSONObject().put("directory", File(source, CONFIG).canonicalPath)
            .put("subscription", false)).checkedCoreResult()
        val selections = CoreSelections(temp.root, source)
        selections.open()
        selections.select(name, "REJECT")
        val restored = CoreSelections(temp.root, source)
        restored.open { error("restart must preserve the selection") }
        val chosen = restored.current()
        fun args() = JSONObject().put("directory", source.canonicalPath)
            .put("args", JSONObject().put("tcp-concurrent", true))
            .put("rules", JSONArray().put("DOMAIN,example.test,REJECT"))
            .put("selections", chosen)
        val preview = ProfileBridge.query("preview", args()).checkedCoreResult()
        assertFalse(File(home, CONFIG).exists())
        val summary = ProfileBridge.query("concord", args().put("runtime", home.canonicalPath)).checkedCoreResult()
        assertEquals(preview.getInt("rules"), summary.getInt("rules"))
        assertEquals(2, summary.getInt("rules"))
        assertFalse(summary.ports().any)
        assertEquals(original, File(source, CONFIG).readText())
        withHome(home) { rpc ->
            assertEquals("rule", startConcord(rpc, summary.ports(), chosen))
            val inspector = ConcordInspect(rpc)
            assertEquals(2, inspector.query("inspectRules", JSONObject()).inspectRows().size)
            assertTrue(rpc.call("config.general").getBoolean("tcpConcurrent"))
            verifySelections(rpc, chosen)
            assertTrue(rpc.choose(name, "DIRECT"))
            verifySelections(rpc, JSONObject().put(name, "DIRECT"))
            rpc.changeMode("global")
            assertEquals("global", rpc.call("config.general").getString("mode"))
            rpc.call("engine.stop")
        }
    }

    @Test(timeout = 30_000) fun waitsForProvidersAndRestoresSelectionsBeforeEngineStart() {
        val config = """
            proxy-providers:
              remote: {type: file, path: local.yaml}
            rule-providers:
              domains: {type: file, behavior: domain, path: rule.yaml}
            proxy-groups:
              - {name: Pick, type: select, proxies: [DIRECT], use: [remote], empty-fallback: REJECT}
            rules: ['RULE-SET,domains,REJECT', 'MATCH,Pick']
        """.trimIndent()
        val resources = mapOf(
            "local.yaml" to "proxies: [{name: Saved, type: socks5, server: 192.0.2.1, port: 19999}]\n",
            "rule.yaml" to "payload: ['+.test']\n",
        )
        withCore(config, resources) { rpc ->
            val providers = ConcordProviders(2)
            rpc.watch("events.watch", onEvent = providers::event).use {
                val selected = JSONObject().put("Pick", "Saved")
                assertEquals("rule", startConcord(rpc, Ports(0, 0, 0), selected, providers))
                providers.checkCurrent(rpc)
                verifySelections(rpc, selected)
                rpc.call("engine.stop")
            }
        }
        withCore(config, resources) { rpc ->
            val providers = ConcordProviders(2)
            rpc.watch("events.watch", onEvent = providers::event).use {
                assertEquals("selection", assertThrows(CoreFailure::class.java) {
                    startConcord(rpc, Ports(0, 0, 0), JSONObject().put("Pick", "Gone"), providers)
                }.reason)
                assertNotEquals("running", rpc.call("engine.state").getJSONObject("snapshot").getString("state"))
            }
        }
    }

    @Test(timeout = 30_000) fun preparedLocalProxyChecksAuthenticationBeforeOpening() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        assumeTrue(!System.getenv("KAKUSHI_CONCORD_CHECK").isNullOrBlank())
        val source = temp.newFolder("profiles", "auth")
        val home = temp.newFolder("concord", "auth")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val user = java.util.UUID.randomUUID().toString()
        val pass = java.util.UUID.randomUUID().toString()
        val profile = """
            authentication: ['$user:$pass']
            skip-auth-prefixes: ['192.0.2.0/24', '2001:db8::/32']
            lan-allowed-ips: ['127.0.0.1/8', '::1/128']
            lan-disallowed-ips: ['127.0.0.2/32']
            rules: ['MATCH,DIRECT']
        """.trimIndent()
        File(source, CONFIG).writeText(profile)
        val summary = ProfileBridge.query("concord", JSONObject().put("directory", source.canonicalPath)
            .put("runtime", home.canonicalPath).put("args", JSONObject().put("mixed-port", port))).checkedCoreResult()
        assertFalse(user in summary.toString() || pass in summary.toString())
        val expected = summary.ports()
        assertEquals(64, expected.authPolicy.length)
        val working = File(home, CONFIG)
        val initial = working.readText()
        for (changed in listOf(initial.replace(user, "different"), initial.replace("192.0.2.0/24", "127.0.0.0/8"),
            initial.replace("127.0.0.1/8", "0.0.0.0/0"), initial.replace("127.0.0.2/32", "127.0.0.3/32"))) {
            assertFalse(changed == initial)
            val altered = temp.newFolder()
            File(altered, CONFIG).writeText(changed)
            withHome(altered) { rpc ->
                assertEquals("local_auth", assertThrows(CoreFailure::class.java) {
                    startConcord(rpc, expected)
                }.reason)
                assertNotEquals("running", rpc.call("engine.state").getJSONObject("snapshot").getString("state"))
            }
        }
        withHome(home) { rpc ->
            assertEquals("rule", startConcord(rpc, expected))
            ServerSocket(0, 2, loopback).use { target ->
                for (authenticated in listOf(false, true)) {
                    Socket(loopback, port).use { client ->
                        client.soTimeout = 3000
                        val address = "127.0.0.1:${target.localPort}"
                        val auth = if (authenticated) "Proxy-Authorization: Basic " +
                            java.util.Base64.getEncoder().encodeToString("$user:$pass".toByteArray()) + "\r\n" else ""
                        client.getOutputStream().write("CONNECT $address HTTP/1.1\r\nHost: $address\r\n$auth\r\n".toByteArray())
                        val status = client.getInputStream().bufferedReader().readLine()
                        assertTrue(status.contains(if (authenticated) " 200" else " 407"))
                    }
                }
            }
            rpc.call("engine.stop")
        }
    }

    @Test(timeout = 30_000) fun guardedHostRejectsEmptyAndPartiallyInvalidInlineRulesBeforeStarting() {
        // KAKUSHI_CONCORD_JNI denotes the paired, policy-adapted host build.
        assumeTrue(!System.getenv("KAKUSHI_CONCORD_JNI").isNullOrBlank())
        val invalid = listOf("[]", "[bad/path]").map { inlineRules.replace("[a.test, b.test]", it) }
        for (config in invalid + mixedInvalidRules(inlineRules)) {
            withCore(config) { rpc ->
                assertThrows(CoreFailure::class.java) { startConcord(rpc, Ports(0, 0, 0)) }
                assertNotEquals("running", rpc.call("engine.state").getJSONObject("snapshot").getString("state"))
            }
        }
        withCore(inlineRules) { rpc ->
            assertEquals("rule", startConcord(rpc, Ports(0, 0, 0)))
            rpc.call("engine.stop")
        }
    }

    @Test(timeout = 30_000) fun accountFreeProxyRetainsAllowDenyAndExplicitEmptyLists() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        assumeTrue(!System.getenv("KAKUSHI_CONCORD_CHECK").isNullOrBlank())
        for ((index, policy) in listOf(
            "lan-allowed-ips: [127.0.0.1/32]",
            "lan-disallowed-ips: [127.0.0.1/32]",
            "lan-allowed-ips: []",
        ).withIndex()) {
            val source = temp.newFolder("profiles", "acl$index")
            val home = temp.newFolder("concord", "acl$index")
            val port = ServerSocket(0, 1, loopback).use { it.localPort }
            File(source, CONFIG).writeText("$policy\nrules: ['MATCH,DIRECT']\n")
            val expected = ProfileBridge.query("concord", JSONObject().put("directory", source.canonicalPath)
                .put("runtime", home.canonicalPath).put("args", JSONObject().put("port", port))).checkedCoreResult().ports()
            assertEquals(64, expected.authPolicy.length)
            withHome(home) { rpc ->
                assertEquals("rule", startConcord(rpc, expected))
                ServerSocket(0, 1, loopback).use { target ->
                    Socket(loopback, port).use { client ->
                        client.soTimeout = 3000
                        val address = "127.0.0.1:${target.localPort}"
                        val status = try {
                            client.getOutputStream().write("CONNECT $address HTTP/1.1\r\nHost: $address\r\n\r\n".toByteArray())
                            client.getInputStream().bufferedReader().readLine()
                        } catch (_: java.net.SocketException) { null } // rejected peer may be reset
                        if (index == 0) assertTrue(status?.contains(" 200 ") == true)
                        else assertNull(status)
                    }
                }
                rpc.call("engine.stop")
            }
        }
    }

    @Test(timeout = 15_000) fun missingProviderCannotSilentlyUseDefaultRoute() {
        withCore("""
            proxy-providers:
              missing: {type: file, path: missing.yaml}
            proxy-groups:
              - {name: Pick, type: select, use: [missing], empty-fallback: REJECT}
            rules: ['MATCH,Pick']
        """.trimIndent()) { rpc ->
            val providers = ConcordProviders(1)
            rpc.watch("events.watch", onEvent = providers::event).use {
                val error = assertThrows(CoreFailure::class.java) {
                    startConcord(rpc, Ports(0, 0, 0), providers = providers)
                }
                assertTrue(error.reason in setOf("concord_provider", "concord_rejected"))
                assertNotEquals("running", rpc.call("engine.state").getJSONObject("snapshot").getString("state"))
            }
        }
    }

    @Test(timeout = 20_000) fun partialExternalRuleListCannotFallThroughToDirect() {
        val config = """
            rule-providers:
              sites: {type: file, behavior: domain, format: yaml, path: sites.yaml}
            rules: ['RULE-SET,sites,REJECT', 'MATCH,DIRECT']
        """.trimIndent()
        for (bad in listOf("bad/path", "'unterminated.test")) {
            withCore(config, mapOf("sites.yaml" to "payload:\n  - keep.test\n  - $bad\n")) { rpc ->
                val providers = ConcordProviders(1)
                rpc.watch("events.watch", onEvent = providers::event).use {
                    val error = assertThrows(CoreFailure::class.java) {
                        startConcord(rpc, Ports(0, 0, 0), providers = providers)
                    }
                    assertEquals("concord_provider", error.reason)
                    assertNotEquals("running", rpc.call("engine.state").getJSONObject("snapshot").getString("state"))
                }
            }
        }
    }

    @Test(timeout = 45_000) fun fullSessionWithRealMixedProxyAndLoopbackTraffic() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val config = """
            mixed-port: $port
            allow-lan: false
            bind-address: 127.0.0.1
            log-level: info
            dns: {enable: true, nameserver: [127.0.0.1], enhanced-mode: fake-ip}
            proxy-groups:
              - {name: Pick, type: select, proxies: [DIRECT, REJECT]}
            rules: ['MATCH,Pick']
        """.trimIndent()
        withCore(config) { rpc ->
            val inspect = ConcordInspect(rpc)
            rpc.watch("log.watch") { inspect.event("log.watch", it) }.use {
                assertEquals("rule", startConcord(rpc, openMixedPort(port)))
                val ticks = CountDownLatch(3)
                rpc.watch("traffic.watch", JSONObject().put("intervalMs", 200)) { ticks.countDown() }.use {
                    assertTrue(ticks.await(5, TimeUnit.SECONDS))
                    val groups = inspect.query("inspectGroups", JSONObject()).inspectRows()
                    assertTrue(groups.any { it.getString("name") == "Pick" })
                    assertEquals(2, inspect.query("inspectNodes", JSONObject()
                        .put("kind", "Group").put("name", "Pick")).inspectRows().size)
                    assertEquals(1, inspect.query("inspectRules", JSONObject()).inspectRows().size)
                    rpc.call("config.patch", JSONObject().put("mode", "global"))
                    assertEquals("global", rpc.call("config.general").getString("mode"))
                    rpc.call("config.patch", JSONObject().put("mode", "rule"))
                    fun select(value: String) = rpc.call("proxy.select", JSONObject()
                        .put("group", "Pick").put("proxy", value))
                    select("REJECT")
                    assertEquals("REJECT", inspect.query("inspectGroups", JSONObject()).inspectRows()
                        .first { it.getString("name") == "Pick" }.getString("now"))
                    select("DIRECT")
                    val usage = UsageCollector(ConcordUsage(rpc)) { fail("usage.stop failed") }
                    val lookup = rpc.call("config.general").getString("findProcessMode")
                    assertTrue(usage.query(JSONObject().put("action", "start")).getBoolean("enabled"))
                    ServerSocket(0, 1, loopback).use { destination ->
                        destination.soTimeout = 5000
                        Socket(loopback, port).use { client ->
                            client.soTimeout = 5000
                            val target = "127.0.0.1:${destination.localPort}"
                            val request = "CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n"
                            client.getOutputStream().write(request.toByteArray())
                            val reader = client.getInputStream().bufferedReader()
                            assertTrue(reader.readLine().contains(" 200"))
                            while (reader.readLine().isNotEmpty()) { /* CONNECT headers */ }
                            client.getOutputStream().write(65)
                            destination.accept().use { server ->
                                server.soTimeout = 5000
                                assertEquals(65, server.getInputStream().read())
                                server.getOutputStream().write("OK\n".toByteArray())
                                assertEquals("OK", reader.readLine())
                                val connections = inspect.query("inspectConnections", JSONObject()).inspectRows()
                                assertTrue(connections.isNotEmpty())
                                val snapshot = rpc.call("core.stats", JSONObject().put("view", "dashboard"))
                                assertEquals(2, snapshot.length())
                                assertTrue(snapshot.getLong("rss") > 0)
                                assertEquals(connections.size, snapshot.getInt("openConnections"))
                                val summary = inspect.query("inspectOverview", JSONObject().put("summary", true))
                                assertEquals(connections.size, summary.getInt("connections"))
                                assertTrue(summary.getLong("rss") > 0 && summary.getLong("uptime") >= 0)
                                assertFalse(inspect.query("inspectCloseAll", JSONObject()).has("error"))
                            }
                        }
                    }
                    val rows = usage.query(JSONObject().put("action", "query").put("group", "node")).inspectRows()
                    assertTrue(rows.sumOf { it.getLong("up") } > 0)
                    assertTrue(rows.sumOf { it.getLong("down") } > 0)
                    usage.stop()
                    assertEquals(lookup, rpc.call("config.general").getString("findProcessMode"))
                    assertFalse(inspect.query("inspectOverview", JSONObject()).has("error"))
                    assertFalse(concordDns(rpc, DNS_CLEAR, JSONObject()).has("error"))
                    assertFalse(concordDns(rpc, DNS_FLUSH, JSONObject()).has("error"))
                }
                rpc.call("engine.stop")
            }
        }
    }

    @Test(timeout = 30_000) fun rejectsCoreFallbackAndQuarantinedProxy() {
        withCore("rules: ['MATCH,missing-group']") { rpc ->
            assertEquals("concord_rejected", assertThrows(CoreFailure::class.java) {
                startConcord(rpc, Ports(0, 0, 0))
            }.reason)
        }
        val synthetic = java.util.UUID.randomUUID().toString()
        withCore("""
            proxies:
              - {name: invalid, type: ss, server: 192.0.2.1, port: 443, cipher: aes-192-gcm, password: $synthetic}
            rules: ['MATCH,invalid']
        """.trimIndent()) { rpc ->
            assertEquals("concord_incompatible", assertThrows(CoreFailure::class.java) {
                startConcord(rpc, Ports(0, 0, 0))
            }.reason)
        }
    }
}
