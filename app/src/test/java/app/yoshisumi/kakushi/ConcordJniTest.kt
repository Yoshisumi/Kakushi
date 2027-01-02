package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Compiled only for the host tests. This never creates a real interface,
// changes system routes or connects outside the private test sockets.
private object TestPackets {
    init { System.loadLibrary("test_packets") }
    external fun pair(): Long
    external fun send(fd: Int, bytes: ByteArray): Int
    external fun receive(fd: Int): ByteArray?
    external fun close(fd: Int)
}

/** Runs the real Android JNI glue, C ABI, Android platform callbacks and
 * inherited TUN path, rather than using the desktop transport for those. */
class ConcordJniTest {
    @get:Rule val temp = TemporaryFolder()
    private val loopback = InetAddress.getByName("127.0.0.1")

    // Replies run on a native worker. Record only the operation and numeric
    // error code so the failing call can be identified without logging frames.
    private class TestFrames(private val jni: AndroidFrames = AndroidFrames()) : ConcordFrames by jni {
        private val methods = ConcurrentHashMap<Long, String>()
        override fun open(receiver: FrameReceiver) = jni.open { bytes ->
            val response = JSONObject(bytes.decodeToString())
            val method = methods.remove(response.optLong("id"))
            response.optJSONObject("error")?.let { error ->
                System.err.println("Concord JNI: $method failed with ${error.optInt("code")}")
            }
            receiver.onFrame(bytes)
        }

        override fun send(frame: ByteArray): Boolean {
            val request = JSONObject(frame.decodeToString())
            if (request.has("id")) methods[request.getLong("id")] = request.getString("method")
            return jni.send(frame)
        }
    }

    private class Host : PlatformHost {
        val protected = AtomicInteger()
        val lookedUp = CountDownLatch(1)

        override fun protect(fd: Int): Boolean {
            if (fd >= 0) protected.incrementAndGet()
            return fd >= 0
        }

        override fun resolveUid(protocol: Int, source: String, target: String) =
            if (protocol == 17 && source == "172.19.0.1:49000" && target == "192.0.2.20:5001") 11234 else -1

        override fun resolvePackage(uid: Int): String {
            if (uid != 11234) return ""
            lookedUp.countDown()
            return "app.yoshisumi.kakushi.test"
        }
    }

    @Test(timeout = 60_000) fun androidSessionAdoptsPacketSocketAndAnswersDns() {
        assumeTrue(!System.getenv("KAKUSHI_CONCORD_JNI").isNullOrBlank())
        exercise(Kernel.CONCORD)
    }

    @Test(timeout = 60_000) fun kakusuAdoptsTunAndDelegatesOnlyUdp() {
        assumeTrue(System.getenv("KAKUSHI_TEST_DUAL") == "1")
        exercise(Kernel.KAKUSU)
    }

