package app.yoshisumi.kakushi

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class QrScannerTest {
    @Test fun liveCameraStartsOnceAndRotationPreservesTheOriginalRequest() {
        val live = QrLive()
        assertNull(QrLive.find(live.key))
        assertFalse(live.accept("before launch"))
        assertTrue(live.begin())
        assertFalse(live.begin())
        assertSame(live, QrLive.find(live.key))
        assertFalse(live.accept("  "))
        assertTrue(live.accept("opaque-pairing-data"))
        assertFalse(live.accept("other"))
        val result = checkNotNull(live.take())
        assertEquals("opaque-pairing-data", result.text)
        assertFalse(result.toString().contains(result.text))
        assertNull(QrLive.find(live.key))
        assertNull(live.take())
        assertFalse(live.begin())
    }

    @Test fun independentWindowsNeverExchangeResults() {
        val first = QrLive()
        val second = QrLive()
        assertNotEquals(first.key, second.key)
        assertTrue(first.begin())
        assertTrue(second.begin())
        assertTrue(first.accept("one"))
        first.close()
        assertNull(first.take())
        assertFalse(first.accept("late"))
        assertSame(second, QrLive.find(second.key))
        assertTrue(second.accept("two"))
        assertEquals("two", second.take()?.text)
    }

    @Test fun retryAfterDenialGetsAFreshCameraSession() {
        val request = QrRequest(false, QrTarget.Nodes)
        val initial = request.step as QrLive
        assertTrue(initial.begin())
        val failure = QrError(R.string.qr_permission)
        assertTrue(request.move(initial, failure))
        assertNull(QrLive.find(initial.key))
        val next = failure.retry() as QrLive
        assertTrue(request.move(failure, next))
        assertNotEquals(initial.key, next.key)
        assertFalse(request.move(initial, QrResult("discard")))
        request.close()
        assertFalse(next.begin())
        assertTrue(QrError(R.string.no_qr, photo = true).retry() is QrImage)
    }

    @Test fun guideStartsInUpperPartAndLocksOnActualOffsetBounds() {
        val window = Size(706f, 1568f)
        val guide = qrGuide(window, null, 0f)
        assertEquals(353f, guide.center.x, 1f)
        assertEquals(465f, guide.center.y, 1f)
        assertEquals(416f, guide.width, 1f)
        val target = Rect(125f, 236f, 319f, 436f)
        assertEquals(guide, qrGuide(window, target, 0f))
        assertEquals(target, qrGuide(window, target, 1f))
        val middle = qrGuide(window, target, .5f)
        assertTrue(middle.width in target.width..guide.width)
        assertTrue(middle.center.x in target.center.x..guide.center.x)
        assertTrue(qrGuide(Size(900f, 360f), null, 0f).top > 0)
    }

    @Test fun referenceBounceKeepsCenterAndClosesFromTheCurrentScale() {
        val size = Size(1080f, 2400f)
        val target = Rect(200f, 260f, 500f, 560f)
        for (scale in listOf(1f, 1.05f, .97f)) {
            val frame = qrGuide(size, null, 0f, scale)
            assertEquals(636f * scale, frame.width, .01f)
            assertEquals(711f, frame.center.y, .01f)
            assertEquals(frame, qrGuide(size, target, 0f, scale))
            assertEquals(target, qrGuide(size, target, 1f, scale))
        }
    }

    @Test fun shortWindowsKeepTheEntireBounceAboveTheTorchAndInsideSafeEdges() {
        for (density in listOf(1f, 2.625f)) {
            for ((width, height) in listOf(480f to 240f, 640f to 280f, 480f to 320f, 640f to 360f)) {
                val size = Size(width * density, height * density)
                val safe = Rect(32f * density, 24f * density, size.width, size.height - 48f * density)
                val margin = when (height) {
                    320f -> 20f
                    360f -> 44f
                    else -> 8f
                }
                val torchTop = safe.bottom - (margin + 56f) * density
                val peak = qrGuide(size, null, 0f, 1.05f, safe, density)
                assertTrue(peak.width >= 80f * density)
                assertTrue(peak.top >= safe.top + 9f * density)
                assertTrue(peak.bottom <= torchTop - 9f * density)
                assertTrue(peak.left >= safe.left && peak.right <= safe.right)
                assertEquals(safe.center.x, peak.center.x, .01f)
                val target = Rect(2f, torchTop, 60f, size.height)
                for (scale in listOf(.97f, 1f, 1.05f)) {
                    val frame = qrGuide(size, null, 0f, scale, safe, density)
                    assertEquals(peak.center.y, frame.center.y, .01f)
                    assertEquals(peak.width * scale / 1.05f, frame.width, .01f)
                    assertEquals(frame, qrGuide(size, target, 0f, scale, safe, density))
                    assertEquals(target, qrGuide(size, target, 1f, scale, safe, density))
                }
            }
        }
    }

    @Test fun safeInsetsPreservePortraitAndAnEmptyGuideStillLocksOnTarget() {
        val size = Size(1080f, 2400f)
        val safe = Rect(0f, 96f, 1080f, 2256f)
        assertEquals(qrGuide(size, null, 0f), qrGuide(size, null, 0f, safe = safe, density = 3f))
        val tiny = Size(320f, 80f)
        val target = Rect(12f, 10f, 54f, 52f)
        assertFalse(qrGuide(tiny, null, 0f).isEmpty)
        assertEquals(target, qrGuide(tiny, target, 1f))
        val collapsed = Rect(0f, 40f, 320f, 40f)
        assertTrue(qrGuide(tiny, null, 0f, safe = collapsed).isEmpty)
        assertEquals(target, qrGuide(tiny, target, 1f, safe = collapsed))
    }

    @Test fun veryShortWindowsKeepBouncingClearOfTheSideTorch() {
        for (density in listOf(1f, 2.625f)) {
            for (height in listOf(96f, 84f, 80f, 56f, 40f, 20f)) {
                val size = Size(320f * density, (height + 56f) * density)
                val safe = Rect(16f * density, 24f * density, size.width - 12f * density, size.height - 32f * density)
                val target = Rect(safe.right - 32f, safe.top, safe.right, safe.top + 32f)
                val peak = qrGuide(size, null, 0f, 1.05f, safe, density)
                assertTrue(peak.width >= height * .5f * density)
                assertTrue(peak.left >= safe.left && peak.right <= safe.right - 64f * density)
                assertTrue(peak.top >= safe.top + density && peak.bottom <= safe.bottom - density)
                for (scale in listOf(.97f, 1f, 1.05f)) {
                    val frame = qrGuide(size, null, 0f, scale, safe, density)
                    assertEquals(peak.center.x, frame.center.x, .01f)
                    assertEquals(peak.center.y, frame.center.y, .01f)
                    assertEquals(peak.width * scale / 1.05f, frame.width, .01f)
                    assertEquals(frame, qrGuide(size, target, 0f, scale, safe, density))
                    assertEquals(target, qrGuide(size, target, 1f, scale, safe, density))
                }
            }
        }
    }

    @Test fun switchingToAlbumRejectsOldScanAndOldPictureAcrossRetry() {
        val request = QrRequest(false, QrTarget.Single)
        val scan = request.step as QrLive
        assertTrue(scan.begin())
        val first = QrImage()
        assertTrue(request.move(scan, first))
        assertFalse(scan.accept("discard"))
        assertFalse(request.move(scan, null))
        assertTrue(request.launchOnce())
        assertFalse(request.launchOnce())
        assertTrue(request.claimPhoto())
        assertFalse(request.claimPhoto())
        val next = QrImage()
        assertTrue(request.move(first, next))
        assertNotEquals(first.key, next.key)
        assertFalse(request.move(first, QrResult("discard")))
        assertFalse(request.claimPhoto())
        assertTrue(request.launchOnce())
        assertTrue(request.move(next, null))
        assertFalse(request.move(next, QrResult("discard")))
        assertFalse(request.claimPhoto())
        assertNull(request.step)
    }

    @Test fun albumKeepsTheDraftTargetAndAddsOnlyOneNode() = runBlocking {
        val draft = BatchImportDraft(this)
        val first = "socks5://one.invalid:1080"
        draft.paste(first)
        val request = checkNotNull(draft.beginQr(false, parseBatch(first)))
        assertEquals(QrTarget.Nodes, request.target)
        assertTrue(request.move(checkNotNull(request.step), QrImage()))
        assertTrue(request.launchOnce())
        draft.decodePhoto(request) { "socks5://two.invalid:1080" }
        draft.decodePhoto(request) { error("duplicate image result") }
        coroutineContext.job.children.toList().joinAll()
        assertEquals("$first\nsocks5://two.invalid:1080", draft.raw)
        assertTrue(draft.editable)
    }

    @Test fun pairingKeepsOpaqueTextAndRejectsAbandonedRequests() = runBlocking {
        val model = QrScannerModel(this)
        assertTrue(model.begin(true))
        val old = checkNotNull(model.current)
        assertFalse(model.begin(false))
        assertTrue(old.launchOnce())
        assertTrue(model.finish(old))
        assertTrue(model.begin(true))
        val next = checkNotNull(model.current)
        assertFalse(model.finish(old))
        model.decode(old) { error("abandoned selection") }
        assertTrue(next.launchOnce())
        model.decode(next) { "pairing-code-for-test" }
        model.decode(next) { error("duplicate selection") }
        coroutineContext.job.children.toList().joinAll()
        val result = next.step as QrResult
        assertEquals("pairing-code-for-test", result.text)
        assertFalse(result.toString().contains(result.text))
        assertTrue(model.finish(next))
        assertNull(next.step)
        assertNull(model.current)
    }

    @Test(timeout = 10000) fun closingPairingDuringDecodeCannotFillTheNextRequest() = runBlocking {
        val model = QrScannerModel(this)
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        assertTrue(model.begin(true))
        val old = checkNotNull(model.current)
        assertTrue(old.launchOnce())
        model.decode(old) {
            started.complete(Unit)
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            "discard"
        }
        started.await()
        try {
            assertTrue(model.finish(old))
            assertTrue(model.begin(false))
        } finally {
            release.countDown()
        }
        coroutineContext.job.children.toList().joinAll()
        assertNull(old.step)
        assertTrue(model.current?.step is QrLive)
    }
}
