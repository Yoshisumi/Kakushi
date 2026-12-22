package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class DeviceWebSocketTest {
    // The public RFC 6455 §1.3 example, with the browser Origin removed.
    private val request = "GET /chat HTTP/1.1\r\nHost: server.example.com\r\nUpgrade: websocket\r\n" +
        "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
    private val response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n"

    // The first request flush runs the other endpoint synchronously. No sockets,
    // threads or timeouts; a read beyond the bytes already sent sees EOF.
    private class Wire : ByteArrayOutputStream() {
        var handshake: (() -> Unit)? = null
        private var cursor = 0
        private fun nextByte(): Int = if (cursor < count) buf[cursor++].toInt() and 255 else -1
        val input = object : InputStream() { override fun read() = nextByte() }
        override fun reset() {
            super.reset()
            cursor = 0
        }
        override fun flush() {
            val action = handshake ?: return
            handshake = null
            action()
        }
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun masked(first: Int, vararg data: Int): ByteArray {
        val mask = bytes(0x37, 0xfa, 0x21, 0x3d)
        return bytes(first, 128 + data.size) + mask +
            ByteArray(data.size) { (data[it] xor mask[it % 4].toInt()).toByte() }
    }

    private fun server(frames: ByteArray, out: ByteArrayOutputStream = ByteArrayOutputStream()): DeviceWebSocket {
        val ws = DeviceWebSocket.server((request.encodeToByteArray() + frames).inputStream(), out)
        assertEquals(response, out.toString("US-ASCII"))
        out.reset()
        return ws
    }

    private fun client(
        frames: ByteArray = bytes(), sent: Wire = Wire(), change: (String) -> String = { it },
    ): DeviceWebSocket {
        val reply = Wire()
        sent.handshake = {
            val result = ByteArrayOutputStream()
            DeviceWebSocket.server(sent.input, result)
            reply.write(change(result.toString("US-ASCII")).encodeToByteArray())
            reply.write(frames)
        }
        val ws = DeviceWebSocket.client(reply.input, sent, "example.test", "/")
        sent.reset()
        return ws
    }

    @Test fun bothEndpointsStreamAcrossRewrittenPathAndChunkBoundaries() {
        val upstream = Wire()
        val downstream = Wire()
        lateinit var peer: DeviceWebSocket
        upstream.handshake = {
            val original = upstream.toString("US-ASCII")
            assertTrue(original.startsWith("GET /external/stream HTTP/1.1\r\nHost: example.test:8443\r\n"))
            val rewritten = original.replace("/external/stream", "/internal")
                .replace("Connection: Upgrade", "cONNECTION: keep-alive,\tUpGrAdE")
                .replace("Upgrade: websocket", "UPGRADE: WebSocket\r\nX-Forwarded-Proto: https")
            upstream.reset()
            upstream.write(rewritten.encodeToByteArray())
            peer = DeviceWebSocket.server(upstream.input, downstream)
        }
        val local = DeviceWebSocket.client(downstream.input, upstream, "example.test:8443", "/external/stream")
        for (size in listOf(1, 125, 126, 16384, 262147)) {
            val original = ByteArray(size + 2) { (it * 71).toByte() }
            val source = original.copyOf()
            local.output.write(source, 1, size)
            local.output.flush()
            assertArrayEquals(original, source)
            val received = ByteArray(size)
            DataInputStream(peer.input).readFully(received)
            assertArrayEquals(original.copyOfRange(1, size + 1), received)
            peer.output.write(received)
            peer.output.flush()
            assertArrayEquals(received, ByteArray(size).also { DataInputStream(local.input).readFully(it) })
        }
        local.output.close()
        assertEquals(-1, peer.input.read())
        assertEquals(-1, local.input.read())
        assertThrows(IOException::class.java) { peer.output.write(1) }
    }

    @Test fun fragmentedBinaryHandlesPartialReadsPingPongEmptyMessagesAndClose() {
        val out = ByteArrayOutputStream()
        val ws = server(masked(0x02, 255, 0, 1, 2, 3, 4) + masked(0x89, 33, 42) +
            masked(0x00) + masked(0x8a, 99) + masked(0x80, 5) + masked(0x82) + masked(0x82, 6) +
            masked(0x88, 3, 232, 65) + masked(0x82, 7), out)
        val data = ByteArray(7)
        assertEquals(0, ws.input.read(data, 1, 0))
        assertEquals(255, ws.input.read())
        DataInputStream(ws.input).readFully(data, 1, 5)
        assertArrayEquals(bytes(0, 0, 1, 2, 3, 4, 0), data)
        assertArrayEquals(bytes(5, 6), ws.input.readBytes())
        assertEquals(-1, ws.input.read())
        assertArrayEquals(bytes(0x8a, 2, 33, 42, 0x88, 3, 3, 232, 65), out.toByteArray())
    }

    @Test fun coalescedReplyAndLongFramePreserveBytesAndClientMasksControlFrames() {
        val data = ByteArray(65536) { it.toByte() }
        val sent = Wire()
        val ws = client(bytes(0x89, 1, 7, 0x82, 127, 0, 0, 0, 0, 0, 1, 0, 0) + data + bytes(0x88, 0), sent)
        assertArrayEquals(data, ws.input.readBytes())
        val ack = sent.toByteArray()
        assertEquals(13, ack.size)
        assertArrayEquals(bytes(0x8a, 0x81), ack.copyOfRange(0, 2))
        assertEquals(7, ack[2].toInt() xor ack[6].toInt())
        assertArrayEquals(bytes(0x88, 0x80), ack.copyOfRange(7, 9))
    }

    @Test fun rejectsAmbiguousRequestsBeforeSwitching() {
        val extra = listOf("oRiGiN: null", "Origin:", "Host: duplicate", "cONNection: Upgrade",
            "Sec-WebSocket-Key: duplicate", "Sec-WebSocket-Extensions: permessage-deflate",
            "Sec-WebSocket-Protocol: other", "Content-Length: 0", "Transfer-Encoding: chunked",
            " Host: folded", "bad : name", "X: a\u0000b", "X: a\nb", "X: a\rb", "X: " + "x".repeat(4096),
            (1..65).joinToString("\r\n") { "X-$it: 0" }, (1..5).joinToString("\r\n") { "X-$it: " + "x".repeat(3500) })
        val invalid = extra.map { request.dropLast(2) + it + "\r\n\r\n" } + listOf(
            request.replace("GET ", "POST "), request.replace("/chat", "/chat?a"),
            request.replace("HTTP/1.1", "HTTP/1.0"), request.replace("Host:", "Other:"),
            request.replace("Upgrade: websocket", "Upgrade: h2c"), request.replace("Connection: Upgrade", "Connection: XUpgrade"),
            request.replace("Connection: Upgrade", "Connection: close, Upgrade"), request.replace("13\r\n", "12\r\n"),
            request.replace("ZQ==", "ZQAA"), request.replace("ZQ==", "Z!=="), request.replace("\r\n", "\n"),
        )
        for (text in invalid) {
            val out = ByteArrayOutputStream()
            assertThrows(ProtocolException::class.java) { DeviceWebSocket.server(text.byteInputStream(), out) }
            assertEquals(0, out.size())
        }
    }

    @Test fun rejectsUnsafeTargetsBeforeWritingAndChecksActualServerAcceptance() {
        for ((authority, path) in listOf("bad\r\nX: y" to "/", "a@host" to "/", "host:0" to "/",
            "host/path" to "/", "host" to "/x\r\nX: y", "host" to "/%0d%0a", "host" to "/a?x",
            "host" to "/#x", "host" to "//other", "host" to "relative", "host" to "/x y")) {
            val out = ByteArrayOutputStream()
            assertThrows(ProtocolException::class.java) {
                DeviceWebSocket.client(bytes().inputStream(), out, authority, path)
            }
            assertEquals(0, out.size())
        }
        for ((from, to) in listOf("101 " to "200 ", "101 " to "1010 ", "websocket" to "h2c",
            "Connection: Upgrade" to "Connection: keep-alive", "Accept: " to "Accept: x",
            "Accept: " to "Accept: x\r\nSec-WebSocket-Accept: ", "Upgrade:" to "Sec-WebSocket-Protocol: x\r\nUpgrade:",
            "Upgrade:" to "Sec-WebSocket-Extensions: permessage-deflate\r\nUpgrade:")) {
            assertThrows(ProtocolException::class.java) { client { it.replace(from, to) } }
        }
    }

    @Test fun rejectsInvalidFramesAndNeverResumesAfterFailure() {
        for (bad in listOf(bytes(0x82, 1, 0), masked(0xc2), masked(0x81), masked(0x83), masked(0x80),
            masked(0x02) + masked(0x82), masked(0x09), masked(0x8b), bytes(0x89, 0xfe),
            bytes(0x82, 0xfe, 0, 125), bytes(0x82, 0xff) + ByteArray(8),
            bytes(0x82, 0xff, 128, 0, 0, 0, 0, 0, 0, 0), bytes(0x82, 0xff, 0, 0, 0, 0, 0, 16, 0, 1),
            masked(0x88, 0), masked(0x88, 3, 237), masked(0x88, 3, 247), masked(0x88, 7, 208))) {
            val ws = server(bad + masked(0x82, 42))
            assertThrows(ProtocolException::class.java) { ws.input.read() }
            assertThrows(IOException::class.java) { ws.input.read() }
            assertThrows(IOException::class.java) { ws.output.write(1) }
        }
        assertThrows(ProtocolException::class.java) { client(masked(0x82, 1)).input.read() }
        assertThrows(IOException::class.java) { server(masked(0x88, 3, 232, 0xc0, 0x80)).input.read() }
    }

    @Test fun limitsFragmentedMessagesAndFramesWithoutProgressAndDetectsTruncation() {
        val ws = client(bytes(2, 1, 42, 0x80, 127, 0, 0, 0, 0, 0, 16, 0, 0))
        assertEquals(42, ws.input.read())
        assertThrows(ProtocolException::class.java) { ws.input.read() }
        val many = ByteArrayOutputStream()
        many.write(bytes(2, 1, 42))
        repeat(1023) { many.write(bytes(0, 1, 42)) }
        many.write(bytes(0x80, 1, 42))
        val fragments = client(many.toByteArray()).input
        repeat(1024) { assertEquals(42, fragments.read()) }
        assertThrows(ProtocolException::class.java) { fragments.read() }
        val idle = ByteArray(200) { if (it % 2 == 0) 0x8a.toByte() else 0 }
        assertThrows(ProtocolException::class.java) { client(idle).input.read() }
        for (cut in listOf(bytes(), bytes(0x82), bytes(0x82, 0xfe, 1), bytes(0x82, 0x81, 0),
            bytes(0x82, 0x81, 0, 0, 0, 0), bytes(0x89, 0x81, 0, 0, 0, 0))) {
            assertThrows(EOFException::class.java) { server(cut).input.read() }
        }
    }

    @Test fun partialOutputFailureDisablesBothDirections() {
        val out = object : ByteArrayOutputStream() {
            var cut = false
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (!cut) return super.write(b, off, len)
                super.write(b, off, 1)
                throw IOException()
            }
        }
        val ws = server(masked(0x82, 1), out)
        out.cut = true
        assertThrows(IOException::class.java) { ws.output.write(42) }
        out.cut = false
        assertThrows(IOException::class.java) { ws.output.write(43) }
        assertThrows(IOException::class.java) { ws.input.read() }
        assertArrayEquals(bytes(0x82), out.toByteArray())
    }
}