    private fun exercise(kernel: Kernel) {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val home = temp.newFolder("android")
        val profile = """
            mixed-port: $port
            allow-lan: false
            bind-address: 127.0.0.1
            find-process-mode: always
            hosts: {kakushi.test: 192.0.2.42}
            dns: {enable: true, use-hosts: true, nameserver: [127.0.0.1]}
            rule-providers:
              local: {type: inline, behavior: ipcidr, payload: ['127.0.0.1/32']}
            rules: ['RULE-SET,local,DIRECT,no-resolve', 'MATCH,REJECT']
        """.trimIndent()
        // The delegate is selected by the URL Test group, not by the source
        // node's protocol. All endpoints, including the test URL, are local.
        File(home, CONFIG).writeText(if (kernel == Kernel.CONCORD) profile else
            profile.substringBefore("\nrules:") + "\n" + """
                proxies:
                  - {name: web, type: naive, server: 127.0.0.1, port: 1, udp: false, udp-proxy: dual}
                  - {name: packets, type: direct}
                proxy-groups:
                  - {name: dual, type: url-test, proxies: [packets], url: 'http://127.0.0.1:1/test'}
                  - {name: outer, type: select, proxies: [web]}
                rules: ['AND,((NETWORK,udp),(IP-CIDR,127.0.0.1/32,no-resolve)),outer', 'RULE-SET,local,DIRECT,no-resolve', 'MATCH,REJECT']
            """.trimIndent())
        val lost = AtomicInteger()
        val native = AndroidFrames(kernel)
        ConcordSession(TestFrames(native)) { lost.incrementAndGet() }.use { rpc ->
            rpc.open(androidTun = true)
            rpc.call("core.init", JSONObject().put("home", home.path).put("sdkInt", 37))
            rpc.call("network.update", JSONObject().put("dnsServers", JSONArray().put("127.0.0.1:53"))
                .put("interfaceChanged", false))
            assertEquals("rule", startConcord(rpc, openMixedPort(port)))
            if (kernel == Kernel.KAKUSU) checkUdpChain(port, rpc)
            val host = Host()
            native.setPlatformHost(host)
            try {
                val pair = TestPackets.pair()
                check(pair >= 0)
                val peer = pair.toInt()
                try {
                    val handle = native.adoptFd((pair ushr 32).toInt())
                    assertNotEquals(0L, handle)
                    val options = CoreOptions(congestion = "bbr", mtu = 1400)
                    rpc.call("tun.start", inheritedParameters(handle, options, NetworkSettings()))
                    checkConcordState(rpc.call("engine.state").getJSONObject("snapshot"))
                    val health = ConcordHealth(inheritedTun = true)
                    repeat(2) { health.check(rpc) }
                    answer(peer, DNS4)
                    answer(peer, DNS6)
                    answer(peer, "192.0.2.53")
                    // A synthetic non-DNS flow must reach the platform owner
                    // lookup. Its final MATCH is REJECT and cannot leave here.
                    val probe = packet("192.0.2.20", 5001, byteArrayOf(1, 2, 3))
                    assertEquals(probe.size, TestPackets.send(peer, probe))
                    assertTrue("UID/package callback", host.lookedUp.await(5, TimeUnit.SECONDS))
                    val before = host.protected.get()
                    mixedRequest(port)
                    assertTrue("protect callback", host.protected.get() > before)
                    // A Wi-Fi pause is an in-place route change. Exercise the
                    // very same packet socket and listener across both edges.
                    val modes = SessionMode("rule", rpc::applySessionMode)
                    val wifi = VpnWifiSwitch(modes::capture)
                    repeat(3) {
                        wifi.publish(false)
                        assertTrue(wifi.apply())
                        assertTrue(wifi.pauseId > 0)
                        assertEquals("direct", rpc.call("config.general").getString("mode"))
                        health.check(rpc)
                        // Both targets fall through the /32 rule to MATCH,REJECT.
                        // The TUN netstack discards loopback destinations before
                        // routing. Use a local interface when one is available.
                        mixedRequest(port, InetAddress.getByName("127.0.0.2"))
                        val dst = NetworkInterface.getNetworkInterfaces().asSequence()
                            .filter { it.isUp && !it.isLoopback }
                            .flatMap { it.inetAddresses.asSequence() }
                            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                        if (dst != null) DatagramSocket(0, dst).use { socket ->
                            socket.soTimeout = 3000
                            val body = byteArrayOf(42, it.toByte())
                            val datagram = packet(dst.hostAddress, socket.localPort, body)
                            assertEquals(datagram.size, TestPackets.send(peer, datagram))
                            val received = DatagramPacket(ByteArray(32), 32)
                            socket.receive(received)
                            assertArrayEquals(body, received.data.copyOf(received.length))
                        }
                        answer(peer, DNS4)
                        wifi.publish(true)
                        assertTrue(wifi.apply())
                        assertEquals(0L, wifi.pauseId)
                        assertEquals("rule", rpc.call("config.general").getString("mode"))
                        health.check(rpc)
                        answer(peer, DNS6)
                    }
                    rpc.stopAndroidTun()
                    assertNull(rpc.call("core.stats", JSONObject().put("view", "detail")).optJSONObject("tun"))
                } finally {
                    TestPackets.close(peer)
                }
                // Separately exercise full Android teardown and reattachment.
                repeat(3) {
                    native.setPlatformHost(null)
                    rpc.startCheckedEngine()
                    ConcordHealth(inheritedTun = false).check(rpc)
                    mixedRequest(port)
                    native.setPlatformHost(host)
                    val next = TestPackets.pair()
                    check(next >= 0)
                    try {
                        val fd = native.adoptFd((next ushr 32).toInt())
                        assertNotEquals(0L, fd)
                        rpc.call("tun.start", inheritedParameters(fd, CoreOptions(), NetworkSettings()))
                        checkConcordState(rpc.engineSnapshot())
                        answer(next.toInt(), DNS4)
                        answer(next.toInt(), DNS6)
                        rpc.stopAndroidTun()
                    } finally {
                        TestPackets.close(next.toInt())
                    }
                }
            } finally {
                runCatching { rpc.call("engine.stop") }
                native.setPlatformHost(null)
            }
        }
        assertEquals(0, lost.get())
    }

