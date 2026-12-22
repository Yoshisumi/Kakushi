package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

class SessionWorkerTest {
    @Test fun publishingAtDeadlineDoesNotWaitForBlockedConnect() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        SessionWorker().use { session ->
            val events = mutableListOf<String>()
            session.prepareReports { events.add("prepare") }
            session.active.launch {
                events.add("connect")
                entered.countDown()
                check(release.await(5, SECONDS))
            }
            try {
                assertTrue(entered.await(3, SECONDS))
                session.interrupt("core_lost")
                withTimeout(3_000) {
                    session.afterReportPreparation { events.add("publish") }.join()
                }
                assertEquals(listOf("prepare", "connect", "publish"), events)
            } finally { release.countDown() }
        }
    }

    @Test fun immediateStopStillRetiresThePreviousReportBeforePublishingTheNext() = runBlocking {
        for (revoke in listOf(false, true)) for (failure in listOf(null, "foreground")) {
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val events = mutableListOf("previous")
            SessionWorker().use { session ->
                session.active.launch {
                    entered.countDown()
                    check(release.await(5, SECONDS))
                }
                try {
                    assertTrue(entered.await(3, SECONDS))
                    session.prepareReports {
                        events.clear()
                        events.add("cancel notification")
                    }
                    session.active.launch { events.add("connect") }
                    if (revoke) session.interrupt(failure)
                    session.stop()
                } finally { release.countDown() }
                withTimeout(5_000) {
                    session.afterReportPreparation { if (failure != null) events.add(failure) }.join()
                }
                assertEquals(listOfNotNull("cancel notification", failure), events)
            }
        }
    }

    @Test fun lossDuringChoiceConfirmationIsNotAnExplicitRejection() = runBlocking {
        for (revoke in listOf(false, true)) for (reason in listOf("failed", "core_lost")) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            SessionWorker().use { session ->
                val edit = session.active.launch {
                    try {
                        session.select({
                            entered.countDown()
                            check(release.await(5, SECONDS))
                            throw CoreFailure(reason)
                        }) { fail("do not commit an unconfirmed route") }
                    } catch (e: CoreFailure) {
                        if (e.reason == "core_lost") session.interrupt(e.reason)
                    }
                }
                try {
                    assertTrue(entered.await(3, SECONDS))
                    if (revoke) session.interrupt() else session.stop()
                } finally { release.countDown() }
                withTimeout(5_000) { edit.join() }
                assertEquals(if (reason == "core_lost") "selection_save" else null, session.finalReason(null))
            }
        }
    }

    @Test fun incompleteChoiceAtTheStopDeadlineIsNotReportedAsASuccessfulStop() = runBlocking {
        for (revoke in listOf(false, true)) for (persist in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val posts = mutableListOf<String?>()
            SessionWorker { posts.add(it) }.use { session ->
                session.active.launch {
                    session.select({
                        entered.countDown()
                        check(release.await(5, SECONDS))
                        true
                    }) {
                        if (!persist) throw CoreFailure("selection")
                    }
                }
                try {
                    assertTrue(entered.await(3, SECONDS))
                    if (revoke) session.interrupt()
                    session.stop()
                    val completed = CompletableDeferred<String?>()
                    session.finish { completed.complete(session.finalReason(null)) }
                    assertEquals("selection_save", session.finalReason(null))
                    release.countDown()
                    assertEquals(if (persist) null else "selection_save", withTimeout(5_000) { completed.await() })
                    assertEquals(if (revoke) listOf<String?>(null) else emptyList(), posts)
                } finally { release.countDown() }
            }
        }
    }

    @Test fun rejectionDoesNotCommitAndFailureIsPublishedEvenIfMainHasNotDrained() {
        val failures = mutableListOf<String?>()
        SessionWorker { failures.add(it) }.use { session ->
            assertThrows(CoreFailure::class.java) {
                session.select({ throw CoreFailure("failed") }) { fail("rejected edits cannot be persisted") }
            }
            assertNull(session.finalReason(null))
            assertTrue(session.select({ true }) {})
            assertNull(session.finalReason(null))
            assertFalse(session.select({ true }) { throw java.io.IOException("storage") })
            assertFalse(session.active.isActive)
            assertEquals(listOf("selection_save"), failures)
            assertEquals("selection_save", session.finalReason(null))
        }
        SessionWorker().use { session ->
            session.interrupt("core_lost")
            session.stop()
            assertEquals("core_lost", session.finalReason(null))
        }
        SessionWorker().use { session ->
            session.stop()
            session.interrupt("core_lost") // An expected transport close during cleanup.
            assertNull(session.finalReason(null))
            assertEquals("profile", session.finalReason("profile"))
            assertThrows(CancellationException::class.java) {
                session.select({ error("late command") }) { fail() }
            }
        }
    }

    @Test fun fatalEditsAndRevocationFenceFurtherCommandsBeforeMainDrains() = runBlocking {
        for (reason in listOf("selection", "core_lost", null)) {
            val posted = CompletableDeferred<String?>()
            SessionWorker { posted.complete(it) }.use { session ->
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val changed = AtomicBoolean()
                val first = session.active.launch {
                    entered.countDown()
                    release.await(5, SECONDS)
                    if (reason != null) session.interrupt(reason)
                }
                try {
                    assertTrue(entered.await(3, SECONDS))
                    val next = session.active.launch { changed.set(true) }
                    if (reason == null) session.interrupt() // onRevoke on another thread
                    release.countDown()
                    withTimeout(5_000) {
                        assertEquals(reason, posted.await())
                        first.join()
                        next.join()
                        session.tools.launch { changed.set(true) }.join()
                    }
                    // No service-main cleanup has run yet.
                    assertFalse(changed.get())
                    assertFalse(session.active.isActive)
                } finally { release.countDown() }
            }
        }
    }

    @Test fun promotionFailureStopsBeforeTheNextPhaseAndReportsOnlyOnce() {
        for (first in listOf(false, true)) {
            val errors = mutableListOf<String?>()
            SessionWorker { errors.add(it) }.use { session ->
                if (!first) assertTrue(session.promote { /* loading notification */ })
                assertFalse(session.promote {
                    if (first) throw SecurityException("system details")
                    else throw IllegalStateException("service no longer eligible")
                })
                assertFalse(session.promote { fail("a stopped session cannot restart") })
                assertFalse(session.active.isActive)
                assertFalse(session.tools.isActive)
                assertEquals(listOf("foreground"), errors)
            }
        }
    }

    @Test fun stopCancelsQueuedEditsButDrainsTheRunningEditBeforeClose() = runBlocking {
        SessionWorker().use { session ->
            val events = mutableListOf<String>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val cleanup = AtomicBoolean()
            session.active.launch {
                entered.countDown()
                release.await(5, SECONDS)
                // A selection already applied to the core must still be recorded.
                events.add("record")
            }
            try {
                assertTrue(entered.await(3, SECONDS))
                session.active.launch { events.add("select") }
                session.active.launch { events.add("mode") }
                session.active.cancel()
                val closed = session.finish {
                    cleanup.set(true)
                    events.add("close")
                }
                session.active.launch { events.add("provider") }
                assertFalse(cleanup.get())
                release.countDown()
                withTimeout(5_000) { closed.join() }
                assertEquals(listOf("record", "close"), events)
            } finally { release.countDown() }
        }
    }

    @Test fun stopDuringStartDoesNotEstablishATunnel() = runBlocking {
        SessionWorker().use { session ->
            val starting = CountDownLatch(1)
            val release = CountDownLatch(1)
            val established = AtomicBoolean()
            val attached = AtomicBoolean()
            val job = session.active.launch {
                starting.countDown()
                release.await(5, SECONDS)
                session.attach({ established.set(true); Closeable {} }) { attached.set(true) }
            }
            try {
                assertTrue(starting.await(3, SECONDS))
                session.active.cancel()
                release.countDown()
                withTimeout(5_000) { job.join() }
                assertFalse(established.get())
                assertFalse(attached.get())
            } finally { release.countDown() }
        }
    }

    @Test fun stopDuringEstablishClosesTheUndetachedDescriptor() {
        SessionWorker().use { session ->
            var closed = 0
            assertThrows(CancellationException::class.java) {
                session.attach({
                    session.active.cancel()
                    Closeable { closed++ }
                }) { fail("descriptor ownership must stay with Android") }
            }
            assertEquals(1, closed)
        }
    }

    @Test fun permissionDenialAndSuccessfulTransferRemainDistinct() {
        SessionWorker().use { session ->
            assertEquals("permission", assertThrows(CoreFailure::class.java) {
                session.attach<Closeable>({ null }) { fail() }
            }.reason)
            var transferred = false
            val descriptor = Closeable { assertTrue(transferred) }
            session.attach({ descriptor }) {
                assertSame(descriptor, it)
                transferred = true
            }
            assertTrue(transferred)
        }
    }
}
