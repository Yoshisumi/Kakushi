package app.yoshisumi.kakushi

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal const val INVITE_LIFETIME = 300_000L
internal const val PAIR_PORT = 42570
internal const val DEVICE_LIMIT = 32
internal const val DEVICE_FRAME = 256 * 1024
private val completePin = Regex("[0-9a-f]{64}")
private val shortPin = Regex("[0-9a-f]{16}")
private val digits = Regex("[0-9]{8}")
private val ticket = Regex("[0-9a-f]{32}")
private val localIp = Regex("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}")
private val random by lazy { SecureRandom() }

internal fun ByteArray.hexText(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal fun String.displayPin() = take(16).uppercase().chunked(4).joinToString(" ")
internal fun deviceName(raw: String) = raw.filter {
    it.isLetterOrDigit() || it in " ._()-"
}.take(48).trim().ifEmpty { "Kakushi" }

// Bare endpoints must be canonical on-link RFC 1918 addresses. Public
// transports are explicitly selected; never downgrade from HTTPS to TCP.
internal class PairAddress private constructor(
    val text: String, val host: String, val port: Int, val address: Inet4Address?, val proxy: URI?,
) {
    val webSocket get() = proxy?.scheme == "https"

    fun reachableFrom(local: Inet4Address, prefix: Int): Boolean {
        val other = address ?: return false
        if (prefix !in 8..30 || !local.isSiteLocalAddress || local == other) return false
        fun Inet4Address.number() = this.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 255) }
        val host = -1 ushr prefix
        val remote = other.number()
        return (local.number() xor remote) and host.inv() == 0 && remote and host != 0 && remote and host != host
    }

    companion object {
        fun local(ip: String, port: Int): PairAddress {
            require(port in 1024..65535 && localIp.matches(ip))
            val bytes = ip.split('.').map { it.toInt().also { part -> require(part in 0..255) }.toByte() }
            val address = InetAddress.getByAddress(bytes.toByteArray()) as Inet4Address
            require(address.isSiteLocalAddress && address.hostAddress == ip)
            return PairAddress("$ip:$port", ip, port, address, null)
        }

        fun parse(raw: String): PairAddress {
            require(raw.length in 9..400 && raw.all { it in '!'..'~' })
            if ("://" !in raw) {
                return local(raw.substringBefore(':'), raw.substringAfter(':').toInt()).also { require(it.text == raw) }
            }
            val uri = URI(raw).parseServerAuthority()
            val name = requireNotNull(uri.host)
            require(name.length <= 253 && '%' !in name && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null &&
                uri.rawAuthority == name + if (uri.port == -1) "" else ":${uri.port}")
            require(uri.scheme == "https" || uri.scheme == "tcp" && uri.rawPath.isEmpty())
            require(uri.rawPath.matches(Regex("[a-zA-Z0-9._~/-]*")) &&
                uri.rawPath.split('/').none { it == ".." || it == "." } && "//" !in uri.rawPath)
            val port = if (uri.scheme == "https" && uri.port == -1) 443 else uri.port
            require(port in 1..65535)
            return PairAddress(raw, name.removeSurrounding("[", "]"), port, null, uri)
        }
    }
}

internal class PairTarget private constructor(
    val endpoint: PairAddress, val pin: String, val code: String, val nonce: String,
) {
    init {
        require(digits.matches(code))
        require(if (nonce.isEmpty()) shortPin.matches(pin) else ticket.matches(nonce) && completePin.matches(pin))
    }

    // Secrets live in the fragment, never the routing portion or a saved
    // activity argument. Opening a link always requires a user gesture.
    fun link(): String {
        check(nonce.isNotEmpty())
        return "kakushi://pair/#${endpoint.text}!$pin!$nonce!$code"
    }

    companion object {
        fun issue(endpoint: PairAddress, pin: String): PairTarget = PairTarget(
            endpoint, pin, random.nextInt(100_000_000).toString().padStart(8, '0'),
            ByteArray(16).also { random.nextBytes(it) }.hexText(),
        )
        fun manual(address: String, pin: String, code: String) = PairTarget(
            PairAddress.parse(address.trim()), pin.replace(" ", "").lowercase(), code.trim(), "",
        )
        fun parse(raw: String): PairTarget? = runCatching {
            require(raw.length <= 540)
            val fields = raw.removePrefix("kakushi://pair/#").split('!')
            require(fields.size == 4 && fields[2].isNotEmpty())
            PairTarget(PairAddress.parse(fields[0]), fields[1], fields[3], fields[2])
                .also { require(it.link() == raw) }
        }.getOrNull()
    }
}

internal class DevicePeer(
    val pin: String, val name: String, val endpoint: PairAddress?, val fullAccess: Boolean = false,
) {
    init {
        require(completePin.matches(pin) && name == deviceName(name) && (!fullAccess || endpoint == null))
    }
    // Directions are independent. Inviting someone never grants the inverse
    // permission, even if the same two phones have already paired in reverse.
    val id get() = (if (endpoint == null) "in:" else "out:") + pin
}

internal class PairInvite(val target: PairTarget, val deadline: Long)
internal class PairApproval(val invite: PairInvite, val peer: DevicePeer) {
    val accepted = CompletableDeferred<Boolean>()
    val marker = Any()
}

