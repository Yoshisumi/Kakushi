package app.yoshisumi.kakushi

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64

// One reader and one writer. The caller owns the socket, deadline, HTTPS
// verification and inner mutual TLS. Only opt-in reverse proxies may upgrade.
internal class DeviceWebSocket private constructor(
    private val source: DataInputStream, private val sink: OutputStream, private val client: Boolean,
) {
    companion object {
        private const val BINARY = 2
        private const val CLOSE = 8
        private const val PING = 9
        private const val PONG = 10
        private const val CHUNK = 16 * 1024
        private const val MAX_MESSAGE = 1024 * 1024
        private const val MAX_FRAGMENTS = 1024
        private const val MAX_FRAMES_PER_READ = 64
        private val random = SecureRandom()
        private val fieldName = Regex("[a-z0-9-]+")
        private val forbidden = setOf("origin", "content-length", "transfer-encoding", "te", "trailer", "expect")
        private val requestFields = setOf("sec-websocket-key", "sec-websocket-version")
        private val responseFields = setOf("sec-websocket-accept")
        private const val UPGRADE = "Upgrade: websocket\r\nConnection: Upgrade\r\n"

        private fun invalid(): Nothing = throw ProtocolException("Invalid WebSocket")
        private fun verify(ok: Boolean) { if (!ok) invalid() }

        // RFC 6455 §4.2.2 requires SHA-1 for this handshake echo. It authenticates no peer.
        private fun accept(key: String): String {
            val bytes = (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray()
            return Base64.encode(MessageDigest.getInstance("SHA-1").digest(bytes))
        }

        private fun validateTarget(authority: String, path: String) {
            verify(authority.length in 1..512 && path.length in 1..2048 &&
                authority.all { it in '!'..'~' } && '%' !in authority && !authority.endsWith(':') &&
                path.all { it in '!'..'~' } && path.startsWith('/') && !path.startsWith("//"))
            val uri = try { URI("https://$authority$path") } catch (_: URISyntaxException) { invalid() }
            verify(uri.rawAuthority == authority && uri.host != null && uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port in 1..65535) && uri.rawPath == path &&
                uri.path.none { it.isISOControl() || it == '\\' })
        }

        // Keep this same buffered stream for frames: a proxy can coalesce the
        // last CRLF and the first frame in a single read.
        private fun DataInputStream.upgrade(client: Boolean): Pair<String, Map<String, String>> {
            var budget = 16 * 1024
            fun next(): Int {
                verify(--budget >= 0)
                return readUnsignedByte()
            }
            fun line() = buildString {
                while (true) {
                    val c = next()
                    if (c == 13) {
                        verify(next() == 10)
                        break
                    }
                    verify(length < 4096 && (c == 9 || c in 32..126))
                    append(c.toChar())
                }
            }
            val start = line()
            val headers = mutableMapOf<String, String>()
            val allowed = if (client) responseFields else requestFields
            while (true) {
                val field = line()
                if (field.isEmpty()) break
                val colon = field.indexOf(':')
                verify(colon > 0 && headers.size < 64)
                val name = field.substring(0, colon).lowercase()
                verify(fieldName.matches(name) && name !in headers && name !in forbidden &&
                    (!name.startsWith("sec-websocket-") || name in allowed))
                headers[name] = field.substring(colon + 1).trim()
            }
            val tokens = headers["connection"].orEmpty().lowercase().split(',', limit = 3).map { it.trim() }
            verify(headers["upgrade"].equals("websocket", ignoreCase = true) && "upgrade" in tokens &&
                (tokens.size == 1 || tokens.size == 2 && "keep-alive" in tokens))
            return start to headers
        }

        fun client(input: InputStream, output: OutputStream, authority: String, path: String): DeviceWebSocket {
            validateTarget(authority, path)
            val key = Base64.encode(ByteArray(16).also { random.nextBytes(it) })
            output.write(("GET $path HTTP/1.1\r\nHost: $authority\r\n$UPGRADE" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").encodeToByteArray())
            output.flush()
            val source = DataInputStream(input.buffered())
            val (status, headers) = source.upgrade(client = true)
            verify(status.startsWith("HTTP/1.1 101 ") && headers["sec-websocket-accept"] == accept(key))
            return DeviceWebSocket(source, output, client = true)
        }

        fun server(input: InputStream, output: OutputStream): DeviceWebSocket {
            val source = DataInputStream(input.buffered())
            val (request, headers) = source.upgrade(client = false)
            val parts = request.split(' ', limit = 4)
            verify(parts.size == 3 && parts[0] == "GET" && parts[2] == "HTTP/1.1" &&
                headers["sec-websocket-version"] == "13")
            validateTarget(headers["host"].orEmpty(), parts[1])
            val key = headers["sec-websocket-key"].orEmpty()
            verify(key.length == 24)
            val nonce = try { Base64.decode(key) } catch (_: IllegalArgumentException) { invalid() }
            verify(nonce.size == 16 && Base64.encode(nonce) == key)
            output.write(("HTTP/1.1 101 Switching Protocols\r\n$UPGRADE" +
                "Sec-WebSocket-Accept: ${accept(key)}\r\n\r\n").encodeToByteArray())
            output.flush()
            return DeviceWebSocket(source, output, client = false)
        }
    }

    @Volatile private var failed = false
    private var closeSent = false
    private val outgoing = ByteArray(CHUNK + 8)
    private val sendMask = ByteArray(4)

    // A partial read or write loses framing; never resume on the same connection.
    private inline fun <T> transfer(block: () -> T): T {
        if (failed) throw IOException("WebSocket unavailable")
        try { return block() } catch (e: IOException) {
            failed = true
            throw e
        }
    }

    private fun bounds(bytes: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
    }

    private fun mask(bytes: ByteArray, offset: Int, length: Int, key: ByteArray, position: Int = 0) {
        for (i in 0 until length) {
            bytes[offset + i] = (bytes[offset + i].toInt() xor key[(position + i) and 3].toInt()).toByte()
        }
    }

    // A reader replying to a ping must not interleave with a TLS record write.
    private fun send(op: Int, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        synchronized(outgoing) {
            if (closeSent && op == CLOSE) return
            if (closeSent && op == BINARY) throw IOException("WebSocket closed")
            transfer {
                outgoing[0] = (0x80 or op).toByte()
                outgoing[1] = ((if (client) 0x80 else 0) or minOf(length, 126)).toByte()
                var start = 2
                if (length >= 126) {
                    outgoing[start++] = (length ushr 8).toByte()
                    outgoing[start++] = length.toByte()
                }
                if (client) {
                    random.nextBytes(sendMask)
                    sendMask.copyInto(outgoing, start)
                    start += 4
                }
                bytes.copyInto(outgoing, start, offset, offset + length)
                if (client) mask(outgoing, start, length, sendMask)
                sink.write(outgoing, 0, start + length)
                if (op != BINARY) sink.flush()
                if (op == CLOSE) closeSent = true
            }
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            bounds(b, off, len)
            var offset = off
            while (offset < off + len) {
                val size = minOf(CHUNK, off + len - offset)
                send(BINARY, b, offset, size)
                offset += size
            }
        }
        override fun flush() = synchronized(outgoing) { transfer { sink.flush() } }
        override fun close() = send(CLOSE, ByteArray(0))
    }

    val input: InputStream = object : InputStream() {
        private val one = ByteArray(1)
        private val key = ByteArray(4)
        private var position = 0
        private var remaining = 0
        private var fragments = 0
        private var messageBytes = 0
        private var closed = false

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            bounds(b, off, len)
            if (len == 0) return 0
            return transfer {
                // Control frames and empty fragments must not keep a read alive indefinitely.
                var frames = 0
                while (remaining == 0) {
                    if (closed) return -1
                    verify(frames++ < MAX_FRAMES_PER_READ)
                    nextFrame()
                }
                val size = source.read(b, off, minOf(len, remaining))
                if (size <= 0) throw EOFException()
                if (!client) mask(b, off, size, key, position)
                position += size
                remaining -= size
                size
            }
        }

        private fun nextFrame() {
            val first = source.readUnsignedByte()
            val second = source.readUnsignedByte()
            val fin = first and 0x80 != 0
            val op = first and 15
            val small = second and 127
            val masked = second and 0x80 != 0
            verify(first and 0x70 == 0 && masked != client)
            if (op >= CLOSE) verify(fin && op <= PONG && small <= 125)
            else verify(op == (if (fragments == 0) BINARY else 0))
            val length = when (small) {
                126 -> source.readUnsignedShort().also { verify(it >= 126) }
                127 -> source.readLong().also { verify(it in 65536L..MAX_MESSAGE.toLong()) }.toInt()
                else -> small
            }
            if (op < CLOSE) verify(fragments < MAX_FRAGMENTS && messageBytes + length <= MAX_MESSAGE)
            if (masked) source.readFully(key)
            if (op < CLOSE) {
                fragments = if (fin) 0 else fragments + 1
                messageBytes = if (fin) 0 else messageBytes + length
                remaining = length
                position = 0
                return
            }
            val data = ByteArray(length)
            source.readFully(data)
            if (masked) mask(data, 0, length, key)
            when (op) {
                PING -> send(PONG, data)
                CLOSE -> {
                    verify(length != 1)
                    if (length >= 2) {
                        val code = ((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255)
                        verify(code in 1000..1003 || code in 1007..1014 || code in 3000..4999)
                        data.decodeToString(startIndex = 2, throwOnInvalidSequence = true)
                    }
                    send(CLOSE, data)
                    closed = true
                }
            }
        }
    }
}
