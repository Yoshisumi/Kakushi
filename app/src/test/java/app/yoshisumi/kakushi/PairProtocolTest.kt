package app.yoshisumi.kakushi

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PairProtocolTest {
    private val local = PairAddress.local("192.168.88.2", PAIR_PORT)
    private val fingerprint = ByteArray(32) { it.toByte() }.hexText()
    private val target = PairTarget.issue(local, fingerprint)
    private val peer = DevicePeer(fingerprint.reversed(), "phone", null)
    private var now = 40L
    private val gate = PairGate { now }.apply { issue(target) }

    @Test fun privateLanHasToBeOnTheSameSubnet() {
        val here = requireNotNull(local.address)
        assertTrue(PairAddress.parse("192.168.88.14:6000").reachableFrom(here, 24))
        assertFalse(local.reachableFrom(here, 24))
        for (end in listOf("88.0", "88.255", "89.2")) {
            assertFalse(PairAddress.parse("192.168.$end:6000").reachableFrom(here, 24))
        }
        for (str in listOf("8.8.8.8:4000", "example.org:3000", "127.0.0.1:2048", "10.00.0.1:3000",
            "10.0.0.1:65536", "10.0.0.1:1023", "192.168.0.1:04000", "10.0.0.1:8000:1")) {
            assertTrue(runCatching { PairAddress.parse(str) }.isFailure)
        }
    }

    @Test fun publicEndpointsRequireExplicitSchemeAndSafePath() {
        val wss = PairAddress.parse("https://proxy.example:8443/kakushi/control")
        assertTrue(wss.webSocket)
        assertEquals("/kakushi/control", wss.proxy!!.rawPath)
        assertEquals(8443, wss.port)
        assertEquals(443, PairAddress.parse("https://proxy.example").port)
        assertFalse(PairAddress.parse("tcp://proxy.example:4010").webSocket)
        for (str in listOf("http://proxy.example/", "tcp://proxy.example", "https://u@proxy.example/",
            "https://proxy.example/a/../b", "https://proxy.example/a%2fb", "https://proxy.example/?key",
            "https://proxy.example/#fragment", "tcp://proxy.example:443/p", "https://proxy.example:\n8",
            "https://proxy.example:0", "https://proxy.example:65536", "https:///relative")) {
            assertTrue(runCatching { PairAddress.parse(str) }.isFailure)
        }
    }

    @Test fun allTransportsShareOneCodeForLinkAndQrAndSupportManualEntry() {
        for (raw in listOf(local.text, "tcp://proxy.example:4526", "https://proxy.example/kakushi")) {
            val offer = PairTarget.issue(PairAddress.parse(raw), fingerprint)
            val bits = QRCodeWriter().encode(offer.link(), BarcodeFormat.QR_CODE, 512, 512)
            val pixels = IntArray(bits.width * bits.height) { if (bits[it % bits.width, it / bits.width]) 0xff000000.toInt() else -1 }
            val scan = checkNotNull(decodeQr(bits.width, bits.height, pixels))
            val parsed = checkNotNull(PairTarget.parse(scan))
            assertTrue(offer.code == parsed.code && offer.pin == parsed.pin && offer.nonce == parsed.nonce)
            assertEquals(raw, parsed.endpoint.text)
            val manual = PairTarget.manual(raw, fingerprint.displayPin(), offer.code)
            assertTrue(fingerprint.startsWith(manual.pin) && manual.nonce.isEmpty())
            assertTrue(runCatching { manual.link() }.isFailure)
            assertFalse(offer.toString().contains(offer.code))
        }
    }

    @Test fun rejectMalformedOrUntrustedLinksWithoutConnecting() {
        val url = target.link()
        for (candidate in listOf(url + "#", url + "!", " " + url, url.replace("pair/", "pair/x"),
            url.replace("kakushi:", "http:"), url.replace(target.nonce, ""), url.dropLast(1),
            url.replace(fingerprint, fingerprint.take(16)), url.replace("192.168", "127.0"))) {
            assertNull(PairTarget.parse(candidate))
        }
    }

    @Test fun expiryIsAbsoluteEvenIfRequestIsPending() = runBlocking {
        now += INVITE_LIFETIME - 1
        val request = checkNotNull(gate.claim(peer, target.code, target.nonce))
        now++
        assertFalse(gate.decide(request, true))
        assertFalse(request.accepted.await())
        gate.finish(request, false)
        assertFalse(gate.pairFailed.value)
        assertFalse(gate.active())
        assertNull(gate.claim(peer, target.code, ""))
    }

    private fun approve(): PairApproval {
        val attempt = checkNotNull(gate.claim(peer, target.code, target.nonce))
        assertTrue(gate.decide(attempt, true))
        assertFalse(gate.pairFailed.value)
        return attempt
    }

    @Test fun disconnectBeforeReceiptReportsFailureUntilNextInvitation() = runBlocking {
        val attempt = approve()
        val channel = DeviceChannel(byteArrayOf().inputStream(), ByteArrayOutputStream(), peer.pin)
        var granted = false
        val error = runCatching {
            channel.confirmPairing(attempt.accepted.await(), "receiver") { granted = true }
        }.exceptionOrNull()
        gate.finish(attempt, granted)
        assertTrue(error is java.io.EOFException)
        assertFalse(granted)
        gate.cancel() // Automatic listener shutdown.
        assertTrue(gate.pairFailed.value)
        gate.issue(target)
        assertFalse(gate.pairFailed.value)
    }

    @Test fun finalReplyDisconnectAfterGrantIsSilent() = runBlocking {
        val attempt = approve()
        var granted = false
        val output = object : ByteArrayOutputStream() {
            override fun flush() { if (granted) throw java.io.IOException() }
        }
        val channel = DeviceChannel(byteArrayOf(1).inputStream(), output, peer.pin)
        val error = runCatching {
            channel.confirmPairing(attempt.accepted.await(), "receiver") { granted = true }
        }.exceptionOrNull()
        gate.finish(attempt, granted)
        assertTrue(error is java.io.IOException)
        assertTrue(granted)
        assertFalse(gate.pairFailed.value)
    }

    @Test fun staleCompletionCannotMaskFailedReauthorizationOfSamePeer() {
        val old = approve()
        gate.issue(target)
        val latest = approve()
        gate.finish(old, false)
        assertFalse(gate.pairFailed.value)
        gate.finish(latest, false)
        gate.finish(old, true)
        assertTrue(gate.pairFailed.value)
    }

    @Test fun rejectedCancelledAndUnapprovedAttemptsAreSilent() {
        val rejected = checkNotNull(gate.claim(peer, target.code, ""))
        assertTrue(gate.decide(rejected, false))
        gate.finish(rejected, false)
        assertFalse(gate.pairFailed.value)
        gate.issue(target)
        val pending = checkNotNull(gate.claim(peer, target.code, ""))
        gate.finish(pending, false)
        assertFalse(gate.pairFailed.value)
        gate.cancel()
        gate.finish(pending, false)
        assertFalse(gate.pairFailed.value)
        gate.issue(target)
        val approved = approve()
        gate.cancel()
        gate.finish(approved, false)
        assertFalse(gate.pairFailed.value)
    }

    @Test fun oneApprovalConsumesBothRepresentations() = runBlocking {
        val request = checkNotNull(gate.claim(peer, target.code, ""))
        assertNull(gate.claim(peer, target.code, target.nonce))
        assertTrue(gate.decide(request, true))
        assertTrue(request.accepted.await())
        assertNull(gate.claim(peer, target.code, target.nonce))
        assertFalse(gate.decide(request, true))
    }

    @Test fun fiveFailuresInvalidateTheWholeInvitation() {
        repeat(4) { assertNull(gate.claim(peer, target.code, "invalid")) }
        assertTrue(gate.active())
        assertNull(gate.claim(peer, "", ""))
        assertNull(gate.claim(peer, target.code, target.nonce))
        assertFalse(gate.active())
    }

    @Test fun replacingOfferInvalidatesAnAlreadyVisibleConfirmation() = runBlocking {
        val request = checkNotNull(gate.claim(peer, target.code, target.nonce))
        val replacement = PairTarget.issue(local, fingerprint)
        gate.issue(replacement)
        assertFalse(request.accepted.await())
        assertFalse(gate.decide(request, true))
        assertNull(gate.claim(peer, target.code, target.nonce))
        assertNotNull(gate.claim(peer, replacement.code, replacement.nonce))
    }

    @Test fun concurrentScansHaveOneWinner() {
        val count = AtomicInteger()
        val start = CountDownLatch(1)
        val jobs = List(16) { thread {
            start.await()
            if (gate.claim(peer, target.code, target.nonce) != null) count.incrementAndGet()
        } }
        start.countDown()
        jobs.forEach { it.join() }
        assertEquals(1, count.get())
    }

    @Test fun eachDirectionAndControllerHasItsOwnIdentity() {
        val out = DevicePeer(peer.pin, peer.name, local)
        val second = DevicePeer(fingerprint, peer.name, local)
        assertEquals(3, setOf(out.id, peer.id, second.id).size)
        assertEquals(out.id, DevicePeer(out.pin, "renamed", PairAddress.parse("https://x.example")).id)
        assertEquals("ab", deviceName("a\u202eb\n"))
        assertNull(gate.claim(out, target.code, target.nonce))
    }

    @Test fun revokingOneDirectionSurvivesReloadAndBrokenRecordsFailClosed() {
        val dir = java.nio.file.Files.createTempDirectory("device-list-").toFile()
        try {
            val file = dir.resolve("peers.json")
            val records = DeviceRecords(file)
            assertTrue(records.read().isEmpty())
            val out = DevicePeer(peer.pin, "controller", local)
            val other = DevicePeer(fingerprint, "tablet", null)
            records.write(listOf(peer, out, other))
            val saved = DeviceRecords(file).read()
            assertEquals(listOf(peer.id, out.id, other.id), saved.map { it.id })
            records.write(saved.filterNot { it.id == peer.id })
            assertEquals(listOf(out.id, other.id), records.read().map { it.id })
            assertThrows(IllegalArgumentException::class.java) { records.write(listOf(peer, peer)) }
            assertThrows(IllegalArgumentException::class.java) { records.write(List(DEVICE_LIMIT + 1) { peer }) }
            val broken = JSONArray(file.readText())
            broken.getJSONObject(0).remove("address")
            file.writeText(broken.toString())
            assertTrue(runCatching { records.read() }.isFailure)
        } finally { dir.deleteRecursively() }
    }

    @Test fun delayedPairAcknowledgementCannotUndoRevocationOrReplaceANewerRecord() {
        val other = DevicePeer(fingerprint, "tablet", null)
        val pending = DevicePeer(peer.pin, "again", null)
        val before = listOf(peer, other)
        val revoked = before.changedDevice(peer.id, null, peer)
        assertEquals(listOf(other), revoked)
        assertThrows(IllegalStateException::class.java) { revoked.changedDevice(peer.id, pending, peer) }
        val newer = revoked.changedDevice(peer.id, DevicePeer(peer.pin, peer.name, null), null)
        assertThrows(IllegalStateException::class.java) { newer.changedDevice(peer.id, pending, peer) }
        assertThrows(IllegalStateException::class.java) { newer.changedDevice(peer.id, pending, null) }
        assertEquals(listOf(other, pending), before.changedDevice(peer.id, pending, peer))
    }

    @Test fun framesRejectTruncationExcessiveDepthAndUnboundedLength() {
        fun read(size: Int, payload: String) = DataInputStream(ByteArrayOutputStream().apply {
            DataOutputStream(this).apply { writeInt(size); writeBytes(payload) }
        }.toByteArray().inputStream()).deviceFrame()
        for (size in listOf(-1, 0, 5, DEVICE_FRAME + 1, Int.MAX_VALUE)) {
            assertTrue(runCatching { read(size, "{}") }.isFailure)
        }
        val nested = "{\"a\":" + "[".repeat(5000) + "]".repeat(5000) + "}"
        assertTrue(runCatching { read(nested.length, nested) }.isFailure)
        assertTrue(runCatching { read(4, "{}{}") }.isFailure)
        val message = "{\"quoted\\\"[]#\": \"/\"}"
        assertEquals("/", read(message.length, message).getString("quoted\"[]#"))
        assertTrue(runCatching {
            DataOutputStream(ByteArrayOutputStream()).deviceFrame(JSONObject().put("data", "x".repeat(DEVICE_FRAME)))
        }.isFailure)
    }
}
