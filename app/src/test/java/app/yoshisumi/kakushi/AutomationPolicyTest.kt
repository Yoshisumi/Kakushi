package app.yoshisumi.kakushi

import androidx.compose.runtime.snapshots.Snapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AutomationPolicyTest {
    @Test fun notificationStopHasDistinctPendingIntentIdentityForEveryService() {
        for (id in listOf(1L, 12L, (1L shl 32) + 12, Long.MAX_VALUE)) {
            val action = notificationStopAction(id)
            assertEquals(id, notificationStopTarget(action))
            assertNotEquals(notificationStopAction(id - 1), action)
        }
        for (action in listOf(null, STOP, "$STOP.-1", "$STOP.0", "$STOP.01", "$STOP.2.1", "$TOGGLE.8"))
            assertNull(notificationStopTarget(action))
    }

    @Test fun pickerReturningDuringAnotherOperationReportsRejectionWithoutStartingASecondImport() = runBlocking {
        val state = Dashboard().apply { phase = "idle"; profile = "original"; importing = true }
        var reads = 0
        fun submit() = state.loadProfile(this, null) { reads++; "picked" }
        submit()
        assertEquals(R.string.import_busy, state.error)
        assertTrue(state.importing)
        assertEquals("original", state.profile)
        state.importing = false
        state.error = null
        state.preparing = true
        submit()
        assertEquals(R.string.import_busy, state.error)
        state.preparing = false
        for (phase in listOf("starting", "stopping")) {
            state.error = null
            state.phase = phase
            submit()
            assertEquals(R.string.p_disconnect, state.error)
        }
        assertEquals(0, reads)
        assertFalse(state.importing)

        // A file result can arrive before the first service response on rebind.
        state.phase = "checking"
        submit()
        assertTrue(state.importing)
        assertEquals(0, reads)
        Snapshot.withMutableSnapshot { state.servicePhase("idle", 1L) }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(1, reads)
        assertEquals("picked", state.profile)
        assertNull(state.error)
        state.phase = "idle"
        state.loadProfile(this, null) { throw ProfileBusy() }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.p_disconnect, state.error)
    }

    @Test fun incomingImportOwnsItsOutcomeAcrossRotationAndOtherWindows() = runBlocking {
        val link = AutomationLink("https://example.org/a", "example.org", "example.org")
        val state = Dashboard().apply { servicePhase("idle", 1) }
        val warning = FailureReport(1, R.string.core_selection_save)
        state.reportFailure(warning)
        for (success in listOf(true, false)) {
            val request = IncomingImport()
            assertTrue(request.open(link))
            assertTrue(request.open(null))
            assertEquals(link.origin, request.origin)
            state.error = R.string.no_service
            val unrelated = checkNotNull(state.notice)
            assertSame(link, request.submit(state))
            val release = CountDownLatch(1) // The read must still be in flight at rotation.
            state.loadProfile(this, request::complete) {
                assertTrue(release.await(10, TimeUnit.SECONDS))
                if (!success) throw java.io.IOException()
                "new"
            }
            try {
                assertTrue(state.importing)
                assertSame(unrelated, state.notice)
                assertTrue(request.open(null))
                assertEquals("", request.origin)
                assertEquals(R.string.importing, request.message)
                assertNull(request.takeFeedback())
            } finally {
                release.countDown()
            }
            coroutineContext.job.children.toList().joinAll()
            assertFalse(state.importing)
            assertSame(unrelated, state.notice)
            state.dismiss(unrelated)
            assertEquals(warning, state.notice?.report)
            val expected = if (success) R.string.automation_imported else R.string.import_failed
            assertEquals(expected, request.message)
            assertEquals(success, request.takeFeedback())
            assertTrue(request.open(link))
            assertNull(request.submit(state))
            request.complete(!success)
            assertNull(request.takeFeedback())
            state.loadProfile(this, null) { throw java.io.IOException() }
            assertEquals(expected, request.message)
            coroutineContext.job.children.toList().joinAll()
            assertEquals(R.string.import_failed, state.error)
            assertEquals(expected, request.message)
            state.dismiss(checkNotNull(state.notice))
            assertEquals(expected, request.message)
        }
        assertEquals("new", state.profile)
    }

    @Test fun cancelledAndBusyImportsCannotReserveTheClientOrSignalSuccess() = runBlocking {
        val state = Dashboard().apply { phase = "idle" }
        val calls = mutableListOf<Boolean>()
        val cancelled = CoroutineScope(Job().apply { cancel() })
        state.loadProfile(cancelled, { calls += it }) { error("cancelled") }
        assertFalse(state.importing)
        assertEquals(listOf(false), calls)
        state.importing = true
        state.loadProfile(this, { calls += it }) { error("busy") }
        assertTrue(state.importing)
        assertEquals(listOf(false, false), calls)
        assertNull(state.error)
    }

    @Test fun incomingImportOnlyConsumesOneConfirmationWhenWritable() {
        val request = IncomingImport()
        val state = Dashboard()
        assertFalse(request.open(null))
        val link = AutomationLink("https://example.org/a", "example.org", "example.org")
        assertTrue(request.open(link))
        assertTrue(request.open(AutomationLink("https://example.org/b", "example.org", "example.org")))
        for (phase in listOf("checking", "starting", "stopping")) {
            state.phase = phase
            assertNull(request.submit(state))
        }
        state.phase = "idle"
        state.preparing = true
        assertNull(request.submit(state))
        state.preparing = false
        state.importing = true
        assertNull(request.submit(state))
        state.importing = false
        assertNull(request.message)
        assertSame(link, request.submit(state))
        assertNull(request.submit(state))
        assertFalse(IncomingImport().open(null)) // process recreation cannot invent success
    }

    @Test fun backBeforeConfirmationOrDuringDownloadCannotReopenOrFinishTheImport() {
        val state = Dashboard().apply { phase = "idle" }
        val link = AutomationLink("https://example.org/a", "example.org", "example.org")
        for (confirmed in listOf(false, true)) {
            val request = IncomingImport()
            assertTrue(request.open(link))
            if (confirmed) assertSame(link, request.submit(state))
            assertTrue(request.dismiss())
            assertThrows(CancellationException::class.java) { request.cancellation.checkActive() }
            assertThrows(CancellationException::class.java) { request.checkActive() }
            assertThrows(CancellationException::class.java) { request.beforePublish() }
            request.complete(true)
            assertNull(request.takeFeedback())
            assertFalse(request.open(link))
            assertEquals("", request.origin)
            assertNull(request.submit(state))
        }
    }

    @Test fun dismissCannotCancelAfterPublicationWasClaimed() = runBlocking {
        val request = IncomingImport()
        assertTrue(request.open(AutomationLink("https://example.org/a", "example.org", "example.org")))
        assertNotNull(request.submit(Dashboard().apply { phase = "idle" }))
        withContext(Dispatchers.IO) { request.beforePublish() }
        assertFalse(request.dismiss())
        request.cancellation.checkActive()
        request.complete(true)
        assertEquals(true, request.takeFeedback())
        assertTrue(request.dismiss())
    }

    @Test fun shortcutAndExternalActionsAreDisjoint() {
        for (command in AutomationCommand.entries) {
            val action = "app.yoshisumi.kakushi.shortcut.${command.name.uppercase()}"
            assertEquals(command, shortcutCommand(action, false))
            assertNull(shortcutCommand(action, true))
            assertNull(shortcutCommand(command.action, false))
            assertNull(externalCommand(true, action, false))
        }
        assertNull(shortcutCommand(null, false))
        assertNull(shortcutCommand("android.intent.action.MAIN", false))
    }

    @Test fun disabledOrUnexpectedIntentsDoNothing() {
        for (command in AutomationCommand.entries) {
            assertNull(externalCommand(false, command.action, false))
            assertNull(externalCommand(true, command.action, true))
            assertEquals(command, externalCommand(true, command.action, false))
        }
        assertNull(externalCommand(true, null, false))
        assertNull(externalCommand(true, "app.yoshisumi.kakushi.STOP", false))
        assertNull(externalCommand(true, "android.intent.action.VIEW", false))
    }

    @Test fun repeatedAndTransitionalCommands() {
        val start = AutomationCommand.Start
        val stop = AutomationCommand.Stop
        val toggle = AutomationCommand.Toggle
        assertEquals(start, toggle.resolve("idle"))
        assertNull(stop.resolve("idle"))
        for (phase in listOf("starting", "running")) {
            assertEquals(stop, toggle.resolve(phase))
            assertNull(start.resolve(phase))
        }
        AutomationCommand.entries.forEach {
            assertNull(it.resolve("stopping"))
            assertNull(it.resolve("checking"))
        }
    }

    @Test fun realServiceStartsInvalidateIdleViewsAcrossUnobservedStartAndStop() {
        val idle = HomeControl(11L, "idle", 0, false)
        val first = checkNotNull(automationPhase("42:91:idle"))
        val next = checkNotNull(automationPhase("42:92:idle"))
        assertEquals(0L, automationPhase("42:running")?.session)
        assertEquals("running", tilePhase("42:92:running", 42))
        assertEquals("idle", tilePhase("42:92:running", 43))
        assertEquals("checking", tilePhase("42:0:running", 42))
        assertEquals("checking", tilePhase("42:92:running:idle", 42))
        assertNotEquals(idle.controlView(null, 0, first.session), idle.controlView(null, 0, next.session))
    }

    @Test fun missingOrStalePhaseRecordsDoNotDecideTheToggle() {
        for (record in listOf("", "garbled", "42:old", "-1:running", "42:starting:running")) {
            assertEquals("checking", tilePhase(record, 42))
        }
        assertEquals("checking", tilePhase("42:running", null))
        assertEquals("idle", tilePhase("42:running", 0))
        assertEquals("idle", tilePhase("42:running", 43))
        assertEquals("running", tilePhase("42:running", 42))
        assertEquals("idle", tilePhase("", 0))
        // The private service decides using its current phase, independently
        // of the tile's possibly missing record or process list.
        assertEquals(AutomationCommand.Stop, serviceCommand(TOGGLE, "running"))
        assertEquals(AutomationCommand.Stop, serviceCommand(TOGGLE, "starting"))
        assertEquals(AutomationCommand.Start, serviceCommand(TOGGLE, "idle"))
        assertNull(serviceCommand(TOGGLE, "stopping"))
        assertNull(serviceCommand(STOP, "idle"))
        assertNull(serviceCommand(null, "running"))
        assertEquals(AutomationCommand.Start, serviceCommand(null, "idle"))
        assertNull(serviceCommand(AutomationCommand.Toggle.action, "idle"))
        assertNull(serviceCommand("app.yoshisumi.kakushi.shortcut.START", "idle"))
    }

    @Test fun knownActiveToggleCanOnlyStopEvenIfTheSessionEndsDuringDispatch() {
        val toggle = AutomationCommand.Toggle
        for (phase in listOf("running", "starting")) {
            val live = tilePhase("37:$phase", 37)
            assertTrue(toggle.stopOnly(live))
            assertFalse(AutomationCommand.Start.stopOnly(live))
            assertEquals(AutomationCommand.Stop, serviceCommand(STOP, phase))
            // If the service raced to idle the shortcut must not perform an unchecked start.
            assertNull(serviceCommand(STOP, "idle"))
        }
        for (phase in listOf(tilePhase("37:running", 12), tilePhase("", null), "stopping", "idle")) {
            assertFalse(toggle.stopOnly(phase))
            assertTrue(AutomationCommand.Stop.stopOnly(phase))
        }
    }

    @Test fun nestedQueryIsDecodedExactlyOnceAndOnlyHostIsDisplayed() {
        for (scheme in listOf("clash", "clashmeta")) {
            val link = requireNotNull(parseAutomationLink(
                "$scheme://install-config/?name=misleading.example&url=https%3A%2F%2Fexample.org%3A8443" +
                    "%2Fsub%3Fa%3Dx+y%26b%3D%2526&update-interval=1"))
            assertEquals("https://example.org:8443/sub?a=x+y&b=%26", link.url)
            assertEquals("example.org", link.host)
            assertEquals("example.org:8443", link.origin)
            assertFalse(link.toString().contains("sub?"))
        }
    }

    @Test fun rejectSpoofedRoutesAmbiguousParametersAndNonHttps() {
        val prefix = "clash://install-config?url="
        val good = "https://example.org/"
        listOf("file:///tmp/sample", "content://example.org/file", "http://example.org/",
            "https://good.example@other.example/", "https://good.example%5C@other.example",
            "https://example.org:65536/", "$good%0A", "$good%ZZ", "$good#fragment",
            "$good&url=$good", "$good&%75rl=$good", "$good%23fragment", "x".repeat(16384)
        ).forEach { assertNull(parseAutomationLink(prefix + it)) }
        listOf("https://install-config", "clash://install-config.evil", "clash://install-config/path",
            "clash://user@install-config", "clash://install-config:443", "clashmeta:install-config"
        ).forEach { assertNull(parseAutomationLink("$it?url=$good")) }
        assertNull(parseAutomationLink(null))
    }
}
