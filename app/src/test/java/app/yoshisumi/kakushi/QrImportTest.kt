package app.yoshisumi.kakushi

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class QrImportTest {
    // Sample the same frame and integer module rectangles as the Canvas at pixel centers.
    private fun qrPixels(matrix: BitMatrix, width: Int, height: Int, surface: Int): IntArray {
        val pixels = IntArray(width * height) { surface }
        renderQr(matrix, width, height, background = { radius ->
            val frame = RoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius)
            for (y in 0 until height) for (x in 0 until width) {
                if (Offset(x + .5f, y + .5f) in frame) pixels[y * width + x] = -1
            }
        }, module = { x, y, side ->
            for (row in y until y + side) {
                val start = row * width + x
                pixels.fill(0xff000000.toInt(), start, start + side)
            }
        })
        return pixels
    }

    @Test fun roundedCornersPreserveTheGridAndFourModuleClearanceEvenAtExactFit() {
        val surface = 0xff161616.toInt()
        val writer = QRCodeWriter()
        for (value in listOf("https://example.invalid/", "x".repeat(2800))) {
            val matrix = writer.encode(value, BarcodeFormat.QR_CODE, 0, 0)
            val n = matrix.width
            for ((width, height) in listOf(n to n, 2 * n to 2 * n, 280 to 239, 245 to 292)) {
                val pixels = qrPixels(matrix, width, height, surface)
                for (y in listOf(0, height - 1)) for (x in listOf(0, width - 1)) {
                    assertEquals(surface, pixels[y * width + x])
                }
                val reference = writer.encode(value, BarcodeFormat.QR_CODE, width, height)
                val (left, top, w, h) = reference.enclosingRectangle
                val quiet = 4 * (minOf(width, height) / n)
                for (y in 0 until height) for (x in 0 until width) {
                    val pixel = pixels[y * width + x]
                    if (pixel == surface) {
                        val dx = maxOf(left - x - .5f, x + .5f - left - w, 0f)
                        val dy = maxOf(top - y - .5f, y + .5f - top - h, 0f)
                        assertTrue(dx > 0 && dy > 0 && dx * dx + dy * dy >= quiet * quiet)
                    } else {
                        assertEquals(if (reference[x, y]) 0xff000000.toInt() else -1, pixel)
                    }
                }
            }
        }
    }

    @Test fun roundedSubscriptionCodeReadsOnLightAndDarkSurfaces() {
        val url = "https://example.invalid/测试?a=%2B%26&b=2"
        val code = shareProfileCode("example.invalid") { url } as ShareProfileResult.Code
        for (surface in listOf(0xff161616.toInt(), 0xfff5f5f5.toInt())) {
            for ((width, height) in listOf(280 to 280, 560 to 479)) {
                assertEquals(url, decodeQr(width, height, qrPixels(code.modules, width, height, surface)))
            }
        }
    }

    @Test fun exportedModulePatternMissedByThePhotoDetector() {
        val random = java.util.Random(79)
        val sample = buildString {
            append("test display sample ")
            repeat(153) { append('a' + random.nextInt(26)) }
        }
        for (width in listOf(244, 292, 488, 584)) {
            val qr = QRCodeWriter().encode(sample, BarcodeFormat.QR_CODE, width, width)
            val pixels = IntArray(width * width) { if (qr[it % width, it / width]) 0xff000000.toInt() else -1 }
            assertTrue(decodeQr(width, width, pixels) == sample)
            assertTrue(decodeQr(width, width, IntArray(pixels.size) { pixels[it] xor 0xffffff }) == sample)
        }
    }

    @Test fun pairingCodesRoundTripThroughTheImageReaderAtPhoneAndTvScale() {
        val pin = ByteArray(32) { it.toByte() }.hexText()
        for (endpoint in listOf("192.168.1.2:42570", "https://example.invalid/kakushi", "tcp://example.invalid:42570")) {
            val invite = PairTarget.issue(PairAddress.parse(endpoint), pin)
            val matrix = QRCodeWriter().encode(invite.link(), BarcodeFormat.QR_CODE, 0, 0)
            for (width in listOf(244, 292, 488, 584)) {
                val image = qrPixels(matrix, width, width, 0xfff5f5f5.toInt())
                val scanned = PairTarget.parse(checkNotNull(decodeQr(width, width, image)))
                assertTrue(scanned?.link() == invite.link())
            }
        }
    }

    @Test fun tvDatabaseScanOpensOnlyTheGeoDialogAndLeavesThePairingFormIntact() {
        val target = PairTarget.issue(PairAddress.local("192.168.1.2", 42571), ByteArray(32) { it.toByte() }.hexText())
        val matrix = QRCodeWriter().encode(target.geoLink(), BarcodeFormat.QR_CODE, 0, 0)
        val draft = PairDraft().apply { manual = true }
        for (width in listOf(212, 424)) {
            val pixels = qrPixels(matrix, width, width, 0xff161616.toInt())
            val decoded = checkNotNull(decodeQr(width, width, pixels))
            val live = QrLive()
            assertTrue(live.begin() && live.accept(decoded))
            assertTrue(draft.acceptScan(checkNotNull(live.take()).text))
            assertNull(live.take())
            assertTrue(draft.geo?.target?.geoLink() == target.geoLink())
            assertTrue(draft.manual && draft.link.isEmpty() && !draft.waiting && !draft.done)
            draft.geo = null
        }
        assertFalse(draft.acceptScan("invalid"))
        assertTrue(draft.acceptScan(target.link()))
        assertNull(draft.geo)
        assertTrue(!draft.manual && draft.link == target.link())
    }

    @Test fun typedSubscriptionBatchesAppendLikePastedBatchesAndKeepTheOriginalOnMismatch() = runBlocking {
        val draft = BatchImportDraft(this)
        val first = "https://a.invalid/1 https://a.invalid/2"
        draft.input.setTextAndPlaceCursorAtEnd(first)
        fun scan(value: String) {
            val request = checkNotNull(draft.beginQr(photo = false, parseBatch(draft.raw)))
            draft.receiveQr(request, value)
        }
        scan("socks5://example.invalid:1080")
        assertEquals(first, draft.raw)
        assertEquals(R.string.batch_qr_mixed, draft.inputIssue)
        scan("https://b.invalid/")
        assertEquals("$first\nhttps://b.invalid/", draft.raw)
        assertEquals(listOf(1, 1, 2), parseBatch(draft.raw).subscriptions.values.toList())
        assertNull(draft.inputIssue)

        draft.clearBatch()
        val full = (1..BATCH_SUBSCRIPTIONS).joinToString(" ") { "https://a.invalid/$it" }
        draft.input.setTextAndPlaceCursorAtEnd(full)
        assertNull(draft.beginQr(photo = true, parseBatch(draft.raw)))
        assertEquals(R.string.batch_limit, draft.inputIssue)
        assertEquals(full, draft.raw)
    }

    @Test fun addingAnIncompatibleCodeKeepsTheOriginalBatch() = runBlocking {
        val draft = BatchImportDraft(this)
        val subscription = "https://abc.invalid/"
        val link = "socks5://abc.invalid:80"
        for ((first, second) in listOf(subscription to link, link to subscription,
            "c29ja3M1Oi8vYWJjLmludmFsaWQ6ODA=" to link)) {
            draft.paste(first)
            draft.beginQr(false, parseBatch(first))?.let { draft.receiveQr(it, second) }
            assertEquals(first, draft.pasted)
            assertEquals(R.string.batch_qr_mixed, draft.inputIssue)
            assertTrue(draft.editable)
        }
        draft.paste(subscription)
        draft.receiveQr(checkNotNull(draft.beginQr(false, parseBatch(draft.raw))), "https://def.invalid/")
        assertEquals(2, parseBatch(draft.raw).count)
        assertNull(draft.inputIssue)
        val full = (1..32).joinToString("\n") { "https://abc.invalid/$it" }
        draft.paste(full)
        assertNull(draft.beginQr(true, parseBatch(draft.raw)))
        assertEquals(R.string.batch_limit, draft.inputIssue)
        assertEquals(full, draft.raw)
    }

    @Test fun editingClearsOnlyStaleFeedbackAndReattachingPreservesTheSameError() = runBlocking {
        val model = BatchImports(this)
        val draft = model.open()
        draft.input.setTextAndPlaceCursorAtEnd("ss://bad")
        draft.inputChanged()
        draft.finishQr(checkNotNull(draft.beginQr(true, parseBatch(draft.raw))), R.string.no_photo)
        model.open().inputChanged()
        assertEquals(R.string.no_photo, draft.inputIssue)
        draft.input.setTextAndPlaceCursorAtEnd("ss://edited")
        draft.inputChanged()
        assertNull(draft.inputIssue)
        val state = Dashboard().apply { phase = "idle" }
        assertTrue(draft.submit(state, parseBatch(draft.raw), {}) { throw InvalidNode(1) })
        coroutineContext.job.children.toList().joinAll()
        model.open().inputChanged()
        assertEquals(1, draft.feedback?.line)
        draft.input.setTextAndPlaceCursorAtEnd("https://new.invalid/")
        draft.inputChanged()
        assertNull(draft.feedback)
    }

    @Test fun everyPhotoPassStartsAtTheBeginningOfAFreshStreamAndClosesIt() {
        var opened = 0
        var closed = 0
        fun open() = object : java.io.InputStream() {
            init { assertEquals(opened, closed); opened++ }
            private var consumed = false
            override fun read() = if (consumed) -1 else 42.also { consumed = true }
            override fun close() { closed++ }
        }
        for (side in listOf(0, 128, 1536, 1537, 3073, 32_768, 32_769)) {
            val before = opened
            val sample = sampledPhoto(::open, {
                assertEquals(42, it.read())
                assertEquals(-1, it.read())
                side
            }) { stream, factor ->
                assertEquals(42, stream.read())
                factor
            }
            assertEquals(opened, closed)
            if (side in 1..32_768) {
                assertEquals(2, opened - before)
                val factor = checkNotNull(sample)
                assertTrue(factor * 1536 >= side && (factor == 1 || factor * 768 < side))
                assertEquals(0, factor and (factor - 1))
            } else {
                assertNull(sample)
                assertEquals(1, opened - before)
            }
        }
    }

    @Test fun scanCanFillWhileRebindingButNeverSubmitOrAffectAnotherRequest() = runBlocking {
        val model = BatchImports(this)
        val draft = model.open()
        val state = Dashboard().apply { phase = "idle" }
        val request = checkNotNull(draft.beginQr(photo = false, parseBatch(draft.raw)))
        assertFalse(request.launchOnce())
        assertFalse(draft.editable)
        assertNull(draft.beginQr(photo = true, parseBatch(draft.raw)))
        assertFalse(draft.continueWith(state) { error("overlap") })
        val value = "https://test.invalid"
        assertFalse(draft.submit(state, parseBatch(value), {}) { error("overlap") })
        state.phase = "checking"
        assertSame(draft, model.open())
        draft.receiveQr(request, " $value ")
        assertNull(request.step)
        assertTrue(draft.editable)
        assertEquals(value, draft.raw)
        assertNull(draft.inputIssue)
        assertFalse(draft.continueWith(state) { error("service not bound") })
        val next = checkNotNull(draft.beginQr(photo = false, parseBatch(draft.raw)))
        draft.receiveQr(request, "https://discard.invalid/")
        draft.finishQr(request, R.string.camera_error)
        assertSame(next, draft.qr)
        draft.receiveQr(next, "https://a.invalid\nhttps://b.invalid")
        assertEquals(R.string.invalid_qr, draft.inputIssue)
        assertEquals(value, draft.raw)
        state.phase = "idle"
        assertTrue(draft.continueWith(state) { assertEquals(value, draft.raw) })
    }

    @Test(timeout = 15_000) fun pictureReadAndResultSurviveReattachmentButNotExplicitClosure() = runBlocking {
        for (dismiss in listOf(false, true)) {
            val model = BatchImports(this)
            val draft = model.open()
            draft.paste("socks5://a.invalid:1080")
            val started = CompletableDeferred<Unit>()
            val resume = java.util.concurrent.CountDownLatch(1)
            val request = checkNotNull(draft.beginQr(photo = true, parseBatch(draft.raw)))
            assertFalse(request.claimPhoto())
            assertTrue(request.launchOnce())
            assertFalse(request.launchOnce())
            assertSame(request, model.open().qr)
            draft.decodePhoto(request) {
                started.complete(Unit)
                check(resume.await(8, java.util.concurrent.TimeUnit.SECONDS))
                "socks5://b.invalid:1080"
            }
            started.await()
            try {
                val restored = model.open()
                assertSame(draft, restored)
                assertFalse(restored.editable)
                assertFalse(request.launchOnce())
                restored.decodePhoto(request) { error("delivered twice") }
                if (dismiss) model.release(restored)
            } finally {
                resume.countDown()
            }
            coroutineContext.job.children.toList().joinAll()
            assertNull(draft.qr)
            if (dismiss) {
                val next = model.open()
                assertNotSame(draft, next)
                next.receiveQr(request, "https://old.invalid/")
                assertEquals("", next.raw)
            } else {
                assertEquals(2, parseBatch(draft.raw).count)
                assertTrue(draft.editable)
                assertNull(draft.inputIssue)
            }
        }
    }

    @Test fun invalidUnsupportedAndCancelledReadsLeaveThePreviousBatchAlone() = runBlocking {
        val draft = BatchImportDraft(this)
        val original = "https://a.invalid/"
        draft.paste(original)
        fun start() = checkNotNull(draft.beginQr(photo = false, parseBatch(draft.raw)))
        draft.receiveQr(start(), null)
        assertEquals(R.string.no_qr, draft.inputIssue)
        draft.receiveQr(start(), "invalid")
        assertEquals(R.string.invalid_qr, draft.inputIssue)
        draft.finishQr(start(), R.string.camera_error)
        assertEquals(R.string.camera_error, draft.inputIssue)
        draft.finishQr(start())
        assertNull(draft.inputIssue)
        assertEquals(original, draft.pasted)
        draft.paste("a".repeat(BATCH_LIMIT))
        assertNull(draft.beginQr(false, parseBatch(draft.raw)))
        assertEquals(R.string.batch_limit, draft.inputIssue)
        assertEquals(BATCH_LIMIT, draft.raw.length)
        assertTrue(draft.editable)
        draft.clearBatch()
        val late = start()
        val preparing = checkNotNull(late.step)
        assertTrue(draft.leave())
        assertNull(late.step)
        assertFalse(late.move(preparing, QrResult(original)))
    }

    @Test fun readBothPolarities() {
        val value = "https://example.org/profile.yaml"
        val image = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 300, 300)
        for (invert in listOf(false, true)) {
            val pixels = IntArray(300 * 300) { if (image[it % 300, it / 300] xor invert) 0 else -1 }
            assertEquals(value, decodeQr(300, 300, pixels))
        }
        assertNull(decodeQr(150, 150, IntArray(150 * 150)))
    }

    @Test fun rejectUnexpectedSchemesAndMisleadingHosts() {
        assertEquals("example.org", subscriptionHost(" https://example.org/profile.yaml "))
        listOf("content://example.org", "http://example.org", "https:///file", "https://a@b/", "text",
            "https://example.org:0/", "https://example.org:65536/")
            .forEach { assertNull(subscriptionHost(it)) }
    }

    @Test fun nodeCodesAreLocalOnly() {
        val value = "socks5://example.invalid:1080#Local"
        val image = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 240, 240)
        val decoded = decodeQr(240, 240, IntArray(240 * 240) { if (image[it % 240, it / 240]) 0 else -1 })
        assertEquals(value, decoded)
        assertTrue(isNodeLink(requireNotNull(decoded)))
        assertNull(subscriptionHost(decoded))
        listOf("ss", "ssr", "vmess", "vless", "trojan", "hysteria", "hy2", "hysteria2", "tuic", "anytls")
            .forEach { assertTrue(isNodeLink("$it://example.invalid")) }
        listOf("http://example.invalid", "https://example.invalid", "file:///tmp", "ss://")
            .forEach { assertFalse(isNodeLink(it)) }
    }
}
