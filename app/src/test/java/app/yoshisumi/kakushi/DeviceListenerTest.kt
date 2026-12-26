package app.yoshisumi.kakushi

import java.net.BindException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DeviceListenerTest {
    @Test fun systemCanRestoreControlButNeverReplayAnInvitationOrLatePromotion() {
        for (promotion in listOf(false, true)) {
            assertFalse(deviceStartAllowed(invite = true, promotion, redelivered = true, retry = false))
            assertFalse(deviceStartAllowed(invite = true, promotion, redelivered = false, retry = true))
            assertTrue(deviceStartAllowed(invite = false, promotion, redelivered = true, retry = false))
        }
        assertFalse(deviceStartAllowed(invite = false, promotion = true, redelivered = false, retry = false))
        assertTrue(deviceStartAllowed(invite = true, promotion = false, redelivered = false, retry = false))
    }

    @Test fun restoredListenerNeedsAnInboundGrantAndSurvivesATransientBindFailure() = runBlocking {
        for (granted in listOf(false, true)) {
            var allowed = granted
            var attempts = 0
            maintainDeviceListener(
                invite = false, enabled = { allowed }, local = { "original" },
                waiting = {}, recovering = true, pause = {},
            ) { _, generate ->
                assertFalse(generate)
                if (++attempts == 1) throw BindException()
                allowed = false
            }
            assertEquals(if (granted) 2 else 0, attempts)
        }
    }

    @Test fun enabledHostDropsOldClientsWaitsAndRebindsWithoutGeneratingAnInvitation() = runBlocking {
        val routes = listOf("wifi", null, null, "ethernet", "ethernet")
        val attempts = mutableListOf<String>()
        var reads = 0
        var enabled = true
        var released = false
        var waiting = 0
        maintainDeviceListener(
            invite = false, enabled = { enabled }, local = { routes[reads++] },
            waiting = { assertTrue(released); waiting++ }, pause = {},
        ) { route, generate ->
            assertFalse(generate)
            attempts.add(route)
            when (attempts.size) {
                1 -> launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { released = true }
                }
                2 -> throw BindException()
                3 -> enabled = false
                else -> fail()
            }
        }
        assertEquals(listOf("wifi", "ethernet", "ethernet"), attempts)
        assertEquals(1, waiting)
        assertEquals(routes.size, reads)
    }

    @Test fun temporaryInvitationNeverBecomesPersistentWithoutApproval() = runBlocking {
        for (approved in listOf(false, true)) {
            var enabled = false
            val invitations = mutableListOf<Boolean>()
            maintainDeviceListener(
                invite = true, enabled = { enabled }, local = { "wifi" },
                waiting = { assertTrue(approved) }, pause = {},
            ) { _, generate ->
                invitations.add(generate)
                enabled = generate && approved
                check(invitations.size <= 2)
            }
            assertEquals(if (approved) listOf(true, false) else listOf(true), invitations)
        }
    }

    @Test fun revocationOrServiceCancellationWhileOfflinePreventsRebinding() = runBlocking {
        for (stop in listOf(false, true)) {
            var enabled = true
            var reads = 0
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                maintainDeviceListener(
                    invite = false, enabled = { enabled }, local = { if (reads++ == 0) null else "wifi" },
                    waiting = {}, pause = { if (stop) awaitCancellation() else enabled = false },
                ) { _, _ -> fail("listener reactivated") }
            }
            if (stop) job.cancel()
            job.join()
            assertEquals(1, reads)
        }
    }
}
