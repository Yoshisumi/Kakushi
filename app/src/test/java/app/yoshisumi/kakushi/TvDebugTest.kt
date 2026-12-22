package app.yoshisumi.kakushi

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDebugTest {
    @Test fun logoOwnsTheEntireTouchOnBothSidesOfTheToggle() {
        for (tool in listOf(MotionEvent.TOOL_TYPE_FINGER, MotionEvent.TOOL_TYPE_UNKNOWN)) {
            val screen = InputDevice.SOURCE_TOUCHSCREEN
            assertEquals(TvDebugTarget.Logo, tvDebugTarget(screen, tool, false, true))
            assertEquals(TvDebugTarget.Logo, tvDebugTarget(screen, tool, true, true))
            assertEquals(TvDebugTarget.Pass, tvDebugTarget(screen, tool, false, false))
            assertEquals(TvDebugTarget.Remote, tvDebugTarget(screen, tool, true, false))
        }
    }

    @Test fun mouseStylusTouchpadAndRemoteCannotCountAsLogoTaps() {
        for ((source, tool) in listOf(
            InputDevice.SOURCE_TOUCHSCREEN to MotionEvent.TOOL_TYPE_STYLUS,
            InputDevice.SOURCE_MOUSE to MotionEvent.TOOL_TYPE_MOUSE,
            InputDevice.SOURCE_TOUCHPAD to MotionEvent.TOOL_TYPE_FINGER,
            InputDevice.SOURCE_DPAD to MotionEvent.TOOL_TYPE_UNKNOWN,
        )) {
            assertEquals(TvDebugTarget.Pass, tvDebugTarget(source, tool, false, true))
            assertEquals(TvDebugTarget.Pass, tvDebugTarget(source, tool, true, true))
        }
    }

    @Test fun everySevenLogoTapsToggleExactlyOnce() {
        val debug = TvDebug()
        assertFalse(debug.enabled)
        repeat(14) { i ->
            assertEquals(i == 6 || i == 13, debug.tapLogo(i * 150L))
            assertEquals(i in 6..12, debug.enabled)
        }
    }

    @Test fun timeoutOtherInputAndLeavingTvAllBreakTheSequence() {
        val debug = TvDebug()
        repeat(6) { assertFalse(debug.tapLogo(it * 100L)) }
        repeat(6) { assertFalse(debug.tapLogo(1001L + it * 100L)) }
        debug.interrupt()
        repeat(6) { assertFalse(debug.tapLogo(1601L + it * 100L)) }
        assertTrue(debug.tapLogo(2201L))
        assertTrue(debug.enabled)
        repeat(6) { assertFalse(debug.tapLogo(2301L + it * 100L)) }
        debug.reset()
        assertFalse(debug.enabled)
        assertFalse(debug.tapLogo(2901L))
    }

    @Test fun volumeButtonsMapOnlyTheirInitialDown() {
        for ((volume, remote) in listOf(
            KeyEvent.KEYCODE_VOLUME_UP to KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_VOLUME_DOWN to KeyEvent.KEYCODE_BACK,
        )) {
            assertEquals(remote, tvDebugVolume(volume, KeyEvent.ACTION_DOWN, 0, false))
            assertNull(tvDebugVolume(volume, KeyEvent.ACTION_DOWN, 0, true))
            for (count in 1..30) assertNull(tvDebugVolume(volume, KeyEvent.ACTION_DOWN, count, false))
            assertNull(tvDebugVolume(volume, KeyEvent.ACTION_UP, 0, false))
        }
        assertNull(tvDebugVolume(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_DOWN, 0, false))
    }

    private val events = mutableListOf<Pair<Int, TvDebugPhase>>()
    private fun gesture() = TvDebugGesture(8f) { key, phase -> events += key to phase }
    private val center = KeyEvent.KEYCODE_DPAD_CENTER

    @Test fun simulatedLeftSwipesStayOutsideSettingsAndBackOutOfDetailsOneAtATime() {
        val nav = TvNavigation()
        fun swipe() = TvDebugGesture(8f) { key, phase ->
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && phase == TvDebugPhase.Down) nav.leftEdge(0)
        }.finish(-80f, 2f)
        nav.open(TvSection.Pair)
        swipe()
        assertEquals(TvSection.Pair, nav.section)
        assertFalse(nav.inRail)
        nav.choose(TvCategory.Core)
        nav.settingsOpen("core/group/dns")
        nav.settingsOpen("core/value/dns.enable")
        swipe()
        assertEquals("core/group/dns", nav.settingsPage)
        assertFalse(nav.inRail)
        swipe()
        assertEquals("core", nav.settingsPage)
        assertFalse(nav.inRail)
    }

    @Test fun tapWithJitterDeliversOneCompleteOkPair() {
        val touch = gesture()
        touch.move(3f, -5f)
        assertTrue(events.isEmpty())
        touch.finish(0f, 1f)
        touch.hold()
        touch.cancel()
        assertEquals(listOf(center to TvDebugPhase.Down, center to TvDebugPhase.Up), events)
    }

    @Test fun holdKeepsOkPressedUntilReleaseWithoutASecondClick() {
        val touch = gesture()
        touch.hold()
        touch.hold()
        assertEquals(listOf(center to TvDebugPhase.Down, center to TvDebugPhase.LongPress), events)
        touch.finish(2f, 1f)
        touch.finish(0f, 0f)
        assertEquals(3, events.size)
        assertEquals(center to TvDebugPhase.Up, events.last())
    }

    @Test fun swipesChooseTheDominantAxisAndNeverPressOk() {
        for ((dx, dy, key) in listOf(
            Triple(-30f, 4f, KeyEvent.KEYCODE_DPAD_LEFT),
            Triple(40f, -9f, KeyEvent.KEYCODE_DPAD_RIGHT),
            Triple(-7f, -60f, KeyEvent.KEYCODE_DPAD_UP),
            Triple(5f, 20f, KeyEvent.KEYCODE_DPAD_DOWN),
        )) {
            events.clear()
            val touch = gesture()
            touch.move(dx, dy)
            touch.hold()
            touch.finish(dx, dy)
            assertEquals(listOf(key to TvDebugPhase.Down, key to TvDebugPhase.Up), events)
        }
    }

    @Test fun tinyDragsReversalsAndInterruptedStreamsCannotBecomeTaps() {
        gesture().finish(10f, 1f)
        gesture().apply {
            move(-45f, 0f)
            finish(1f, 0f)
        }
        gesture().apply {
            cancel()
            hold()
            finish(0f, 0f)
        }
        assertTrue(events.isEmpty())
    }

    @Test fun losingFocusOrMovingAfterAHoldCancelsExactlyOnce() {
        for (drag in listOf(false, true)) {
            events.clear()
            val touch = gesture()
            touch.hold()
            if (drag) touch.move(50f, 0f) else touch.cancel()
            touch.finish(50f, 0f)
            touch.cancel()
            assertEquals(listOf(center to TvDebugPhase.Down, center to TvDebugPhase.LongPress,
                center to TvDebugPhase.Cancel), events)
        }
    }
}
