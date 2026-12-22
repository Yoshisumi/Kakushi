package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class UplinkTest {
    @Test fun lastCallbackRecoversWithoutAnotherEventAndGoesIdle() = runBlocking {
        var reads = 0
        val links = SessionUplink {
            when (++reads) {
                1 -> Uplink(1, listOf("wifi"))
                2 -> error("snapshot unavailable")
                else -> Uplink(2, listOf("cell"))
            }
        }
        links.refresh { _, _ -> }
        val updates = mutableListOf<Pair<List<String>, Boolean>>()
        val refresh = UplinkRefresh(this, links) { link, changed -> updates.add(link.dns to changed) }
        refresh.changed()
        val pending = coroutineContext.job.children.single()
        withTimeout(3_000) { pending.join() }
        assertEquals(3, reads)
        assertEquals(listOf(listOf("cell") to true), updates)
    }

    @Test(timeout = 3_000) fun newEventPreemptsBackoffAndStopCancelsRetry() = runBlocking {
        var reads = 0
        val links = SessionUplink {
            if (++reads != 2) error("snapshot unavailable")
            Uplink(1, listOf("wifi"))
        }
        var updates = 0
        val refresh = UplinkRefresh(this, links) { _, _ -> updates++ }
        refresh.changed()
        yield()
        assertEquals(1, reads)
        refresh.changed()
        yield()
        assertEquals(1, updates)
        refresh.changed()
        yield()
        refresh.stop()
        coroutineContext.job.children.toList().forEach { it.join() }
        assertEquals(3, reads)
    }

    @Test fun stopDuringSnapshotDiscardsResult() = runBlocking {
        lateinit var refresh: UplinkRefresh
        val links = SessionUplink {
            refresh.stop()
            Uplink(1, listOf("wifi"))
        }
        refresh = UplinkRefresh(this, links) { _, _ -> fail("published after stop") }
        refresh.changed()
        yield()
    }
}
