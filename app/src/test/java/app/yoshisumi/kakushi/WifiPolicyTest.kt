package app.yoshisumi.kakushi

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WifiPolicyTest {
    @get:Rule val folder = TemporaryFolder()
    private val name = " Guest, 1 "
    private val address = "aA:Bb:cC:01:02:03"
    private val allow = WifiPolicy(enabled = true, allowList = true, ssids = listOf(name), bssids = listOf(address))

    @Test fun resumeSurvivesPollingAndDuplicateCommandsUntilTheAssociationChanges() {
        val capture = WifiCapture(allow.copy(allowList = false))
        val writes = mutableListOf<Boolean>()
        fun refresh(handle: Long, mac: String, resume: Long = 0L) =
            capture.refresh(handle, true, resume, name to mac) { writes.add(it) }
        assertTrue(refresh(1, address))
        val pause = capture.pauseId
        assertTrue(pause > 0L)
        assertTrue(refresh(1, address.lowercase(), pause))
        assertEquals(0L, capture.pauseId)
        repeat(20) {
            assertFalse(refresh(1, address.uppercase()))
            assertFalse(capture.refresh(1, true, 0, "" to "") { fail("redaction is not a roam") })
            assertFalse(refresh(1, address, pause))
        }
        assertEquals(listOf(false, true), writes)

        // Roaming may keep the network handle and SSID, and both APs
        // would produce exactly the same automatic bypass decision.
        val next = "aa:bb:cc:01:02:04"
        assertTrue(refresh(1, next))
        assertNotEquals(pause, capture.pauseId)
        assertFalse(refresh(1, next, pause))
        assertTrue(refresh(1, next, capture.pauseId))
        assertTrue(refresh(2, next))
        assertEquals(listOf(false, true, false, true, false), writes)
    }

    @Test fun completingPartialIdentityKeepsTheOverrideButLearnsTheNewIdentifier() {
        for (initial in listOf("" to address, name to "")) {
            val capture = WifiCapture(allow.copy(allowList = false))
            val writes = mutableListOf<Boolean>()
            fun poll(ids: Pair<String, String>, resume: Long = 0L) =
                capture.refresh(11, true, resume, ids) { writes.add(it) }
            assertTrue(poll(initial))
            assertTrue(poll(initial, capture.pauseId))
            assertFalse(poll(name to address))
            assertFalse(poll("" to ""))
            assertFalse(poll(initial))
            val changed = if (initial.first.isEmpty()) "other" to address else name to "aa:bb:cc:01:02:04"
            assertTrue(poll(changed))
            assertEquals(listOf(false, true, false), writes)
        }
    }

    @Test fun staleResumeCannotFollowTwoPausedNetworksOrAReconnect() {
        val capture = WifiCapture(allow)
        val writes = mutableListOf<Boolean>()
        fun refresh(ssid: String, resume: Long = 0L) =
            capture.refresh(12, true, resume, ssid to "") { writes.add(it) }
        assertTrue(refresh("first"))
        val old = capture.pauseId
        assertTrue(refresh("second", old))
        assertTrue(capture.pauseId > old)
        assertTrue(refresh("first"))
        assertFalse(refresh("first", old))
        val returned = capture.pauseId
        assertTrue(capture.refresh(12, true, returned, "first" to "", switchedDuringRead = true) {
            fail("a switch during identity lookup must invalidate the tap")
        })
        assertNotEquals(returned, capture.pauseId)
        assertEquals(listOf(false), writes)
        assertTrue(refresh("first", capture.pauseId))
        assertFalse(refresh(name))
        assertTrue(refresh("first"))
        assertEquals(listOf(false, true, false), writes)
    }

    @Test fun transportOnlyPolicyAndUnknownTransportResumeOnlyForTheCurrentLink() {
        fun session() = WifiCapture(allow.copy(connected = false, disconnected = false))
        val writes = mutableListOf<Boolean>()
        fun WifiCapture.update(handle: Long?, wifi: Boolean?, resume: Long = 0L): Boolean {
            assertFalse(needsIdentity(wifi))
            return refresh(handle, wifi, resume, null) { writes.add(it) }
        }
        val first = session()
        assertTrue(first.update(null, null))
        assertTrue(first.update(null, null, first.pauseId))
        assertFalse(first.update(null, null))
        assertTrue(first.update(4, false))
        assertTrue(first.update(4, false, first.pauseId))
        assertTrue(first.update(4, true))
        assertTrue(first.update(4, true, first.pauseId))
        assertFalse(first.update(4, true))
        assertTrue(session().update(4, true))
        assertEquals(listOf(false, true, false, true, false, true, false), writes)
        val off = WifiCapture(allow.copy(enabled = false))
        assertTrue(off.update(8, true))
        assertEquals(0L, off.pauseId)
        assertFalse(off.update(8, true, 1))
    }

    @Test fun failedOrCancelledResumeNeverCommitsCapture() {
        SessionWorker().use { session ->
            val capture = WifiCapture(allow) { session.active.ensureActive() }
            val identity = "unlisted" to ""
            assertTrue(capture.needsIdentity(true))
            capture.refresh(5, true, 0, identity) { assertFalse(it) }
            val pause = capture.pauseId
            assertEquals("tproxy", assertThrows(CoreFailure::class.java) {
                capture.refresh(5, true, pause, identity) { throw CoreFailure("tproxy") }
            }.reason)
            assertEquals(pause, capture.pauseId)
            assertFalse(capture.refresh(5, true, 0, identity) { fail("a poll retried the failed resume") })
            session.stop()
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                capture.refresh(5, true, pause, identity) {
                    fail("a stopped session must not reinstall routes")
                }
            }
            assertEquals(pause, capture.pauseId)
        }
    }

    @Test fun restoredPageWaitsForAConfirmedCaptureMode() {
        val loading: NetworkSnapshot? = null
        assertNull(loading.wifiPolicyAllowed)
        assertNull(NetworkSnapshot.Damaged.wifiPolicyAllowed)
        assertNull(NetworkSnapshot.Unavailable.wifiPolicyAllowed)
        fun allowed(mode: CaptureMode) = NetworkSnapshot.Ready(NetworkSettings(captureMode = mode)).wifiPolicyAllowed
        assertEquals(true, allowed(CaptureMode.TPROXY))
        assertEquals(true, allowed(CaptureMode.EBPF))
        assertEquals(true, allowed(CaptureMode.VPN))
        assertEquals(false, NetworkSnapshot.Ready(NetworkSettings(routeSystemTraffic = false)).wifiPolicyAllowed)
    }

    @Test fun anOpenDraftCannotMoveBetweenVpnAndRootFiles() {
        fun inMode(mode: CaptureMode) = NetworkSnapshot.Ready(NetworkSettings(captureMode = mode))
        assertFalse(inMode(CaptureMode.VPN).wifiPolicyModeChanged(null))
        assertFalse(inMode(CaptureMode.VPN).wifiPolicyModeChanged(true))
        assertTrue(inMode(CaptureMode.VPN).wifiPolicyModeChanged(false))
        for (mode in listOf(CaptureMode.TPROXY, CaptureMode.EBPF)) {
            assertTrue(inMode(mode).wifiPolicyModeChanged(true))
            assertFalse(inMode(mode).wifiPolicyModeChanged(false))
        }
        assertFalse(NetworkSnapshot.Damaged.wifiPolicyModeChanged(true))
        assertFalse(NetworkSnapshot.Unavailable.wifiPolicyModeChanged(false))
        assertFalse(NetworkSnapshot.Ready(NetworkSettings(routeSystemTraffic = false)).wifiPolicyModeChanged(false))
    }

    @Test fun absentPolicyDefaultsToUnrestrictedCapture() {
        val file = File(folder.root, "wifi")
        val defaults = WifiPolicyFile(file).read()
        assertFalse(file.exists())
        assertFalse(defaults.enabled || defaults.logging || defaults.allowList)
        assertTrue(defaults.connected && defaults.disconnected && defaults.match)
        assertTrue(defaults.ssids.isEmpty() && defaults.bssids.isEmpty())
        val off = allow.copy(enabled = false, connected = false, disconnected = false)
        assertTrue(off.shouldCapture(true, "other", null))
        assertTrue(off.shouldCapture(false, null, null))
        assertTrue(off.shouldCaptureWithoutIdentity())
    }

    @Test fun transportSwitchesPrecedeMatchingAndLoggingHasNoRoutingEffect() {
        for (logging in listOf(false, true)) {
            val cellOnly = allow.copy(connected = false, logging = logging)
            assertFalse(cellOnly.shouldCapture(true, name, address))
            assertTrue(cellOnly.shouldCapture(false, null, null))
            val wifiOnly = allow.copy(disconnected = false, match = false, logging = logging)
            assertFalse(wifiOnly.shouldCapture(false, name, address))
            assertTrue(wifiOnly.shouldCapture(true, null, null))
            assertTrue(wifiOnly.shouldCapture(true, "elsewhere", null))
            assertFalse(cellOnly.copy(match = false).shouldCapture(true, name, null))
        }
    }

    @Test fun eitherIdentifierMatchesExactlyWithOnlyMacCaseIgnored() {
        for (listed in listOf(true, false)) {
            val policy = allow.copy(allowList = listed)
            assertEquals(listed, policy.shouldCapture(true, name, "00:01:02:03:04:05"))
            assertEquals(listed, policy.shouldCapture(true, "Other", address.lowercase()))
            assertEquals(listed, policy.shouldCapture(true, null, address.uppercase()))
            assertEquals(listed, policy.shouldCapture(true, name, null))
            assertEquals(!listed, policy.shouldCapture(true, name.lowercase(), null))
            assertEquals(!listed, policy.shouldCapture(true, name.trim(), null))
            assertEquals(!listed, policy.shouldCapture(true, name.trimStart(), null))
            assertEquals(!listed, policy.shouldCapture(true, name.trimEnd(), null))
            assertEquals(!listed, policy.shouldCapture(true, "*", address.dropLast(1)))
            assertEquals(!listed, policy.shouldCapture(true, "\"$name\"", null))
        }
    }

    @Test fun missingIdentifiersNeverMatchAndUnknownTransportRequiresBothBranches() {
        val deny = allow.copy(allowList = false)
        for (policy in listOf(allow, deny)) {
            assertEquals(!policy.allowList, policy.shouldCapture(true, null, null))
            assertEquals(!policy.allowList, policy.shouldCaptureWithoutIdentity(true))
            assertEquals(!policy.allowList, policy.shouldCaptureWithoutIdentity())
            assertEquals(!policy.allowList, policy.copy(ssids = emptyList(), bssids = emptyList())
                .shouldCapture(true, name, address))
            assertTrue(policy.shouldCaptureWithoutIdentity(false))
            assertFalse(policy.copy(disconnected = false).shouldCaptureWithoutIdentity())
            assertFalse(policy.copy(connected = false).shouldCaptureWithoutIdentity())
            assertTrue(policy.copy(match = false).shouldCaptureWithoutIdentity())
        }
        assertTrue(allow.shouldCapture(true, "<unknown ssid>", address))
        assertTrue(allow.shouldCapture(true, name, "02:00:00:00:00:00"))
    }

    @Test fun rejectPlaceholdersMalformedMacControlsAndOverlongUtf8() {
        assertTrue(validWifiSsid("空".repeat(10) + "  "))
        assertTrue(validWifiSsid("A".repeat(32)))
        for (bad in listOf("", "   ", "<unknown ssid>", "\"<UNKNOWN SSID>\"", "\"\"", "A\u0000B",
            "a\nb", "a\rb", "\uD800", "空".repeat(11), "A".repeat(33))) {
            val invalid = allow.copy(ssids = listOf(bad))
            assertFalse(invalid.valid())
            assertFalse(invalid.shouldCapture(true, bad, null))
        }
        for (bad in listOf("", "02:00:00:00:00:00", "00:00:00:00:00:00", "fF:FF:ff:FF:FF:ff",
            "00:ab:01:02:03", "ab-cd-ef-12-34-56", "gg:bb:cc:dd:ee:ff", "$address ")) {
            val invalid = allow.copy(bssids = listOf(bad))
            assertFalse(invalid.valid())
            assertFalse(invalid.shouldCapture(true, null, bad))
        }
        assertFalse(allow.copy(ssids = List(WIFI_LIST_LIMIT + 1) { "A" }).valid())
        assertFalse(allow.copy(bssids = List(WIFI_LIST_LIMIT + 1) { address }).valid())
    }

    @Test fun roundTripPreservesWhitespacePunctuationUnicodeAndInactiveOptions() {
        val path = File(folder.root, "wifi")
        val ui = WifiPolicyFile(path)
        val service = WifiPolicyFile(path)
        val policy = allow.copy(enabled = false, connected = false, disconnected = false, match = false,
            logging = true, ssids = listOf(name, "旅館", "a=b:#\\! \"x\" ", " a ", "a", "A"))
        ui.write(policy)
        assertEquals(policy, service.read())
        assertFalse(policy.toString().contains(name))
        assertFalse(policy.toString().contains(address))
        assertThrows(InvalidWifiPolicy::class.java) { ui.write(policy.copy(ssids = listOf(""))) }
        assertEquals(policy, service.read())
        ui.write(allow)
        assertEquals(allow, service.read())
        assertEquals(listOf("wifi"), folder.root.list()?.toList())
    }

    @Test fun onlyAProvenMissingFileCanSelectDefaultsAndDiagnosticsStayPrivate() {
        val path = File(folder.root, "wifi")
        val store = WifiPolicyFile(path)
        store.write(allow)
        val raw = path.readText()
        for (broken in listOf("", "enabled=true", raw.replace("enabled=true", "enabled=PRIVATE"),
            raw.replace("ssids=1", "ssids=PRIVATE"), raw.replace("ssids=1", "ssids=999999"),
            raw.replace("ssids.0=", "missing="), raw + "bad=\\uPXYZ\n", "x".repeat(131073))) {
            path.writeText(broken)
            val error = assertThrows(InvalidWifiPolicy::class.java) { store.read() }
            assertNull(error.cause)
            assertFalse(error.toString().contains("PRIVATE"))
            assertFalse(error.toString().contains(name))
        }
        assertThrows(IOException::class.java) { WifiPolicyFile(folder.newFolder("unreadable")).read() }
    }

    @Test fun draftSurvivesReattachmentRetainsDisabledListsAndGuardsExitAndSave() = runBlocking {
        var stored = allow
        var commits = 0
        val draft = WifiPolicyDraft(this, { stored }) { stored = it; commits++; true }
        draft.load()
        coroutineContext.job.children.toList().joinAll()
        assertFalse(draft.dirty)
        assertFalse(draft.interceptBack)
        assertTrue(draft.requestBack())
        draft.add(bssid = false)
        draft.ssids.last().input.setTextAndPlaceCursorAtEnd(" Added ")
        draft.edit { it.copy(enabled = false) }
        draft.add(bssid = true)
        draft.edit { it.copy(logging = true) }
        draft.load()
        assertEquals(1, draft.bssids.size)
        assertEquals(" Added ", draft.ssids.last().value)
        assertTrue(draft.interceptBack)
        assertFalse(draft.requestBack())
        assertEquals(R.string.discard_changes, draft.prompt)
        draft.save()
        assertFalse(draft.saving)
        draft.prompt = null
        draft.save()
        assertTrue(draft.saving)
        assertFalse(draft.requestBack())
        draft.save()
        coroutineContext.job.children.toList().joinAll()
        assertTrue(draft.saved)
        assertEquals(1, commits)
        assertEquals(allow.copy(enabled = false, ssids = listOf(name, " Added ")), stored)
    }

    @Test fun disablingAllowsRemovalOfAnUnfinishedEntryBeforeSave() = runBlocking {
        var stored = allow
        val draft = WifiPolicyDraft(this, { stored }) { stored = it; true }
        draft.load()
        coroutineContext.job.children.toList().joinAll()
        draft.add(bssid = true)
        draft.edit { it.copy(enabled = false) }
        assertFalse(draft.listEnabled)
        assertFalse(draft.canRemove(valid = true))
        assertTrue(draft.canRemove(validWifiBssid(draft.bssids.last().value)))
        draft.bssids.removeAt(draft.bssids.lastIndex)
        draft.save()
        assertFalse(draft.canRemove(valid = false))
        coroutineContext.job.children.toList().joinAll()
        assertEquals(allow.copy(enabled = false), stored)
    }

    @Test fun invalidDraftOrAnotherWindowsUpdateNeverReplacesTheCommittedPolicy() = runBlocking {
        var stored = allow
        val draft = WifiPolicyDraft(this, { stored }) { error("unexpected write") }
        draft.load()
        coroutineContext.job.children.toList().joinAll()
        draft.add(bssid = true)
        draft.save()
        assertEquals(R.string.wifi_invalid_bssid, draft.prompt)
        draft.prompt = null
        draft.bssids.last().input.setTextAndPlaceCursorAtEnd("ae:01:23:45:67:89")
        stored = allow.copy(logging = true)
        draft.save()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.wifi_changed, draft.prompt)
        assertTrue(draft.dirty)
        assertFalse(draft.saved || draft.saving)
    }

    @Test fun repairChecksForAConcurrentRecoveryAndNeedsExplicitReset() = runBlocking {
        var stored: WifiPolicy? = null
        val draft = WifiPolicyDraft(this, { stored ?: throw InvalidWifiPolicy() }) { stored = it; true }
        draft.load()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.wifi_damaged, draft.readError)
        assertFalse(draft.interceptBack)
        draft.prompt = R.string.wifi_reset_hint
        assertTrue(draft.interceptBack)
        assertFalse(draft.requestBack())
        draft.prompt = null
        draft.save()
        assertFalse(draft.saving)
        stored = allow
        draft.save(reset = true)
        assertTrue(draft.interceptBack)
        assertFalse(draft.requestBack())
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.wifi_changed, draft.prompt)
        assertEquals(allow, stored)
        assertTrue(draft.interceptBack)
        draft.prompt = null
        assertFalse(draft.interceptBack)
        stored = null
        draft.save(reset = true)
        coroutineContext.job.children.toList().joinAll()
        assertTrue(draft.saved)
        assertEquals(WifiPolicy(), stored)
    }
}
