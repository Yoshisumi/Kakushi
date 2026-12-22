package app.yoshisumi.kakushi

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractionTest {
    @Test fun confirmedStopCanRebindOnceBeforeOrAfterTheLastIdleReply() {
        for (finalIdle in listOf(false, true)) {
            val state = Dashboard()
            state.servicePhase("running", 9)
            state.servicePhase("stopping", 9)
            if (finalIdle) state.servicePhase("idle", 9)
            assertFalse(state.canPress(state.homeControl))
            assertTrue(state.takeStopRebind())
            state.phase = "checking"
            assertFalse(state.canPress(state.homeControl))
            assertFalse(state.takeStopRebind())
            state.servicePhase("idle", 10)
            assertTrue(state.canPress(state.homeControl))
            assertFalse(state.takeStopRebind())
        }
    }

    @Test fun stopRequestCoversBinderDeathBeforeTheFirstStoppingReply() {
        val state = Dashboard()
        for (phase in listOf("running", "starting")) for (target in listOf(9L, null)) {
            state.servicePhase(phase, 9)
            state.stopSent(target)
            state.stopSent(target)
            state.phase = "checking"
            assertTrue(state.takeStopRebind())
            assertFalse(state.takeStopRebind())
        }
    }

    @Test fun staleStopsAndUnexpectedDisconnectsDoNotTriggerFastRebind() {
        val state = Dashboard()
        for (phase in listOf("idle", "checking", "running", "starting")) {
            state.servicePhase(phase, 11)
            state.stopSent(10)
            assertFalse(state.takeStopRebind())
        }
        state.servicePhase("idle", 11)
        state.stopSent(null)
        assertFalse(state.takeStopRebind())
        state.servicePhase("stopping", 11)
        state.servicePhase("running", 12)
        assertFalse(state.takeStopRebind())
    }

    @Test fun onlyTheCurrentPausedHomeControlResumesAndTheNextActionStops() {
        val state = Dashboard()
        state.servicePhase("running", 9, pause = 1)
        val paused = state.homeControl
        assertTrue(paused.resume)
        assertEquals(R.string.wifi_resume, paused.description)
        assertFalse(paused.stop)
        assertEquals(AutomationCommand.Stop, serviceCommand(STOP, state.phase))
        assertEquals(AutomationCommand.Stop, serviceCommand(TOGGLE, state.phase))
        assertTrue(AutomationCommand.Toggle.stopOnly(state.phase))
        assertEquals(null, serviceCommand(null, state.phase))

        assertTrue(state.reserveResume(paused))
        assertFalse(state.reserveResume(paused))
        assertFalse(state.canPress(paused))
        state.servicePhase("running", 9, pause = 1)
        assertEquals(paused, state.homeControl)
        assertFalse(state.canPress(paused))
        state.servicePhase("running", 9)
        val live = state.homeControl
        assertTrue(live.stop)
        assertFalse(live.resume)
        assertEquals(R.string.stop, live.description)
        assertFalse(state.canPress(live))
        state.preparing = false
        assertFalse(state.canPress(paused))
        assertFalse(state.reserveResume(paused))
        assertFalse(state.reserveResume(live))
        assertTrue(state.canPress(live))

        state.servicePhase("running", 9, pause = 2)
        assertFalse(state.canPress(live))
        assertFalse(state.canPress(paused))
        state.servicePhase("running", 10, pause = 1)
        assertFalse(state.canPress(paused))
        assertTrue(state.reserveResume(state.homeControl))
    }

    @Test fun latePausedControlCannotStartOrStopAfterTeardown() {
        val state = Dashboard()
        state.servicePhase("running", 1, pause = 1)
        val paused = state.homeControl
        for (phase in listOf("stopping", "checking")) {
            state.servicePhase(phase, 1, pause = 1)
            assertFalse(state.canPress(paused))
            assertFalse(state.homeControl.resume)
            assertFalse(state.canPress(state.homeControl))
        }
        state.servicePhase("idle", 2)
        assertFalse(state.canPress(paused))
        assertEquals(R.string.import_profile, state.homeControl.description)
        state.profile = "profile"
        assertEquals(R.string.start, state.homeControl.description)
        state.readingProfile = true
        assertFalse(state.canPress(state.homeControl))
        state.servicePhase("starting", 2)
        assertTrue(state.canPress(state.homeControl))
        assertTrue(state.homeControl.stop)
        assertFalse(state.canPress(paused))
    }

    @Test fun rotationAfterCommitDoesNotReplayTheExitingReport() {
        val consumed = mutableListOf<FailureReport>()
        val state = Dashboard(consumed::add)
        state.servicePhase("idle", 1)
        val report = FailureReport(1, R.string.core_lost)
        state.reportFailure(report)
        val first = checkNotNull(state.notice)
        val exit = ServiceErrorExit()
        // A cancelled preview never invokes the commit callback.
        assertSame(first, exit.displayed(state))
        assertSame(first, ServiceErrorExit().displayed(state))
        assertTrue(exit.commit(state, first))
        assertFalse(exit.commit(state, first))
        state.reportFailure(report)
        assertEquals(null, ServiceErrorExit().displayed(state))
        assertSame(first, exit.displayed(state))
        val next = report.copy(at = 2)
        state.reportFailure(next)
        assertSame(first, exit.displayed(state))
        exit.finished(first)
        assertFalse(exit.commit(state, first))
        assertEquals(next, exit.displayed(state)?.report)
        assertEquals(listOf(report), consumed)
    }

    @Test fun acknowledgedStatusAndDiskFailuresDoNotReopenOnEveryPoll() {
        val state = Dashboard()
        state.servicePhase("running", 1)
        state.statusError(3)
        state.dismiss(checkNotNull(state.notice))
        state.phase = "checking"
        state.servicePhase("running", 1)
        state.statusError(3)
        assertEquals(null, state.notice)
        state.statusError(null)
        state.statusError(3)
        state.dismiss(checkNotNull(state.notice))
        state.servicePhase("running", 2)
        state.statusError(3)
        state.dismiss(checkNotNull(state.notice))
        state.servicePhase("idle", 2)
        state.reportFailure(FailureReport(1234L, 4))
        state.dismiss(checkNotNull(state.notice))
        state.reportFailure(FailureReport(1234L, 4))
        assertEquals(null, state.notice)
        state.reportFailure(FailureReport(1235L, 4))
        assertEquals(4, state.error)
    }

    @Test fun oneErrorFeedbackAcrossRecreationAndLateDismissals() {
        val state = Dashboard()
        state.error = 1
        val first = checkNotNull(state.notice)
        assertTrue(first.claimFeedback())
        state.error = 1 // the on-disk copy of the same service failure
        assertSame(first, state.notice)
        assertFalse(checkNotNull(state.notice).claimFeedback())
        state.error = 2
        val second = checkNotNull(state.notice)
        state.dismiss(first) // late completion of the first exit animation
        assertSame(second, state.notice)
        assertTrue(second.claimFeedback())
        state.dismiss(second)
        assertEquals(null, state.error)
        state.error = 2
        state.dismiss(second)
        assertTrue(checkNotNull(state.notice).claimFeedback())
    }

    @Test fun themeTransitionsKeepLabelsReadableAtEveryFrame() {
        for ((start, end) in listOf(
            Color(0xFFFBFBFB) to Color(0xFF171717),
            Color(0xFF202020) to Color.White,
            Color.White to Color(0xFF086B59),
            Color.White to Color(0xFFBB201F),
        )) {
            for (frame in 0..100) {
                val progress = frame / 100f
                val surface = lerp(start, end, progress)
                val ink = readableForeground(surface, lerp(end, start, progress))
                val a = surface.luminance() + .05f
                val b = ink.luminance() + .05f
                assertTrue(maxOf(a, b) / minOf(a, b) >= 4.5f)
            }
        }
    }

    @Test fun backPreviewIsBoundedAndReversible() {
        val frames = (0..100).map { dialogPreview(it / 100f) }
        assertEquals(1f, frames.first(), .001f)
        assertTrue(frames.last() in 0.5f..0.9f)
        assertTrue(frames.zipWithNext().all { (a, b) -> a >= b })
        assertEquals(frames.first(), dialogPreview(-.01f))
        assertEquals(frames.last(), dialogPreview(1.01f))
        assertEquals(frames.reversed(), (100 downTo 0).map { dialogPreview(it / 100f) })
    }

    @Test fun interruptingAReboundStartsAtItsCurrentOpacity() {
        val partial = dialogPreview(.6f)
        assertEquals(partial, dialogPreview(0f, partial))
        assertTrue(dialogPreview(.3f, partial) < partial)
    }

    @Test fun oneSemanticEffectPerControlChange() {
        val effects = mutableListOf<HapticFeedbackType>()
        val feedback = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                effects.add(hapticFeedbackType)
            }
        }
        feedback.toggle(true)
        feedback.step()
        feedback.toggle(false)
        assertEquals(listOf(HapticFeedbackType.ToggleOn, HapticFeedbackType.SegmentTick,
            HapticFeedbackType.ToggleOff), effects)
    }
}
