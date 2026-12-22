package app.yoshisumi.kakushi

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

private fun X509Certificate.devicePin() =
    MessageDigest.getInstance("SHA-256").digest(publicKey.encoded).hexText()

// Both peers prove possession of a dedicated signing key during TLS. No app
// secret, raw private key, certificate path or TLS session is shared by peers.
internal class DeviceIdentity(private val key: PrivateKey, private val certificate: X509Certificate) {
    val pin = certificate.devicePin()
    private val keys = object : X509ExtendedKeyManager() {
        override fun chooseEngineServerAlias(type: String, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseServerAlias(type, issuers, null)
        override fun chooseEngineClientAlias(types: Array<out String>, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseClientAlias(types, issuers, null)
        override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?) =
            if (type == "EC") "device" else null
        override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
            if ("EC" in types) "device" else null
        override fun getServerAliases(type: String, issuers: Array<out Principal>?) =
            if (type == "EC") arrayOf("device") else null
        override fun getClientAliases(type: String, issuers: Array<out Principal>?) = getServerAliases(type, issuers)
        override fun getCertificateChain(alias: String?) = if (alias == "device") arrayOf(certificate) else null
        override fun getPrivateKey(alias: String?) = if (alias == "device") key else null
    }

    fun secure(input: InputStream, output: OutputStream, server: Boolean, accept: (String) -> Boolean): DeviceChannel {
        // Use a fresh context for each connection. An invitation, a changed
        // trust decision or a revoked device must never resume an old session.
        var verifiedPin: String? = null
        // Inner TLS is a closed set of self-signed device identities, not
        // Web PKI. Pin the leaf key and verify its signature and validity.
        // Outer HTTPS separately uses the platform trust store and hostname.
        @android.annotation.SuppressLint("CustomX509TrustManager")
        val verifier = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>, auth: String) = verify(chain, true)
            override fun checkServerTrusted(chain: Array<out X509Certificate>, auth: String) = verify(chain, false)
            private fun verify(chain: Array<out X509Certificate>, client: Boolean) {
                val leaf = chain.singleOrNull() ?: throw CertificateException()
                if (server != client || leaf.publicKey !is ECPublicKey ||
                    leaf.subjectX500Principal != leaf.issuerX500Principal) throw CertificateException()
                val fingerprint = leaf.devicePin()
                if (fingerprint == pin || (verifiedPin != null && verifiedPin != fingerprint) || !accept(fingerprint)) {
                    throw CertificateException()
                }
                leaf.checkValidity()
                try {
                    leaf.verify(leaf.publicKey)
                } catch (_: GeneralSecurityException) {
                    throw CertificateException()
                }
                verifiedPin = fingerprint
            }
        }
        val tls = SSLContext.getInstance("TLS")
        tls.init(arrayOf(keys), arrayOf(verifier), null)
        val engine = tls.createSSLEngine().apply {
            useClientMode = !server
            if (server) needClientAuth = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        }
        val streams = DeviceTls(engine, input, output)
        engine.beginHandshake()
        streams.handshake()
        val session = engine.session
        val peer = (session.peerCertificates.singleOrNull() as? X509Certificate)?.devicePin()
        // Also reject a server that never asked the client for its certificate.
        if (peer == null || peer != verifiedPin || session.localCertificates?.singleOrNull() != certificate) {
            throw SSLHandshakeException("Mutual device authentication required")
        }
        return DeviceChannel(streams.input, streams.output, peer)
    }
}

// One sequential, length-framed request and response. The caller owns the
// transport, deadlines and close; no read waits for a TLS shutdown exchange.
internal class DeviceChannel(val input: InputStream, val output: OutputStream, val peerPin: String)

private const val TLS_FRAGMENT = 16 * 1024
private const val TLS_BUFFER = 2 * TLS_FRAGMENT

