package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceTlsTest {
    private class Peer(val identity: DeviceIdentity, val certificate: X509Certificate, val keys: Array<KeyManager>) {
        val pin get() = identity.pin
    }

    private companion object {
        val peers by lazy { generatePeer() to generatePeer() }

        fun generatePeer(): Peer {
            val random = SecureRandom()
            val password = CharArray(32) { 'a' + random.nextInt(26) }
            val directory = Files.createTempDirectory("kakushi-tls-")
            val path = directory.resolve("device.p12")
            try {
                val tool = File(System.getProperty("java.home"), "bin/keytool")
                val process = ProcessBuilder(
                    tool.path, "-genkeypair", "-alias", "device", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-ext", "SAN=dns:localhost",
                    "-dname", "CN=Kakushi", "-validity", "1", "-storetype", "PKCS12", "-keystore", path.toString(),
                ).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                try {
                    // A private pipe answers both password prompts. Never pass a password in argv.
                    process.outputStream.bufferedWriter(Charsets.US_ASCII).use { writer ->
                        repeat(2) {
                            writer.write(password)
                            writer.newLine()
                        }
                    }
                    check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "keytool failed" }
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
                val store = KeyStore.getInstance("PKCS12")
                Files.newInputStream(path).use { store.load(it, password) }
                val key = store.getKey("device", password) as PrivateKey
                val certificate = store.getCertificate("device") as X509Certificate
                val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                keys.init(store, password)
                return Peer(DeviceIdentity(key, certificate), certificate, keys.keyManagers)
            } finally {
                password.fill('\u0000')
                Files.deleteIfExists(path)
                Files.deleteIfExists(directory)
            }
        }
    }

    private val client = peers.first
    private val server = peers.second

    private fun exchange(serve: (Socket) -> Unit, request: (Socket) -> Unit) {
        val address = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, address).use { listener ->
            listener.soTimeout = 10_000
            val task = FutureTask<Unit> {
                listener.accept().use {
                    it.soTimeout = 10_000
                    serve(it)
                }
            }
            thread(isDaemon = true, name = "device-tls-test") { task.run() }
            Socket(address, listener.localPort).use {
                it.soTimeout = 10_000
                request(it)
            }
            task.get(15, TimeUnit.SECONDS)
        }
    }

    private fun Socket.fragmentedInput(): InputStream = object : FilterInputStream(getInputStream()) {
        override fun read(bytes: ByteArray, off: Int, len: Int) = super.read(bytes, off, minOf(len, 113))
    }

    private fun Socket.channel(local: Peer, server: Boolean, accept: (String) -> Boolean): DeviceChannel =
        local.identity.secure(fragmentedInput(), getOutputStream().buffered(), server, accept)

    @Test fun geoQrTransfersThreeBoundedFilesWithoutPairing() {
        val target = PairTarget.issue(PairAddress.local("192.168.1.10", 42571), server.pin)
        val scan = checkNotNull(parseGeoLink(target.geoLink()))
        val files = geoFiles.indices.map { index -> ByteArray(65537 + index) { (it + index).toByte() } }
        exchange({ socket ->
            val channel = socket.channel(server, true) { true }
            val input = DataInputStream(channel.input)
            input.checkGeoHeader(target)
            for (file in files) {
                val received = ByteArrayOutputStream()
                input.readDatabase(received) {}
                assertArrayEquals(file, received.toByteArray())
            }
            channel.output.write(1)
            channel.output.flush()
        }, { socket ->
            val channel = socket.channel(client, false) { it == scan.pin }
            DataOutputStream(channel.output).apply {
                geoHeader(scan)
                for (file in files) {
                    writeInt(file.size)
                    write(file)
                }
                flush()
            }
            assertEquals(1, channel.input.read())
        })
        val old = ByteArrayOutputStream()
        DataOutputStream(old).geoHeader(scan)
        assertThrows(IllegalArgumentException::class.java) {
            DataInputStream(old.toByteArray().inputStream()).checkGeoHeader(PairTarget.issue(target.endpoint, server.pin))
        }
    }

    @Test fun mutualHandshakeAndFragmentedRoundTrips() {
        for (size in listOf(7, 256 * 1024)) {
            val bytes = ByteArray(size + 2) { (it * 31).toByte() }
            val expected = bytes.copyOfRange(1, size + 1)
            exchange({ socket ->
                val channel = socket.channel(server, true) { it == client.pin }
                assertEquals(client.pin, channel.peerPin)
                val request = DataInputStream(channel.input)
                assertEquals(size, request.readInt())
                val received = ByteArray(size)
                request.readFully(received)
                assertArrayEquals(expected, received)
                channel.output.write(255)
                channel.output.write(received)
                channel.output.flush()
            }, { socket ->
                // Pairing can begin with the manually entered prefix; retain the full peer pin.
                val channel = socket.channel(client, false) { it.startsWith(server.pin.take(16)) }
                assertEquals(server.pin, channel.peerPin)
                assertEquals(0, channel.input.read(ByteArray(0)))
                DataOutputStream(channel.output).apply {
                    writeInt(size)
                    write(bytes, 1, size)
                    flush()
                }
                assertEquals(255, channel.input.read())
                val reply = ByteArray(size)
                DataInputStream(channel.input).readFully(reply)
                assertArrayEquals(expected, reply)
            })
        }
    }

    @Test fun mutualTlsOverWebSocketCarriesFragmentedDeviceFrameAndSmallReply() {
        // Cross both TLS record and WebSocket frame boundaries with multibyte UTF-8.
        val payload = "分片abc".repeat(8193)
        exchange({ socket ->
            val ws = DeviceWebSocket.server(socket.fragmentedInput(), socket.outputStream.buffered())
            val channel = server.identity.secure(ws.input, ws.output, server = true) { it == client.pin }
            assertEquals(client.pin, channel.peerPin)
            val request = DataInputStream(channel.input).deviceFrame()
            val received = request.getString("payload")
            assertEquals(payload, received)
            DataOutputStream(channel.output).deviceFrame(JSONObject().put("received", received.length))
        }, { socket ->
            val ws = DeviceWebSocket.client(
                socket.fragmentedInput(), socket.outputStream.buffered(), "localhost:${socket.port}", "/devices",
            )
            val channel = client.identity.secure(ws.input, ws.output, server = false) { it == server.pin }
            assertEquals(server.pin, channel.peerPin)
            DataOutputStream(channel.output).deviceFrame(JSONObject().put("payload", payload))
            val reply = DataInputStream(channel.input).deviceFrame()
            assertEquals(payload.length, reply.getInt("received"))
        })
    }

    @Test fun managementStreamsPrivateFilesOverBothDirectAndWebSocketTls() {
        val base = Files.createTempDirectory("management-wire-").toFile()
        try {
            val bytes = ByteArray(512 * 1024 + 43) { (it * 73).toByte() }
            val payload = base.resolve("sample").apply { writeBytes(bytes) }
            for (web in listOf(false, true)) for (uploading in listOf(false, true)) {
                val op = if (uploading) "profiles.restore" else "profiles.backup"
                val target = base.resolve("received-$web")
                exchange({ socket ->
                    val ws = if (web) DeviceWebSocket.server(socket.fragmentedInput(), socket.outputStream.buffered()) else null
                    val channel = server.identity.secure(ws?.input ?: socket.fragmentedInput(),
                        ws?.output ?: socket.getOutputStream(), true) { it == client.pin }
                    assertEquals(MANAGE_DEVICE, DataInputStream(channel.input).readInt())
                    runBlocking {
                        channel.serveRemote(base, { true }, {}, socket::close) { action, args, file, response, confirmCommit ->
                            assertEquals(op, action)
                            assertEquals(server.pin, args.getString("view"))
                            if (uploading) {
                                assertArrayEquals(bytes, file!!.readBytes())
                                confirmCommit()
                            } else response.writeBytes(bytes)
                            if (uploading) JSONObject().put("count", 1) else JSONObject().put("received", bytes.size)
                        }
                    }
                }, { socket ->
                    val ws = if (web) DeviceWebSocket.client(socket.fragmentedInput(), socket.outputStream.buffered(),
                        "localhost:${socket.port}", "/control") else null
                    val channel = client.identity.secure(ws?.input ?: socket.fragmentedInput(),
                        ws?.output ?: socket.getOutputStream(), false) { it == server.pin }
                    val data = runBlocking {
                        channel.requestRemote(op, JSONObject().put("view", server.pin), payload.takeIf { uploading },
                            target.takeUnless { uploading }) { true }
                    }
                    if (uploading) assertEquals(1, data.getInt("count"))
                    else {
                        assertEquals(bytes.size, data.getInt("received"))
                        assertArrayEquals(bytes, target.readBytes())
                    }
                })
                assertTrue(base.listFiles()!!.none { it.isDirectory })
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun pairingRequiresBothLocalApprovalAndAnAcknowledgedSaveOnTheSameChannel() {
        val target = PairTarget.issue(PairAddress.parse("tcp://controller.example:8443"), server.pin)
        val saved = java.util.concurrent.atomic.AtomicBoolean()
        val grants = java.util.concurrent.atomic.AtomicInteger()
        for (outcome in listOf("decline", "save-failed", "confirmed")) {
            val gate = PairGate { 0L }.apply { issue(target) }
            exchange({ raw ->
                val channel = raw.channel(server, true) { gate.active() }
                val request = DataInputStream(channel.input)
                assertEquals(JOIN_DEVICE, request.readInt())
                val code = request.readUTF()
                val nonce = request.readUTF()
                val peer = DevicePeer(channel.peerPin, deviceName(request.readUTF()), null)
                val attempt = checkNotNull(gate.claim(peer, code, nonce))
                assertTrue(gate.decide(attempt, outcome != "decline"))
                fun approve() = runBlocking {
                    channel.confirmPairing(attempt.accepted.await(), "receiver") {
                        assertTrue(saved.get())
                        grants.incrementAndGet()
                    }
                }
                if (outcome == "save-failed") assertThrows(IOException::class.java) { approve() } else approve()
            }, { raw ->
                val channel = raw.channel(client, false) { it == target.pin }
                fun join() = runBlocking {
                    channel.requestPairing(target, "controller") {
                        check(outcome != "save-failed")
                        assertEquals("receiver", it.name)
                        assertEquals(server.pin, it.pin)
                        saved.set(true)
                    }
                }
                if (outcome == "confirmed") join() else assertThrows(IllegalStateException::class.java) { join() }
            })
            assertFalse(gate.active())
            assertEquals(if (outcome == "confirmed") 1 else 0, grants.get())
        }
    }

    @Test fun clientRejectsWrongServerPin() {
        exchange({ socket ->
            assertThrows(IOException::class.java) { socket.channel(server, true) { it == client.pin } }
        }, { socket ->
            var presented: String? = null
            assertThrows(SSLException::class.java) {
                socket.channel(client, false) { presented = it; it == client.pin }
            }
            assertEquals(server.pin, presented)
        })
    }

    @Test fun serverRejectsWrongClientPin() {
        exchange({ socket ->
            var presented: String? = null
            assertThrows(SSLException::class.java) {
                socket.channel(server, true) { presented = it; it == server.pin }
            }
            assertEquals(client.pin, presented)
        }, { socket ->
            // TLS 1.3 clients may complete their own handshake before the server's decision.
            assertThrows(IOException::class.java) {
                val channel = socket.channel(client, false) { it == server.pin }
                DataInputStream(channel.input).readUnsignedByte()
            }
        })
    }

    private fun Socket.referenceServer(protocol: String, mutual: Boolean): SSLSocket {
        val trusted = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("client", client.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(trusted)
        val tls = SSLContext.getInstance("TLS").apply { init(server.keys, trust.trustManagers, null) }
        return (tls.socketFactory.createSocket(this, "localhost", port, true) as SSLSocket).apply {
            useClientMode = false
            needClientAuth = mutual
            enabledProtocols = arrayOf(protocol)
        }
    }

    @Test fun httpsUpgradeValidatesHostAndCarriesIndependentPairIdentity() {
        val proxy = generatePeer()
        val trusted = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("reverse", proxy.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        val reverse = SSLContext.getInstance("TLS").apply { init(proxy.keys, null, null) }
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        for (valid in listOf(true, false)) {
            exchange({ raw ->
                val outer = reverse.socketFactory.createSocket(raw, "localhost", raw.port, true) as SSLSocket
                outer.use {
                    it.useClientMode = false
                    if (!valid) {
                        // TLS 1.3 may finish locally before the client verifies the host.
                        assertThrows(IOException::class.java) { DataInputStream(it.inputStream).readUnsignedByte() }
                    } else {
                        val ws = DeviceWebSocket.server(it.inputStream, it.outputStream)
                        val channel = server.identity.secure(ws.input, ws.output, true) { pin -> pin == client.pin }
                        assertEquals(JOIN_DEVICE, DataInputStream(channel.input).readInt())
                        DataOutputStream(channel.output).apply { writeBoolean(true); flush() }
                    }
                }
            }, { raw ->
                val host = if (valid) "localhost" else "other.invalid"
                val endpoint = PairAddress.parse("https://$host:${raw.port}/controller")
                if (!valid) {
                    assertThrows(SSLException::class.java) { raw.encryptedTunnel(endpoint, clientTls.socketFactory) }
                } else raw.encryptedTunnel(endpoint, clientTls.socketFactory).use {
                    assertEquals(10_000, it.soTimeout)
                    val ws = DeviceWebSocket.client(it.inputStream, it.outputStream, "$host:${raw.port}", "/controller")
                    val channel = client.identity.secure(ws.input, ws.output, false) { pin -> pin == server.pin }
                    assertNotEquals(proxy.pin, channel.peerPin)
                    DataOutputStream(channel.output).apply { writeInt(JOIN_DEVICE); flush() }
                    assertTrue(DataInputStream(channel.input).readBoolean())
                }
            })
        }
    }

    @Test(timeout = 15000) fun deadlineClosesAnOtherwiseUnboundedSocketRead() {
        exchange({ raw ->
            assertEquals(-1, raw.inputStream.read())
        }, { raw ->
            raw.soTimeout = 0
            assertThrows(IOException::class.java) {
                runBlocking(Dispatchers.IO) { raw.bounded(250) { raw.inputStream.read() } }
            }
            assertTrue(raw.isClosed)
        })
    }

    @Test fun interoperatesWithBothJdkProtocolsIncludingSessionTickets() {
        for (version in listOf("TLSv1.2", "TLSv1.3")) {
            exchange({ socket ->
                socket.referenceServer(version, mutual = true).use { tls ->
                    tls.startHandshake()
                    assertEquals(version, tls.session.protocol)
                    assertEquals(client.certificate, tls.session.peerCertificates.single())
                    assertEquals(42, tls.inputStream.read())
                    tls.outputStream.write(43)
                    tls.outputStream.flush()
                }
            }, { socket ->
                val channel = socket.channel(client, false) { it == server.pin }
                channel.output.write(42)
                channel.output.flush()
                assertEquals(43, channel.input.read())
            })
        }
    }

    @Test fun clientRequiresMutualAuthenticationEvenWithCorrectPin() {
        exchange({ socket ->
            socket.referenceServer("TLSv1.2", mutual = false).use { it.startHandshake() }
        }, { socket ->
            assertThrows(SSLHandshakeException::class.java) {
                socket.channel(client, false) { it == server.pin }
            }
        })
    }

    @Test fun incompleteOrStalledTransportStopsTheHandshake() {
        val stalled = object : InputStream() {
            override fun read(): Int = error("Expected bulk read")
            override fun read(bytes: ByteArray, off: Int, len: Int) = 0
        }
        assertThrows(SSLException::class.java) {
            server.identity.secure(stalled, ByteArrayOutputStream(), true) { it == client.pin }
        }
        val partialHeader = byteArrayOf(22, 3, 3).inputStream()
        assertThrows(EOFException::class.java) {
            server.identity.secure(partialHeader, ByteArrayOutputStream(), true) { it == client.pin }
        }
    }
}
