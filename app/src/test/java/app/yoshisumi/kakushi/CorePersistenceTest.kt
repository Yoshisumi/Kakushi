package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class CorePersistenceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun upgradeFrom032UsesExistingSnapshotEvenWithALegacyCache() {
        val source = temp.newFolder("mihomo")
        val cache = File(source, "cache.db").apply { writeText("legacy") }
        val home = temp.newFolder("concord", "mihomo")
        val snapshot = File(home, ".kakushi-selections.json")
        val saved = """{"Pick":"REJECT","GLOBAL":"Pick"}"""
        snapshot.writeText(saved)
        val store = ProfileStore(temp.root) { "legacy" }
        val choices = CoreSelections(temp.root, store.current())
        choices.open { error("0.3.2 choices must take precedence") }
        assertEquals("REJECT", choices.current().getString("Pick"))
        assertEquals("Pick", choices.current().getString("GLOBAL"))
        assertEquals(saved, snapshot.readText())
        assertEquals("legacy", cache.readText())
    }

    @Test fun storedChoicesSurviveRestartAndAreScopedToOneProfile() {
        val source = temp.newFolder()
        val first = CoreSelections(temp.root, source)
        first.open { JSONObject().put("Pick", "REJECT") }
        first.open { error("migration must be durable before a new selection") }
        first.select("GLOBAL", "Pick")
        val restored = CoreSelections(temp.root, source)
        restored.open { error("must not reread legacy cache") }
        assertEquals("Pick", restored.current().getString("GLOBAL"))
        assertEquals("REJECT", restored.current().getString("Pick"))
        val second = CoreSelections(temp.root, temp.newFolder())
        second.open { JSONObject() }
        assertEquals(0, second.current().length())
        restored.reset()
        first.open { error("reset must override legacy cache") }
        assertEquals(0, first.current().length())
        File(temp.root, "concord/${source.name}/.kakushi-selections.json").writeText("broken")
        assertEquals("selection", assertThrows(CoreFailure::class.java) { first.open() }.reason)
    }

    @Test fun composingAgainBindsManualChoicesToSourcesNotReusedSlots() {
        val profile = temp.newFolder()
        val a = temp.newFolder().name
        val b = temp.newFolder().name
        fun open(vararg ids: String) = CoreSelections(temp.root, profile, ids.toList()).apply { open { JSONObject() } }
        open(a, b).apply {
            select("GLOBAL", "Pick")
            select("Pick", "[1] Tokyo")
            select("Other", "[2] Tokyo")
        }
        val swapped = open(b, a)
        assertEquals("[2] Tokyo", swapped.current().getString("Pick"))
        assertEquals("[1] Tokyo", swapped.current().getString("Other"))
        assertEquals("Pick", swapped.current().getString("GLOBAL"))
        swapped.select("GLOBAL", "[2] Tokyo")
        val previous = open(a, b)
        assertEquals("[1] Tokyo", previous.current().getString("GLOBAL"))
        assertEquals("selection", assertThrows(CoreFailure::class.java) { open(b) }.reason)
        assertEquals("selection", assertThrows(CoreFailure::class.java) { open() }.reason)
        assertEquals("[1] Tokyo", open(a, b).current().getString("Pick"))
        CoreSelections(temp.root, profile).reset()
        assertEquals(0, open(b).current().length())
    }

    @Test fun failureReportIsOneShotAndUnknownDetailsAreNeverPersisted() {
        val store = ServiceFailure(temp.root)
        store.record("unknown raw profile details", 1234)
        assertEquals("1234:failed", File(temp.root, "service-failure").readText())
        val failure = FailureReport(1234, R.string.failed)
        assertEquals(listOf(failure), store.reports())
        store.acknowledge(failure)
        assertTrue(store.reports().isEmpty())
        store.record("core_lost")
        assertEquals(R.string.core_lost, ServiceFailure(temp.root).reports().single().message)
        for ((reason, title) in listOf("foreground" to R.string.denied, "overrides" to R.string.ov_error,
            "network_settings" to R.string.net_io_error, "selection_save" to R.string.core_selection_save)) {
            store.record(reason)
            val current = store.reports().single()
            assertEquals(title, current.message)
            store.acknowledge(current)
            assertTrue(store.reports().isEmpty())
        }
        store.record("core_lost")
        store.prepareStart()
        assertTrue(store.reports().isEmpty())
    }

    @Test fun backgroundRestartAndLateDismissalCannotLoseAnUnconfirmedChoice() {
        val service = ServiceFailure(temp.root)
        val ui = ServiceFailure(temp.root)
        service.record("selection_save", 1)
        service.prepareStart()
        val report = ui.reports().single()
        val state = Dashboard(ui::acknowledge)
        state.servicePhase("running", 11)
        state.reportFailure(report)
        val first = checkNotNull(state.notice)
        assertEquals(R.string.core_selection_save, first.message)
        state.reportFailure(report)
        assertSame(first, state.notice)
        // Disposing a window is not an acknowledgement. A later start can
        // produce a new warning before the old dismissal reaches disk.
        assertEquals(report, ui.reports().single())
        service.record("selection_save", 2)
        state.dismiss(first)
        val latest = ui.reports().single()
        assertEquals(2L, latest.at)
        state.reportFailure(latest)
        state.dismiss(checkNotNull(state.notice))
        assertTrue(ui.reports().isEmpty())
        state.reportFailure(latest)
        assertNull(state.notice)
        state.reportFailure(FailureReport(3, R.string.core_lost))
        assertNull(state.notice) // Do not claim that a healthy new session has stopped.
    }

    @Test fun aFailedRestartMustNotOverwriteAnUnacknowledgedChoice() {
        val service = ServiceFailure(temp.root)
        val client = ServiceFailure(temp.root)
        service.record("selection_save", 1)
        service.prepareStart()
        service.record("profile", 2)
        val failure = FailureReport(2, R.string.profile_failed)
        val warning = FailureReport(1, R.string.core_selection_save)
        assertEquals(listOf(failure, warning), client.reports())
        client.acknowledge(failure)
        assertEquals(listOf(warning), client.reports())
        service.record("core_lost", 3)
        service.prepareStart()
        assertEquals(listOf(warning), client.reports())
        client.acknowledge(warning)
        assertTrue(service.reports().isEmpty())
    }

    @Test fun twoReportsArePresentedAndAcknowledgedExactlyOnce() {
        val failure = FailureReport(2, R.string.profile_failed)
        val warning = FailureReport(1, R.string.core_selection_save)
        for (first in listOf(failure, warning)) {
            val confirmed = mutableListOf<FailureReport>()
            val state = Dashboard { confirmed += it }
            state.servicePhase("idle", 1)
            state.reportFailure(first)
            val initial = checkNotNull(state.notice)
            state.reportFailure(failure)
            state.reportFailure(warning)
            val primary = checkNotNull(state.notice)
            assertEquals(failure, primary.report)
            if (first == failure) assertSame(initial, primary)
            state.dismiss(primary)
            assertEquals(warning, state.notice?.report)
            if (first == warning) assertSame(initial, state.notice)
            state.dismiss(checkNotNull(state.notice))
            assertEquals(listOf(failure, warning), confirmed)
            state.reportFailure(failure)
            state.reportFailure(warning)
            assertNull(state.notice)
        }
    }

    @Test fun rebindHidesOutdatedStopReportsButKeepsTheSelectionWarning() {
        val state = Dashboard()
        val stop = FailureReport(1, R.string.core_lost)
        state.servicePhase("idle", 1)
        state.reportFailure(stop)
        state.phase = "checking"
        state.reportFailure(stop)
        assertNull(state.notice)
        state.servicePhase("running", 2)
        assertNull(state.notice)
        state.servicePhase("idle", 2)
        assertNull(state.notice)
        val choice = FailureReport(2, R.string.core_selection_save)
        state.reportFailure(choice)
        state.phase = "checking"
        state.servicePhase("running", 3)
        assertEquals(choice, state.notice?.report)
        state.error = R.string.import_failed
        assertEquals(R.string.import_failed, state.error)
        state.error = null
        assertEquals(choice, state.notice?.report)
    }

    @Test fun idleRebindRequiresTheStopReportToStillExistAfterAnUnseenSession() = runBlocking {
        for (withWarning in listOf(false, true)) {
            val store = ServiceFailure(temp.newFolder())
            if (withWarning) store.record("selection_save", 1)
            store.record("profile", 2)
            val state = Dashboard(store::acknowledge)
            fun rebind(id: Long) {
                state.phase = "checking"
                state.servicePhase("idle", id)
                assertNotEquals(R.string.profile_failed, state.error)
                store.reports().forEach(state::reportFailure)
            }
            rebind(10)
            val first = checkNotNull(state.notice)
            assertTrue(first.claimFeedback())
            rebind(11)
            assertSame(first, state.notice)
            assertFalse(first.claimFeedback())
            // A tile starts and stops before connect while the UI is unbound.
            SessionWorker().use { session ->
                session.prepareReports(store::prepareStart)
                session.stop()
                withTimeout(5_000) { session.afterReportPreparation {}.join() }
            }
            rebind(13)
            state.dismiss(first)
            assertEquals(if (withWarning) R.string.core_selection_save else null, state.error)
            assertEquals(store.reports().singleOrNull(), state.notice?.report)
        }
    }

    private class TestRpc(val answer: () -> JSONObject) : ConcordRpc {
        override fun call(method: String, params: JSONObject, timeoutMs: Long) = answer()
    }

    @Test fun aDelayedReplyAndOneOmittedTunSampleCanRecoverButCannotAlternateForever() {
        val missing = TestRpc { JSONObject() }
        val timeout = TestRpc { throw CoreFailure("timeout") }
        val good = TestRpc { JSONObject().put("tun", JSONObject()) }
        for ((first, second) in listOf(missing to timeout, timeout to missing)) {
            val health = ConcordHealth(inheritedTun = true)
            health.check(first)
            health.check(second)
            health.check(good)
            health.check(first)
            health.check(second)
            assertEquals("core_lost", assertThrows(CoreFailure::class.java) { health.check(first) }.reason)
        }
    }

    @Test fun concordReleasesItsWorkingProfileBeforeWaitingForProvidersOrReturningAnError() {
        var removed = false
        var rejected = false
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                when (method) {
                    "config.apply" -> {
                        assertFalse(removed)
                        if (rejected) throw CoreFailure("concord_rejected")
                        return JSONObject().put("warnings", JSONArray())
                    }
                    "config.general" -> {
                        assertTrue(removed)
                        return JSONObject("""{"mode":"rule","port":0,"socksPort":0,"mixedPort":0,
                            "redirPort":0,"tproxyPort":0,"allowLan":false}""")
                    }
                    "provider.list" -> { assertTrue(removed); throw CoreFailure("timeout") }
                    else -> error(method)
                }
            }
        }
        for (reject in listOf(false, true)) {
            removed = false
            rejected = reject
            val error = assertThrows(CoreFailure::class.java) {
                startConcord(rpc, Ports(0, 0, 0), providers = ConcordProviders(1)) { removed = true }
            }
            assertEquals(if (reject) "concord_rejected" else "timeout", error.reason)
            assertTrue(removed)
        }
    }

    @Test fun interruptedConcordStartDoesNotLeaveCopiesOrEraseTheOriginalAndCaches() {
        val store = ProfileStore(temp.root) { "legacy" }
        val home = temp.newFolder("concord", "mihomo")
        val profile = temp.newFolder("mihomo")
        val original = File(profile, CONFIG).apply { writeText("original") }
        val cache = File(home, "cache.db").apply { writeText("keep") }
        val staged = File(home, ".staged-1234").apply { writeText("partial") }
        val generated = File(home, CONFIG).apply { writeText("generated") }
        val link = File(home.parentFile, "00000000-0000-0000-0000-000000000000")
        java.nio.file.Files.createSymbolicLink(link.toPath(), profile.toPath())
        store.exclusive { store.clearConcordStaging() }
        assertFalse(staged.exists())
        assertFalse(generated.exists())
        assertEquals("original", original.readText())
        assertEquals("keep", cache.readText())
        assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
        link.delete()
    }

    @Test fun slowMutationIsReconciledOnceOrStopsTheSession() {
        var committed = true
        val calls = mutableListOf<String>()
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                calls += method
                if (method == "config.patch" || method == "proxy.select") throw CoreFailure("timeout")
                assertEquals(4_000L, timeoutMs)
                return when (method) {
                    "config.general" -> JSONObject().put("mode", if (committed) "global" else "rule")
                    "proxy.groups" -> JSONObject().put("groups", JSONArray().put(JSONObject()
                        .put("type", "Selector").put("name", "Pick")
                        .put("now", if (committed) "B" else "A")))
                    else -> error(method)
                }
            }
        }
        assertTrue(rpc.choose("Pick", "B"))
        rpc.changeMode("global")
        committed = false
        assertEquals("core_lost", assertThrows(CoreFailure::class.java) { rpc.choose("Pick", "B") }.reason)
        assertEquals("core_lost", assertThrows(CoreFailure::class.java) { rpc.changeMode("global") }.reason)
        val expected = listOf("proxy.select", "proxy.groups", "config.patch", "config.general")
        assertEquals(expected + expected, calls)
        assertEquals("failed", assertThrows(CoreFailure::class.java) {
            TestRpc { throw CoreFailure("failed") }.choose("Pick", "B")
        }.reason)
        assertFalse(TestRpc { JSONObject().put("changed", false) }.choose("Pick", "A"))
    }

    @Test fun transientTunStatsContentionIsNotAStoppedTunnel() {
        val health = ConcordHealth(inheritedTun = true)
        val missing = TestRpc { JSONObject() }
        health.check(missing)
        health.check(TestRpc { JSONObject().put("tun", JSONObject()) })
        health.check(missing)
        assertEquals("core_lost", assertThrows(CoreFailure::class.java) { health.check(missing) }.reason)
    }

    @Test fun oneSlowDiagnosticCannotKillTheTunnelButADisconnectCan() {
        val health = ConcordHealth(inheritedTun = true)
        val delayed = TestRpc { throw CoreFailure("timeout") }
        health.check(delayed)
        health.check(TestRpc { JSONObject().put("tun", JSONObject()) })
        health.check(delayed)
        assertEquals("core_lost", assertThrows(CoreFailure::class.java) { health.check(delayed) }.reason)
        val offline = TestRpc { throw CoreFailure("offline") }
        assertEquals("offline", assertThrows(CoreFailure::class.java) { health.check(offline) }.reason)
    }

    @Test fun providerFirstLoadMustBePopulatedAndSubsequentChangesAreSignalled() {
        val updates = AtomicInteger()
        val providers = ConcordProviders(1) { updates.incrementAndGet() }
        val info = JSONObject().put("count", 0)
        val rpc = TestRpc { JSONObject().put("providers", JSONArray().put(info)).put("warnings", JSONArray()) }
        assertEquals("concord_provider", assertThrows(CoreFailure::class.java) { providers.await(rpc, 1) }.reason)
        info.put("updatedAt", 1)
        assertThrows(CoreFailure::class.java) { providers.await(rpc, 1) }
        info.put("count", 1)
        providers.await(rpc)
        val event = JSONObject().put("type", "resourceUpdate").put("kind", "ruleProvider")
        providers.event(event.put("phase", "updating"))
        providers.event(event.put("phase", "updated"))
        assertEquals(1, updates.get())
        providers.event(event.put("phase", "failed"))
        providers.checkCurrent(rpc)
        assertEquals(2, updates.get())
        info.put("count", 0)
        assertThrows(CoreFailure::class.java) { providers.checkCurrent(rpc) }
    }

    @Test fun providerResyncReopensBeforeValidatingAndChecksCurrentWarnings() {
        val calls = mutableListOf<String>()
        val providers = ConcordProviders(1, { calls += "open" }) { calls += "enqueue" }
        val warnings = JSONArray()
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                calls += method
                return if (method == "provider.list") {
                    JSONObject("""{"providers":[{"count":4,"updatedAt":123}]}""")
                } else JSONObject().put("warnings", warnings)
            }
        }
        providers.await(rpc)
        calls.clear()
        providers.resync()
        assertEquals(listOf("enqueue"), calls)
        providers.checkCurrent(rpc)
        assertEquals(listOf("enqueue", "open", "provider.list", "core.lastWarnings"), calls)
        warnings.put(JSONObject().put("code", "proxy_quarantined"))
        assertEquals("concord_incompatible", assertThrows(CoreFailure::class.java) {
            providers.checkCurrent(rpc)
        }.reason)
    }
}