private class DeviceTls(
    private val engine: SSLEngine,
    private val source: InputStream,
    private val sink: OutputStream,
) {
    // Keep unread ciphertext and plaintext in read mode between operations.
    private val incoming = ByteBuffer.allocate(TLS_BUFFER).apply { flip() }
    private val outgoing = ByteBuffer.allocate(TLS_BUFFER)
    private val plain = ByteBuffer.allocate(TLS_BUFFER).apply { flip() }
    private val empty = ByteBuffer.allocate(0)
    private var idleSteps = 0
    private var controlBytes = 0

    // Bound both engine-only transitions and runs of control records without
    // application data. A fragmented transport read is not a stalled engine.
    private fun progress(wireBytes: Int, appBytes: Int) {
        idleSteps = if (wireBytes == 0 && appBytes == 0) idleSteps + 1 else 0
        controlBytes = if (appBytes == 0) controlBytes + wireBytes else 0
        if (idleSteps > 32 || controlBytes > 256 * 1024) throw SSLException("TLS made no application progress")
    }

    // Re-enter after each application operation: TLS 1.3 NewSessionTicket
    // can consume a record and schedule a task without producing any plaintext.
    fun handshake() {
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> {
                    progress(0, 0)
                    val task = engine.delegatedTask ?: throw SSLException("Missing TLS task")
                    task.run()
                }
                HandshakeStatus.NEED_WRAP -> {
                    wrap(empty)
                    sink.flush()
                }
                HandshakeStatus.NEED_UNWRAP -> if (!unwrap()) throw EOFException("Incomplete TLS handshake")
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> return
                else -> throw SSLException("Unsupported TLS state")
            }
        }
    }

    private fun wrap(data: ByteBuffer) {
        outgoing.clear()
        val result = engine.wrap(data, outgoing)
        if (result.status != Status.OK) throw SSLException("TLS wrap: ${result.status}")
        val size = outgoing.position()
        progress(size, result.bytesConsumed())
        if (size > 0) sink.write(outgoing.array(), 0, size)
    }

    private fun fill(): Boolean {
        incoming.compact()
        if (!incoming.hasRemaining()) throw SSLException("Oversized TLS record")
        val count = source.read(incoming.array(), incoming.position(), incoming.remaining())
        if (count == 0) throw SSLException("Empty transport read")
        if (count > 0) incoming.position(incoming.position() + count)
        incoming.flip()
        return count > 0
    }

    private fun unwrap(): Boolean {
        if (plain.hasRemaining()) throw SSLException("Unexpected interleaved application data")
        if (engine.isInboundDone || (!incoming.hasRemaining() && !fill())) return false
        val before = engine.handshakeStatus
        plain.clear()
        val result = engine.unwrap(incoming, plain)
        plain.flip()
        when (result.status) {
            Status.OK -> Unit
            Status.CLOSED -> return plain.hasRemaining()
            Status.BUFFER_UNDERFLOW -> if (!plain.hasRemaining() && result.handshakeStatus == before) {
                if (result.bytesConsumed() > 0) progress(result.bytesConsumed(), 0)
                if (!fill()) throw EOFException("Truncated TLS record")
                return true
            }
            else -> throw SSLException("TLS unwrap: ${result.status}")
        }
        progress(result.bytesConsumed(), plain.remaining())
        return true
    }

    private fun readable(): Boolean {
        while (!plain.hasRemaining()) {
            if (!unwrap()) return false
            handshake()
        }
        return true
    }

    val input: InputStream = object : InputStream() {
        override fun available() = plain.remaining()
        override fun read() = if (readable()) plain.get().toInt() and 255 else -1
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off > bytes.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (!readable()) return -1
            val count = minOf(len, plain.remaining())
            plain.get(bytes, off, count)
            return count
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun flush() = sink.flush()
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(bytes: ByteArray, off: Int, len: Int) {
            val data = ByteBuffer.wrap(bytes, off, len)
            val end = data.limit()
            while (data.position() < end) {
                // Older Android engines may copy the entire source passed to wrap.
                data.limit(data.position() + minOf(TLS_FRAGMENT, end - data.position()))
                wrap(data)
                handshake()
            }
        }
    }
}
