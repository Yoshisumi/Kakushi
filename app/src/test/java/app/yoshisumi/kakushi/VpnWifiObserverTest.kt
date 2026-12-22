package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class VpnWifiObserverTest {
    private val name = " Lab \"A\" "
    private val first = "aA:bB:cc:01:02:03"
    private val second = "aa:bb:cc:01:02:04"
    private val deny = WifiPolicy(enabled = true, ssids = listOf(name), bssids = listOf(first))
    private val wifi = VpnWifiLink.wifi(1, "\"$name\"", first)
    private val mobile = VpnWifiLink(2, false)

    @Test fun redactedDefaultCanMatchUsingOnlyTheSamePhysicalNetwork() {
        val policy = WifiPolicy(enabled = true, ssids = listOf("Lab"))
        val events = VpnWifiChanges(policy)
        val redacted = VpnWifiLink.wifi(8, "<unknown ssid>", "02:00:00:00:00:00")
        val physical = VpnWifiLink.wifi(8, "\"Lab\"", first)
        assertTrue(events.shouldCapture(redacted))
        assertFalse(events.shouldCapture(redacted.withIdentity(physical)))
        assertTrue(events.shouldCapture(redacted.withIdentity(physical.copy(handle = 9))))
        assertTrue(events.shouldCapture(mobile.withIdentity(physical)))
        assertTrue(events.shouldCapture(redacted.withIdentity(null)))
    }

    @Test fun staleOrConflictingIdentityCannotCompleteAnAssociation() {
        val onlyName = wifi.copy(bssid = null)
        assertEquals(wifi, onlyName.withIdentity(wifi))
        assertEquals(onlyName, onlyName.withIdentity(wifi.copy(ssid = "new")))
        val onlyMac = wifi.copy(ssid = null)
        assertEquals(onlyMac, onlyMac.withIdentity(wifi.copy(bssid = second)))
        assertEquals(onlyMac, onlyMac.withIdentity(wifi.copy(wifi = false)))
    }

    @Test fun manualResumeSurvivesDuplicateSamplesButNotLossOfTheLink() {
        val events = VpnWifiChanges(deny)
        val transitions = mutableListOf<Boolean>()
        val vpn = VpnWifiSwitch { transitions.add(it) }
        fun observe(link: VpnWifiLink?) {
            events.update(link)?.let { vpn.publish(it); vpn.apply() }
        }
        vpn.apply()
        observe(VpnWifiLink(1, true))
        observe(VpnWifiLink(1, true).withIdentity(wifi))
        assertTrue(vpn.pauseId > 0)
        assertTrue(vpn.apply(vpn.pauseId))
        repeat(3) { observe(wifi) }
        assertEquals(0L, vpn.pauseId)
        observe(null)
        observe(wifi)
        observe(mobile)
        assertEquals(listOf(false, true, false, true), transitions)
    }

    @Test fun offlineAndBlockedAreNotEvidenceOfMobileData() {
        val events = VpnWifiChanges(deny.copy(disconnected = false, connected = false))
        assertEquals(true, events.update(null))
        assertNull(events.update(null))
        assertEquals(false, events.update(mobile))
        assertNull(events.update(mobile))
        assertEquals(true, events.update(null))
        assertEquals(false, events.update(mobile))
        assertEquals(false, events.update(VpnWifiLink(1, true)))
    }

    @Test fun transportOnlyNeedsNoIdentityAndDisabledPolicyAlwaysCaptures() {
        val anonymous = VpnWifiLink(1, true)
        val types = deny.copy(connected = false)
        assertFalse(types.needsVpnIdentity)
        assertFalse(deny.copy(match = false).needsVpnIdentity)
        assertFalse(deny.copy(ssids = emptyList(), bssids = emptyList()).needsVpnIdentity)
        val events = VpnWifiChanges(types)
        assertEquals(false, events.update(anonymous))
        assertEquals(true, events.update(mobile))
        val disabled = VpnWifiChanges(types.copy(enabled = false, disconnected = false))
        assertEquals(true, disabled.update(anonymous))
        assertNull(disabled.update(mobile))
    }

    @Test fun onlyKnownNonMatchesMayBypassAnAllowList() {
        val events = VpnWifiChanges(deny.copy(allowList = true))
        assertEquals(true, events.update(VpnWifiLink.wifi(1, "<unknown ssid>", "02:00:00:00:00:00")))
        assertNull(events.update(VpnWifiLink.wifi(1, "\"other\"", null)))
        assertNull(events.update(VpnWifiLink.wifi(1, null, second)))
        assertEquals(false, events.update(VpnWifiLink.wifi(1, "\"other\"", second)))
        assertEquals(true, events.update(VpnWifiLink.wifi(1, null, second)))
        assertNull(events.update(wifi))
        val namesOnly = VpnWifiChanges(deny.copy(allowList = true, bssids = emptyList()))
        assertEquals(false, namesOnly.update(VpnWifiLink.wifi(1, "\"other\"", null)))
        val accessPointsOnly = VpnWifiChanges(deny.copy(allowList = true, ssids = emptyList()))
        assertEquals(false, accessPointsOnly.update(VpnWifiLink.wifi(1, null, second)))
    }

    @Test fun androidQuotesAreRemovedExactlyOnceAndBinaryNamesStayUnknown() {
        val quoted = "\"literal\""
        val events = VpnWifiChanges(deny.copy(ssids = listOf(quoted, "abcd", name), bssids = emptyList()))
        assertEquals(false, events.update(VpnWifiLink.wifi(1, "\"$quoted\"", null)))
        assertEquals(true, events.update(VpnWifiLink.wifi(1, "\"literal\"", null)))
        assertNull(events.update(VpnWifiLink.wifi(1, "abcd", null)))
        assertEquals("Lab-2", VpnWifiLink.wifi(1, "Lab-2", null).ssid)
        assertNull(VpnWifiLink.wifi(1, "0x4170", null).ssid)
        assertNull(VpnWifiLink.wifi(1, "<unknown ssid>", null).ssid)
        assertEquals(false, events.update(VpnWifiLink.wifi(1, "\"abcd\"", null)))
        assertEquals(false, events.update(wifi))
        assertEquals(true, events.update(VpnWifiLink.wifi(1, "\"${name.trim()}\"", null)))
        assertEquals("VpnWifiLink", wifi.toString())
    }

    @Test fun manualResumeExpiresOnRealRoamEvenWithTheSameCaptureDecision() {
        val events = VpnWifiChanges(deny)
        assertEquals(false, events.update(VpnWifiLink.wifi(1, null, first)))
        assertNull(events.update(wifi))
        repeat(5) {
            assertNull(events.update(VpnWifiLink.wifi(1, "\"$name\"", first.uppercase())))
            assertNull(events.update(VpnWifiLink.wifi(1, "\"$name\"", null)))
        }
        assertEquals(false, events.update(VpnWifiLink.wifi(1, "\"$name\"", second)))
        assertEquals(false, events.update(wifi))
        assertEquals(false, events.update(VpnWifiLink.wifi(1, "\"other\"", first)))
        assertEquals(false, events.update(VpnWifiLink.wifi(3, "\"other\"", first)))
        assertEquals(true, events.update(VpnWifiLink.wifi(3, "\"other\"", null)))
    }

    @Test fun blockedPendingAndSupersededNetworkCallbacksCannotAuthorizeBypass() {
        val best = VpnWifiBest<Int>()
        best.available(1)
        best.capabilities(1, wifi)
        assertNull(best.current)
        best.blocked(1, false)
        assertEquals(wifi, best.current)
        best.blocked(1, true)
        assertNull(best.current)
        best.available(2)
        best.blocked(2, false)
        best.capabilities(1, wifi)
        assertNull(best.current)
        best.capabilities(2, mobile)
        best.lost(1)
        best.blocked(1, true)
        assertEquals(mobile, best.current)
        best.lost(2)
        best.capabilities(2, mobile)
        best.blocked(2, false)
        assertNull(best.current)
    }
}
