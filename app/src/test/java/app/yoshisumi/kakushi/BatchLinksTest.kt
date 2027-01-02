package app.yoshisumi.kakushi

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class BatchLinksTest {
    @Test fun naiveLinksAreNodesAndNeverSubscriptionUrls() {
        val links = "naive+https://localhost:443#A\nnaive+quic://localhost:443#B"
        val batch = parseBatch(links)
        assertNull(batch.issue)
        assertTrue(batch.subscriptions.isEmpty())
        assertEquals(links, batch.nodes)
        assertEquals(3, parseBatch("$links\nhttps://example.invalid/list").issue)
        assertFalse(isNodeLink("naive+http://example.invalid"))
    }

    @Test fun lineNumbersIncludeLeadingBlankLinesAndDoNotCountCrLfTwice() {
        val prefix = "\r\n \n\ufeff"
        val first = "https://first.invalid"
        val second = "https://second.invalid"
        assertEquals(4, parseBatch("$prefix$first\r\nbad").issue)
        val parsed = parseBatch("$prefix$first\r\n$first $second")
        assertNull(parsed.issue)
        assertEquals(listOf(3, 4), parsed.subscriptions.values.toList())
        assertEquals(0, parseBatch("\n  \ufeff  \r\n").count)
    }

    @Test fun exitIsClaimedOnceEvenWhenConfirmationAndBackArriveBeforeTheFirstAnimationFrame() = runBlocking {
        val draft = BatchImportDraft(this)
        assertTrue(draft.leave())
        assertTrue(draft.closing)
        assertFalse(draft.leave())
    }

    @Test fun confirmedActionRunsOnceBeforeRotationAndOnlyAnExplicitReleaseDropsTheDraft() = runBlocking {
        val imports = BatchImports(this)
        val state = Dashboard()
        val draft = imports.open()
        var calls = 0
        assertFalse(draft.continueWith(state) { error("checking") })
        state.phase = "idle"
        draft.editingAgent = "Agent/1.0"
        assertEquals("Agent/1.0", imports.open().editingAgent)
        draft.editingAgent = null
        assertTrue(draft.continueWith(state) { calls++ })
        assertEquals(1, calls)
        val rotated = imports.open()
        assertSame(draft, rotated)
        assertTrue(rotated.closing)
        assertFalse(rotated.continueWith(state) { error("twice") })
        imports.release(rotated)
        val next = imports.open()
        assertNotSame(draft, next)
        imports.release(draft)
        assertSame(next, imports.open())
    }

    @Test fun nativeLinkFailureMapsToTheOriginalPastedLineAfterDeduplication() = runBlocking {
        val link = "socks5://one.invalid:1080"
        val batch = parseBatch("\n$link\r\n$link\r\n \nss://bad")
        assertEquals(2, batch.count)
        assertEquals(2, batch.sourceLine(1))
        assertEquals(5, batch.sourceLine(2))
        val draft = BatchImportDraft(this)
        assertTrue(draft.submit(Dashboard().apply { phase = "idle" }, batch, {}) { throw InvalidNode(2) })
        coroutineContext.job.children.toList().joinAll()
        assertEquals(5, draft.feedback?.line)
        assertFalse(draft.closing)
    }

    @Test fun deduplicateWithoutDroppingLineNumbers() {
        val batch = parseBatch("https://a.invalid/1  https://a.invalid/2\r\n\nhttps://a.invalid/1\nhttps://b.invalid")
        assertNull(batch.issue)
        assertEquals(listOf(1, 1, 4), batch.subscriptions.values.toList())
        assertEquals(3, batch.count)
        assertFalse(batch.toString().contains("a.invalid"))
    }

    @Test fun rejectEntireMalformedMixedOrOversizedInput() {
        for (bad in listOf("http://a.invalid", "https://a@b.invalid", "socks://b.invalid:80", "no link")) {
            val batch = parseBatch("https://a.invalid\n$bad")
            assertEquals(2, batch.issue)
            assertEquals(0, batch.count)
        }
        assertEquals(0, parseBatch("a".repeat(BATCH_LIMIT + 1)).issue)
        assertEquals(0, parseBatch((0..32).joinToString("\n") { "https://a.invalid/$it" }).issue)
    }

    @Test fun nodeNamesWithSpacesAndWrappedBase64() {
        val line = "socks5://a.invalid:1080#Node 1"
        val batch = parseBatch("$line\n$line\nsocks5://b.invalid:1080#Node 1")
        assertNull(batch.issue)
        assertTrue(batch.subscriptions.isEmpty())
        assertEquals(2, batch.count)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(batch.nodes.toByteArray())
        assertEquals(encoded, parseBatch(encoded.chunked(12).joinToString("\n")).nodes)
    }

    @Test fun disambiguateEvenWhenSuffixAlreadyUsed() {
        val names = mutableSetOf("One", "One (2)")
        assertEquals("One (3)", uniqueProfileName("One", names))
        val long = "x".repeat(100)
        assertEquals(long, uniqueProfileName(long, names))
        assertEquals(100, uniqueProfileName(long, names).length)
    }

    @Test fun agentCannotInjectHeadersOrCarryLinks() {
        listOf("", "Custom/1.2 (Android)", "a".repeat(256)).forEach { assertTrue(validDownloadAgent(it)) }
        listOf("bad\r\nExtra: 1", "nul\u0000", "https://example.invalid", "a".repeat(257))
            .forEach { assertFalse(validDownloadAgent(it)) }
    }

    @Test fun retryUsesExactUrlsNotSharedLinesAndRetainsOriginalLineNumbers() = runBlocking {
        val saved = "https://a.invalid/existing"
        val good = "https://a.invalid/good"
        val bad = "https://a.invalid/failed"
        val later = "https://b.invalid/again"
        val batch = parseBatch("$saved $good $bad\n\n$later\n$bad")
        val attempted = mutableListOf<String>()
        val progress = mutableListOf<Int>()
        val result = importSubscriptions(batch, setOf(saved), { progress += it }) {
            attempted += it
            if (it != good) throw java.io.IOException()
        }
        assertEquals(listOf(good, bad, later), attempted)
        assertEquals(listOf(1, 2, 3, 4), progress)
        assertEquals(1, result.added)
        assertEquals(1, result.skipped)
        assertEquals(listOf(1, 3), result.failed)
        val retry = checkNotNull(result.retry)
        assertEquals(mapOf(bad to 1, later to 3), retry.subscriptions)
        assertFalse(result.toString().contains("a.invalid"))
        assertFalse(retry.toString().contains("b.invalid"))
        // A different window installed the first failure between attempts.
        attempted.clear()
        progress.clear()
        val next = importSubscriptions(retry, setOf(bad), { progress += it }) { attempted += it }
        assertEquals(listOf(later), attempted)
        assertEquals(listOf(1, 2), progress)
        assertEquals(1, next.added)
        assertEquals(1, next.skipped)
        assertNull(next.retry)
        assertTrue(next.failed.isEmpty())
    }

    @Test fun cancellationAndBusyProfileAreNotCountedAsFailedSubscriptions() {
        for (reason in listOf(CancellationException(), ProfileBusy())) {
            var calls = 0
            val failure = assertThrows(Exception::class.java) {
                runBlocking {
                    importSubscriptions(parseBatch("https://a.invalid\nhttps://b.invalid"), emptySet(),
                        { fail("should stop immediately") }) {
                        calls++
                        throw reason
                    }
                }
            }
            assertEquals(reason::class, failure::class)
            assertEquals(1, calls)
        }
    }

    @Test(timeout = 15_000) fun activeBatchIsNotResubmittedAndKeepsOnlyFailedItemsAfterRotation() = runBlocking {
        val draft = BatchImportDraft(this)
        val state = Dashboard().apply { phase = "idle" }
        val link = "https://one.invalid"
        draft.input.setTextAndPlaceCursorAtEnd(link)
        val old = draft.input
        draft.paste("$link\nhttps://two.invalid/")
        val batch = parseBatch(draft.raw)
        val incoming = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var refreshed = 0
        assertTrue(draft.submit(state, batch, { refreshed++ }) { progress ->
            progress(1)
            incoming.complete(Unit)
            resume.await()
            BatchResult(1, 0, BatchLinks(mapOf(link to 1)))
        })
        incoming.await()
        assertEquals(2, draft.total)
        assertEquals(1, draft.progress.value)
        assertTrue(state.importing)
        assertFalse(draft.submit(state, batch, {}) { error("duplicate") })
        assertFalse(BatchImportDraft(this).submit(state, batch, {}) { error("another window") })
        assertEquals(0, refreshed)
        resume.complete(Unit)
        coroutineContext.job.children.toList().joinAll()
        assertFalse(state.importing)
        assertEquals(1, refreshed)
        assertEquals(0, draft.total)
        assertNotSame(old, draft.input)
        assertEquals("", draft.raw)
        assertEquals(mapOf(link to 1), draft.retry?.subscriptions)
        assertEquals(false, draft.feedback?.takeFeedback())
        assertNull(draft.feedback?.takeFeedback())
        val feedback = draft.feedback
        val retry = checkNotNull(draft.retry)
        for (invalid in listOf(null, "", "\n  ", "x".repeat(BATCH_LIMIT + 1))) {
            draft.paste(invalid)
            assertSame(retry, draft.retry)
            assertSame(feedback, draft.feedback)
            assertNull(draft.pasted)
            assertNotNull(draft.inputIssue)
        }
        draft.paste("https://three.invalid/")
        assertNull(draft.inputIssue)
        assertEquals("https://three.invalid/", draft.raw)
        assertNull(draft.retry)
        assertNull(draft.feedback)
        draft.clearBatch()
        assertEquals("", draft.raw)
    }

    @Test(timeout = 15_000) fun leavingABatchCancelsItsWorkerAndReleasesOnlyItsOwnReservation() = runBlocking {
        val state = Dashboard().apply { phase = "idle" }
        val first = BatchImportDraft(this)
        val other = BatchImportDraft(this)
        val batch = parseBatch("https://test.invalid/")
        val started = CompletableDeferred<Unit>()
        var refreshed = 0
        assertTrue(first.submit(state, batch, { refreshed++ }) {
            started.complete(Unit)
            awaitCancellation()
        })
        started.await()
        assertTrue(other.leave())
        assertTrue(state.importing)
        assertTrue(first.leave())
        coroutineContext.job.children.toList().joinAll()
        assertFalse(state.importing)
        assertEquals(1, refreshed)
        assertNull(first.feedback)
        assertFalse(first.submit(state, batch, {}) { error("after exit") })
        val cancelled = BatchImportDraft(CoroutineScope(Job().apply { cancel() }))
        cancelled.submit(state, batch, { refreshed++ }) { error("already cancelled") }
        assertFalse(state.importing)
        assertEquals(2, refreshed)
    }
}