// Only one offer, one attempt budget and one confirmation for all entry
// methods. The service owns the monotonic deadline, not the countdown UI.
internal class PairGate(private val clock: () -> Long) {
    private val current = MutableStateFlow<PairInvite?>(null)
    private val pending = MutableStateFlow<PairApproval?>(null)
    private val failed = MutableStateFlow(false)
    private var awaitingGrant: Any? = null
    val invite = current.asStateFlow()
    val approval = pending.asStateFlow()
    val pairFailed = failed.asStateFlow()
    private var failures = 0

    @Synchronized fun issue(target: PairTarget) {
        cancel()
        failed.value = false
        failures = 0
        current.value = PairInvite(target, clock() + INVITE_LIFETIME)
    }

    @Synchronized fun cancel() {
        awaitingGrant = null
        current.value = null
        pending.value?.accepted?.complete(false)
        pending.value = null
    }

    @Synchronized fun active(): Boolean {
        val offer = current.value ?: return false
        if (clock() >= offer.deadline) cancel()
        return current.value != null
    }

    @Synchronized fun claim(peer: DevicePeer, code: String, nonce: String): PairApproval? {
        if (!active() || pending.value != null || peer.endpoint != null) return null
        val offer = checkNotNull(current.value)
        val expected = offer.target
        if (peer.pin == expected.pin || !digits.matches(code) ||
            !MessageDigest.isEqual(code.toByteArray(), expected.code.toByteArray()) ||
            nonce.isNotEmpty() && nonce != expected.nonce) {
            if (++failures >= 5) cancel()
            return null
        }
        return PairApproval(offer, peer).also { pending.value = it }
    }

    @Synchronized fun decide(attempt: PairApproval, allow: Boolean): Boolean {
        if (!active() || pending.value !== attempt) return false
        pending.value = null
        current.value = null
        // Track only this approval's identity, never the consumed invitation.
        if (allow) awaitingGrant = attempt.marker
        val completed = attempt.accepted.complete(allow)
        if (!completed && awaitingGrant === attempt.marker) awaitingGrant = null
        return completed
    }

    @Synchronized fun finish(attempt: PairApproval, granted: Boolean) {
        if (awaitingGrant !== attempt.marker) return
        awaitingGrant = null
        // Listener shutdown calls cancel(); keep the result until the next issue().
        failed.value = !granted
    }
}

// A local tap alone cannot grant access to a phone that disconnected while
// waiting. The controller must first save its outbound record and acknowledge
// on the same authenticated stream. Only the receiving side confers authority.
internal suspend fun DeviceChannel.confirmPairing(allowed: Boolean, name: String, grant: suspend () -> Unit) {
    val reply = DataOutputStream(output)
    reply.writeBoolean(allowed)
    if (allowed) reply.writeUTF(name)
    reply.flush()
    if (!allowed) return
    check(DataInputStream(input).readUnsignedByte() == 1)
    currentCoroutineContext().ensureActive()
    try {
        grant()
    } catch (error: Exception) {
        // False after the controller's acknowledgement is an explicit refusal
        // to commit. EOF instead leaves the receiver's final state unknown.
        runCatching { reply.writeBoolean(false); reply.flush() }
        throw error
    }
    reply.writeBoolean(true)
    reply.flush()
}

internal class PairReceiptMissing : Exception()

internal suspend fun DeviceChannel.requestPairing(target: PairTarget, name: String, save: (DevicePeer) -> Unit) {
    val request = DataOutputStream(output)
    request.writeInt(JOIN_DEVICE)
    request.writeUTF(target.code)
    request.writeUTF(target.nonce)
    request.writeUTF(name)
    request.flush()
    val reply = DataInputStream(input)
    check(reply.readUnsignedByte() == 1)
    val peer = DevicePeer(peerPin, deviceName(reply.readUTF()), target.endpoint)
    currentCoroutineContext().ensureActive()
    save(peer)
    currentCoroutineContext().ensureActive()
    val receipt = try {
        request.writeBoolean(true)
        request.flush()
        reply.readUnsignedByte()
    } catch (_: java.io.IOException) {
        throw PairReceiptMissing()
    }
    check(receipt == 1)
}

internal fun DataInputStream.deviceFrame(limit: Int = DEVICE_FRAME): JSONObject {
    val length = readInt()
    require(length in 2..limit)
    val bytes = ByteArray(length)
    readFully(bytes)
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    // JSONObject on Android is recursive and accepts extensions (comments,
    // single quotes). Bound structural depth before invoking either parser.
    var depth = 0
    var quoted = false
    var escape = false
    for ((index, c) in text.withIndex()) {
        if (escape) escape = false
        else if (quoted && c == '\\') escape = true
        else if (c == '"') quoted = !quoted
        else if (!quoted) when (c) {
            '{', '[' -> require(++depth <= 12)
            '}', ']' -> require(--depth > 0 || depth == 0 && index == text.lastIndex)
            '/', '#', '\\', '\'' -> throw IllegalArgumentException()
        }
    }
    require(!quoted && depth == 0 && text.first() == '{' && text.last() == '}')
    return JSONObject(text)
}

internal fun DataOutputStream.deviceFrame(data: JSONObject, limit: Int = DEVICE_FRAME) {
    val bytes = data.toString().encodeToByteArray()
    require(bytes.size in 2..limit)
    writeInt(bytes.size)
    write(bytes)
    flush()
}
