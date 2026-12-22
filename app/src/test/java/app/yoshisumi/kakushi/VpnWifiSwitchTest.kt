package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class VpnWifiSwitchTest {
    @Test fun onlyPublishTheLatestDecisionWhenNetworkChangesDuringPause() {
        val moves = mutableListOf<Boolean>()
        lateinit var session: VpnWifiSwitch
        session = VpnWifiSwitch {
            moves += it
            if (!it) session.publish(true)
        }
        session.apply()
        session.publish(false)
        session.apply()
        assertEquals(listOf(false, true), moves)
        assertEquals(0L, session.pauseId)
    }

    @Test fun defaultCaptureAndPermissionScope() {
        val moves = mutableListOf<Boolean>()
        val session = VpnWifiSwitch { moves += it }
        assertTrue(session.apply())
        session.publish(true)
        session.apply()
        assertTrue(moves.isEmpty())
        val policy = WifiPolicy(enabled = true)
        assertFalse(policy.needsVpnIdentity)
        val named = policy.copy(ssids = listOf("example"))
        assertTrue(named.needsVpnIdentity)
        assertFalse(named.copy(enabled = false).needsVpnIdentity)
        assertFalse(named.copy(connected = false).needsVpnIdentity)
        assertFalse(named.copy(match = false).needsVpnIdentity)
    }

    @Test fun bypassAtStartupAndOnlyResumeTheCurrentNetwork() {
        val moves = mutableListOf<Boolean>()
        val session = VpnWifiSwitch { moves += it }
        session.publish(false)
        assertTrue(session.apply())
        val first = session.pauseId
        assertTrue(first > 0)
        session.publish(false)
        assertFalse(session.apply(first))
        session.apply()
        assertNotEquals(first, session.pauseId)
        assertEquals(listOf(false), moves)
        assertTrue(session.apply(session.pauseId))
        assertFalse(session.apply())
        assertEquals(0L, session.pauseId)
        session.publish(false)
        session.apply()
        session.publish(true)
        session.apply()
        assertEquals(listOf(false, true, false, true), moves)
    }

    @Test fun latestWinsAndFailedRestoreNeverReportsCapture() {
        val session = VpnWifiSwitch { if (it) throw CoreFailure("core_lost") }
        session.publish(true)
        session.publish(false)
        session.apply()
        val pause = session.pauseId
        assertThrows(CoreFailure::class.java) { session.apply(pause) }
        assertEquals(pause, session.pauseId)
        assertTrue(pause > 0)
    }

    @Test fun pauseIsTemporaryAndEditsAreDeferredUntilResume() {
        for (start in listOf("global", "rule", "direct")) {
            val calls = mutableListOf<Pair<String, Boolean>>()
            val mode = SessionMode(start) { name, wifi -> calls.add(name to wifi) }
            val session = VpnWifiSwitch(mode::capture)
            session.publish(false)
            session.apply()
            session.publish(false)
            session.apply()
            val paused = if (start == "direct") emptyList() else listOf("direct" to true)
            assertEquals(paused, calls)
            assertEquals(start, mode.requested)
            session.publish(true)
            session.apply()
            if (start == "direct") assertTrue(calls.isEmpty())
            else assertEquals(paused + (start to true), calls)
            mode.select("rule")
            calls.clear()
            session.publish(false)
            session.apply()
            mode.select("global")
            assertEquals("global", mode.requested)
            assertEquals(listOf("direct" to true), calls)
            assertTrue(session.apply(session.pauseId))
            mode.select("rule")
            assertEquals(listOf("direct" to true, "global" to true, "rule" to false), calls)
        }
    }
}
