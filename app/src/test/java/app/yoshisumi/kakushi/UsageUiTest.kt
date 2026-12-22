package app.yoshisumi.kakushi

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class UsageUiTest {
    @Test fun delayedReadCannotOverwriteSaveAndNextEditSeesNewSnapshot() = runBlocking {
        val ui = UsageUi()
        val old = UsageHistory(recording = true)
        val saved = old.copy(recording = false, generation = 1)
        val release = CountDownLatch(1)
        val read = launch(start = CoroutineStart.UNDISPATCHED) {
            ui.reload { check(release.await(5, TimeUnit.SECONDS)); old }
        }
        val edit = async(start = CoroutineStart.UNDISPATCHED) { ui.save { saved } }
        assertTrue(ui.saving)
        assertFalse(ui.save { error("duplicate save") })
        release.countDown()
        read.join()
        assertTrue(edit.await())
        assertFalse(ui.saving)
        assertEquals(saved, ui.history)
        val current = requireNotNull(ui.history)
        assertTrue(ui.save { current.copy(recording = !current.recording) })
        assertTrue(requireNotNull(ui.history).recording)
    }

    @Test fun closingPageDoesNotLoseAcceptedWriteBeforeRestore() = runBlocking {
        val page = UsageUi()
        val restored = UsageUi()
        val release = CountDownLatch(1)
        var disk = UsageHistory(chart = false)
        val edit = launch(start = CoroutineStart.UNDISPATCHED) {
            page.save {
                check(release.await(5, TimeUnit.SECONDS))
                disk.copy(chart = true).also { disk = it }
            }
        }
        edit.cancel()
        val read = launch(start = CoroutineStart.UNDISPATCHED) { restored.reload { disk } }
        release.countDown()
        joinAll(edit, read)
        assertFalse(page.saving)
        assertTrue(requireNotNull(restored.history).chart)
    }

    @Test fun failedWritePreservesHistoryAndSuccessfulClearRecovers() = runBlocking {
        val ui = UsageUi()
        val old = UsageHistory(hours = mapOf(2026121900 to UsageBytes(2, 3)))
        ui.reload { old }
        assertFalse(ui.save { error("disk full") })
        assertTrue(ui.failed)
        assertFalse(ui.saving)
        assertEquals(old, ui.history)
        ui.reload { error("corrupt") }
        assertNull(ui.history)
        assertTrue(ui.failed)
        val cleared = UsageHistory(recording = false)
        assertTrue(ui.save { cleared })
        assertFalse(ui.failed)
        assertEquals(cleared, ui.history)
    }
}
