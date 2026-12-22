package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SettingsQueueTest {
    @Test fun permissionReturnWaitsForPendingEditsAndNeverStartsFromAFailedSave() = runBlocking {
        val queue = SettingsQueue()
        var tun = true
        assertTrue(queue.readForStart { tun })
        val release = CountDownLatch(1)
        queue.submit {
            check(release.await(5, TimeUnit.SECONDS))
            tun = false
        }
        val afterPrompt = async(start = CoroutineStart.UNDISPATCHED) { queue.readForStart { tun } }
        try { assertFalse(afterPrompt.isCompleted) } finally { release.countDown() }
        assertFalse(afterPrompt.await())
        val error = java.io.IOException()
        queue.submit { throw error }.join()
        assertSame(error, runCatching { queue.readForStart { fail("failed save must block startup") } }.exceptionOrNull())
    }

    @Test fun routingChangesDuringTheReadRequireANewSnapshot() = runBlocking {
        val queue = SettingsQueue()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var reads = 0
        var tun = true
        val preparing = async {
            queue.readForStart {
                val value = tun
                if (reads++ == 0) {
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                value
            }
        }
        try {
            withTimeout(3000) { entered.await() }
            queue.submit { tun = false }.await()
        } finally { release.countDown() }
        assertFalse(preparing.await())
        assertEquals(2, reads)
    }

    @Test fun readingAloneDoesNotBlockAutomationButAQueuedEditDoes() = runBlocking {
        val queue = SettingsQueue()
        val before = requireNotNull(queue.automationStamp())
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val read = queue.read {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(before, queue.automationStamp())
            withTimeout(1_000) { queue.flush() }
            queue.submit { "edit" }
            queue.read { "reloaded" }
            assertNull(queue.automationStamp())
        } finally {
            release.countDown()
        }
        read.await()
        queue.flush()
        assertTrue(queue.readyForAutomation())
        assertNotEquals(before, queue.automationStamp())
    }

    @Test fun automationDetectsCompletedEditsAcrossItsBackgroundRead() = runBlocking {
        val queue = SettingsQueue()
        val before = requireNotNull(queue.automationStamp())
        queue.read { "snapshot" }.await()
        assertEquals(before, queue.automationStamp())
        queue.submit { "new settings" }.await()
        assertNotEquals(before, queue.automationStamp())
        queue.submit { error("unpublished") }.join()
        assertNull(queue.automationStamp())
    }

    @Test fun navigationCannotCancelQueuedWritesAndStartReadsTheLastOne() = runBlocking {
        val queue = SettingsQueue()
        val release = CountDownLatch(1)
        val order = mutableListOf<Int>()
        val write = queue.submit { check(release.await(5, TimeUnit.SECONDS)); order += 0 }
        val awaiting = launch(start = CoroutineStart.UNDISPATCHED) { write.await() }
        awaiting.cancelAndJoin()
        repeat(20) { n -> queue.submit { order += n + 1 } }
        val start = async(start = CoroutineStart.UNDISPATCHED) { queue.flush(); order.toList() }
        assertTrue(queue.busy)
        assertFalse(start.isCompleted)
        release.countDown()
        assertEquals((0..20).toList(), start.await())
        assertFalse(queue.busy)
    }

    @Test fun failedSaveBlocksThatStartAndTheQueueRecovers() = runBlocking {
        val queue = SettingsQueue()
        queue.submit { error("failed") }
        assertTrue(runCatching { queue.flush() }.exceptionOrNull() is IllegalStateException)
        val edit = queue.submit { 42 }
        queue.flush()
        assertEquals(42, edit.await())
    }

    @Test fun successfulPageReloadCannotMaskFailedCoreSave() = runBlocking {
        val queue = SettingsQueue()
        val failure = IllegalStateException("core write")
        queue.submit { throw failure }
        assertEquals("old", queue.submit { "old" }.await())
        assertFalse(queue.readyForAutomation())
        assertSame(failure, runCatching { queue.flush() }.exceptionOrNull())
        assertTrue(queue.readyForAutomation())
        queue.flush()
    }
}
