package app.yoshisumi.kakushi

import androidx.compose.ui.input.key.Key
import org.junit.Assert.*
import org.junit.Test

class TvOverviewTest {
    @Test fun movingDuringTheStopCheckKeepsTheNewHomeTarget() {
        for (width in listOf(300f, 864f)) {
            val nav = TvNavigation()
            val live = TvOverviewLayout(width, 1f, true)
            val checking = TvOverviewLayout(width, 1f, false)
            live.focused(nav, TvSlot.Control, checking = false)
            for (slot in listOf(TvSlot.Pair, TvSlot.Profile, TvSlot.Groups, TvSlot.Settings, TvSlot.Control)) {
                checking.focused(nav, slot, checking = true)
                for (page in listOf(checking, live))
                    assertEquals(slot, page.slots[nav.homeTarget(page.ids)])
            }
        }
    }

    @Test fun temporaryControlFallbackKeepsTheModeOnlyUntilTheUserMoves() {
        val live = TvOverviewLayout(864f, 1f, true)
        val checking = TvOverviewLayout(864f, 1f, false)
        for (slot in listOf(TvSlot.Rule, TvSlot.Global, TvSlot.Direct)) {
            val nav = TvNavigation()
            live.focused(nav, slot, checking = false)
            val fallback = checking.slots[nav.homeTarget(checking.ids)]
            assertEquals(TvSlot.Control, fallback)
            checking.focused(nav, fallback, checking = true)
            assertEquals(slot, live.slots[nav.homeTarget(live.ids)])
            checking.focused(nav, TvSlot.Pair, checking = true)
            assertEquals(TvSlot.Pair, live.slots[nav.homeTarget(live.ids)])
            checking.focused(nav, TvSlot.Control, checking = true)
            assertEquals(TvSlot.Control, live.slots[nav.homeTarget(live.ids)])
        }
    }

    @Test fun homeStartsOnControlAndKeepsUpWithinEachColumn() {
        for (width in listOf(300f, 864f)) for (running in listOf(false, true)) {
            val page = TvOverviewLayout(width, 1f, running)
            val initial = page.slots[TvNavigation().homeTarget(page.ids)]
            assertEquals(TvSlot.Control, initial)
            assertNull(page.neighbor(initial, Key.DirectionUp))
            assertNull(page.neighbor(initial, Key.DirectionLeft))
            val aboveProfile = when {
                page.split -> null
                running -> TvSlot.Rule
                else -> TvSlot.Control
            }
            assertEquals(aboveProfile, page.neighbor(TvSlot.Profile, Key.DirectionUp))
        }
    }

    @Test fun backFromMenuOrSettingsRestoresHomeFocus() {
        val nav = TvNavigation()
        val page = TvOverviewLayout(864f, 1f, true)
        nav.rememberRow(TvSlot.Profile.name, page.slots.indexOf(TvSlot.Profile))
        for (enter in listOf(false, true)) {
            nav.rail()
            assertEquals(-1, nav.homeTarget(page.ids))
            nav.rememberMenu(TvCategory.General)
            if (enter) {
                nav.choose(nav.menu)
                assertEquals(TvSection.Settings, nav.section)
                assertTrue(nav.back())
                assertTrue(nav.inRail)
            }
            assertTrue(nav.back())
            assertFalse(nav.inRail)
            assertEquals(TvSection.Home, nav.section)
            assertEquals(TvSlot.Profile, page.slots[nav.homeTarget(page.ids)])
        }
    }

    @Test fun lostModeNeverBecomesAPairingOrProfileShortcut() {
        val nav = TvNavigation()
        val live = TvOverviewLayout(840f, 1f, true)
        val idle = TvOverviewLayout(840f, 1f, false)
        nav.rememberRow(TvSlot.Direct.name, 3)
        assertEquals(0, nav.homeTarget(idle.ids))
        assertEquals(3, nav.homeTarget(live.ids))
        nav.outsideHome = true
        assertEquals(-1, nav.homeTarget(live.ids))
        nav.enterContent()
        assertEquals(3, nav.homeTarget(live.ids))
    }

    @Test fun menuAndClosingAnimationRevokeThePreviousPressImmediately() {
        val nav = TvNavigation()
        val original = TvInputGate(nav, false)
        assertTrue(original.accepts(0f))
        nav.rail()
        assertFalse(original.accepts(0f))
        val drawer = TvInputGate(nav, true)
        assertTrue(drawer.accepts(1f))
        nav.mainMenu()
        assertFalse(drawer.accepts(1f))
        val page = TvInputGate(nav, false)
        assertFalse(page.accepts(.01f))
        assertTrue(page.accepts(0f))
        assertFalse(original.accepts(0f))
    }

    @Test fun largeScreensPutSettingsBelowPairedDevices() {
        for (width in listOf(720f, 864f, 1080f, 1440f)) {
            val page = TvOverviewLayout(width, 1f, true)
            assertTrue(page.split)
            assertEquals(TvSlot.Profile, page.neighbor(TvSlot.Control, Key.DirectionRight))
            assertEquals(TvSlot.Groups, page.neighbor(TvSlot.Profile, Key.DirectionDown))
            assertEquals(TvSlot.Pair, page.neighbor(TvSlot.Groups, Key.DirectionDown))
            assertEquals(TvSlot.Settings, page.neighbor(TvSlot.Pair, Key.DirectionDown))
            assertEquals(TvSlot.Pair, page.neighbor(TvSlot.Settings, Key.DirectionUp))
            assertEquals(TvSlot.Direct, page.neighbor(TvSlot.Pair, Key.DirectionLeft))
        }
        assertFalse(TvOverviewLayout(864f, 1.5f, true).split)
    }

    @Test fun everyHomeTargetCanBeReachedAndLeftByDpad() {
        val directions = listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)
        for (width in listOf(300f, 624f, 900f)) for (running in listOf(false, true)) {
            val page = TvOverviewLayout(width, 1f, running)
            assertEquals(if (running) 8 else 5, page.slots.size)
            for (origin in page.slots) {
                val reached = mutableSetOf(origin)
                repeat(page.slots.size) {
                    for (start in reached.toList()) for (key in directions)
                        page.neighbor(start, key)?.let { reached += it }
                }
                assertEquals(page.slots.toSet(), reached)
            }
        }
    }

    @Test fun openingAMenuDuringPauseKeepsTheBookmarkButNotThePressedAction() {
        val nav = TvNavigation()
        val page = TvOverviewLayout(864f, 1f, true)
        nav.rememberRow(TvSlot.Control.name, 0)
        val paused = HomeControl(42, "running", 7, false)
        val resumed = paused.copy(pause = 0)
        assertEquals(R.string.wifi_resume, paused.description)
        assertEquals(R.string.stop, resumed.description)
        assertNotEquals(paused, resumed)
        nav.settingsDirectory()
        assertEquals(-1, nav.target(page.ids, 0))
        nav.mainMenu()
        assertEquals(0, nav.target(page.ids, 1))
        assertEquals(R.string.start, HomeControl(42, "idle", 0, false).description)
    }
}