    private fun checkUdpChain(port: Int, rpc: ConcordRpc) {
        Socket(loopback, port).use { control ->
            control.soTimeout = 5000
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            assertEquals(0x0500, input.readUnsignedShort())
            output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            assertEquals(0x05000001, input.readInt())
            input.readInt()
            val relay = input.readUnsignedShort()
            DatagramSocket(0, loopback).use { target ->
                DatagramSocket(0, loopback).use { client ->
                    client.soTimeout = 5000
                    target.soTimeout = 5000
                    val payload = byteArrayOf(2, 7, 1, 8)
                    val request = byteArrayOf(0, 0, 0, 1, 127, 0, 0, 1,
                        (target.localPort ushr 8).toByte(), target.localPort.toByte()) + payload
                    client.send(DatagramPacket(request, request.size, loopback, relay))
                    val received = DatagramPacket(ByteArray(128), 128)
                    target.receive(received)
                    assertArrayEquals(payload, received.data.copyOf(received.length))
                    target.send(received)
                    val reply = DatagramPacket(ByteArray(128), 128)
                    client.receive(reply)
                    assertArrayEquals(request, reply.data.copyOf(reply.length))
                    val rows = rpc.call("connection.watch").getJSONObject("snapshot").getJSONArray("connections")
                    val tracked = (0 until rows.length()).map(rows::getJSONObject).single {
                        it.getInt("destinationPort") == target.localPort && it.getString("network") == "udp"
                    }
                    val chain = tracked.getJSONArray("chains")
                    assertEquals(listOf("packets", "dual", "outer"), List(chain.length(), chain::getString))
                }
            }
        }
    }

    private fun mixedRequest(port: Int, destination: InetAddress = loopback) {
        ServerSocket(0, 1, destination).use { target ->
            target.soTimeout = 5000
            Socket(loopback, port).use { client ->
                client.soTimeout = 5000
                val address = "${destination.hostAddress}:${target.localPort}"
                client.getOutputStream().write("CONNECT $address HTTP/1.1\r\nHost: $address\r\n\r\n".toByteArray())
                val reader = client.getInputStream().bufferedReader()
                assertTrue(reader.readLine().contains(" 200"))
                while (reader.readLine().isNotEmpty()) { /* headers */ }
                client.getOutputStream().write(65)
                target.accept().use {
                    it.soTimeout = 5000
                    assertEquals(65, it.getInputStream().read())
                }
            }
        }
    }

    private fun answer(peer: Int, target: String) {
        val query = byteArrayOf(0x31, 0x42, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0) +
            "\u0007kakushi\u0004test".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        val request = packet(target, 53, query)
        assertEquals(request.size, TestPackets.send(peer, request))
        val reply = checkNotNull(TestPackets.receive(peer)) { "No response for $target" }
        val header = if (':' in target) 40 else 20
        val frame = ByteBuffer.wrap(reply)
        assertEquals(53, frame.getShort(header).toInt())
        assertEquals(49000, frame.getShort(header + 2).toInt() and 65535)
        assertEquals(0x3142, frame.getShort(header + 8).toInt())
        assertEquals(1, frame.getShort(header + 14).toInt())
        assertArrayEquals(InetAddress.getByName("192.0.2.42").address, reply.copyOfRange(reply.size - 4, reply.size))
    }

    private fun checksum(bytes: ByteArray, seed: Int = 0): Short {
        var sum = seed
        for (i in bytes.indices step 2) {
            sum += (bytes[i].toInt() and 255) shl 8
            if (i + 1 < bytes.size) sum += bytes[i + 1].toInt() and 255
        }
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        return sum.inv().toShort()
    }

    private fun packet(target: String, port: Int, payload: ByteArray): ByteArray {
        val v6 = ':' in target
        val src = InetAddress.getByName(if (v6) "fdfe:dcba:9876::1" else "172.19.0.1").address
        val dst = InetAddress.getByName(target).address
        val size = payload.size + 8
        val udp = ByteBuffer.allocate(size).putShort(49000.toShort()).putShort(port.toShort())
            .putShort(size.toShort()).putShort(0).put(payload)
        val check = checksum(src + dst + udp.array(), size + 17)
        udp.putShort(6, if (check.toInt() == 0) (-1).toShort() else check)
        val ip = if (v6) ByteBuffer.allocate(40).putInt(0x60000000).putShort(size.toShort())
            .put(17).put(64).put(src).put(dst)
        else ByteBuffer.allocate(20).putShort(0x4500).putShort((20 + size).toShort())
            .putInt(0).put(64).put(17).putShort(0).put(src).put(dst)
            .also { it.putShort(10, checksum(it.array())) }
        return ip.array() + udp.array()
    }
}
