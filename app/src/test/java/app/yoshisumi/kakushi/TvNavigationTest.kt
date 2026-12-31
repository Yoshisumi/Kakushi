package app.yoshisumi.kakushi

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvNavigationTest {
    @Test fun geoDialogIsScopedToOneSettingsVisit() {
        val nav = TvNavigation()
        nav.chooseGeoSource()
        assertNull(nav.geoChoice)
        nav.choose(TvCategory.Geo)
        nav.chooseGeoSource()
        val first = checkNotNull(nav.geoChoice)
        nav.chooseGeoSource()
        assertSame(first, nav.geoChoice)
        nav.mainMenu()
        assertNull(nav.geoChoice)
        nav.choose(TvCategory.Geo)
        nav.chooseGeoSource()
        val next = checkNotNull(nav.geoChoice)
        assertTrue(next !== first)
        nav.dismissGeoSource(first)
        assertSame(next, nav.geoChoice)
        nav.dismissGeoSource(next)
        assertNull(nav.geoChoice)
    }

    @Test fun freshSettingsVisitStartsAtGeneralAfterExitByBackOrMenu() {
        for (viaMenu in listOf(false, true)) for (category in TvCategory.entries) {
            val nav = TvNavigation()
            nav.settingsDirectory()
            nav.rememberMenu(category)
            val old = TvRailHandoff(nav)
            if (viaMenu) {
                nav.choose(category)
                nav.settingsOpen("${category.page}/detail")
                nav.mainMenu()
            } else assertTrue(nav.back())
            assertEquals(TvSection.Home, nav.section)
            nav.settingsDirectory()
            old.focused(category)
            old.enter(category)
            assertTrue(nav.inRail)
            assertEquals(TvCategory.General, TvRailHandoff(nav).target)
            assertEquals(TvCategory.General.page, nav.settingsPage)
            assertFalse(nav.settingsBack())
        }
    }

    @Test fun leftAtTheScreenEdgeNeverOpensSettingsFromOtherSections() {
        val nav = TvNavigation()
        for (section in TvSection.entries.filterNot { it == TvSection.Settings }) {
            nav.open(section)
            if (section == TvSection.Groups) nav.prepareGroup(7, Group("work", "node"))
            val request = nav.request
            val opening = nav.opening
            repeat(4) { nav.leftEdge(it) }
            assertEquals(request, nav.request)
            assertEquals(section, nav.section)
            assertFalse(nav.inRail)
            assertSame(opening, nav.opening)
        }
    }

    @Test fun leftAndBackPopTheSameSettingsStackIncludingSiblingNamedPages() {
        for (left in listOf(true, false)) {
            val nav = TvNavigation()
            nav.settingsDirectory()
            nav.choose(TvCategory.Network)
            val pages = listOf("network", "network/access", "network/sort", "network/detail")
            for ((index, page) in pages.withIndex()) {
                if (index != 0) nav.settingsOpen(page)
                nav.rememberRow("row:$page", 1)
            }
            for (page in pages.asReversed()) {
                assertEquals(page, nav.settingsPage)
                assertEquals(page != "network", nav.inSettingsDetail)
                assertFalse(nav.inRail)
                assertEquals(2, nav.target(listOf("first", "second", "row:$page"), 0))
                if (left) {
                    nav.leftEdge(0)
                    for (repeat in 1..6) nav.leftEdge(repeat)
                } else assertTrue(nav.back())
            }
            assertTrue(nav.inRail)
            assertEquals(TvCategory.Network, nav.menu)
            nav.leftEdge(0)
            assertTrue(nav.inRail)
            assertTrue(nav.back())
            assertEquals(TvSection.Home, nav.section)
        }
    }

    @Test fun nestedSettingsBlockBothOldAndCurrentCategoryShortcutsUntilBackAtRoot() {
        val nav = TvNavigation()
        nav.choose(TvCategory.Automation)
        val previous = TvRailHandoff(nav)
        nav.settingsOpen("automation/wifi")
        nav.settingsOpen("automation/ssids")
        for (expected in listOf("automation/ssids", "automation/wifi")) {
            val current = TvRailHandoff(nav)
            for (handoff in listOf(previous, current)) {
                handoff.focused(TvCategory.About)
                handoff.enter(TvCategory.About)
            }
            assertEquals(expected, nav.settingsPage)
            assertEquals(TvCategory.Automation, nav.menu)
            assertTrue(nav.inSettingsDetail)
            nav.leftEdge(0)
        }
        assertFalse(nav.inSettingsDetail)
        TvRailHandoff(nav).enter(TvCategory.About)
        assertEquals(TvCategory.About, nav.category)
    }

    @Test fun categoryEntranceRejectsEarlyConfirmationButAllowsBack() {
        val nav = TvNavigation()
        nav.settingsDirectory()
        val gate = TvInputGate(nav, true)
        assertFalse(gate.accepts(entrance = 0f))
        assertFalse(gate.accepts(entrance = .99f))
        assertTrue(gate.accepts(entrance = 1f))
        assertTrue(nav.back())
        assertFalse(gate.accepts(entrance = 1f))
    }

    @Test fun backToGeoIgnoresAutomaticGeneralFocusAndLateCallbacks() {
        val nav = TvNavigation()
        nav.choose(TvCategory.Geo)
        val stale = TvRailHandoff(nav)
        nav.back()
        stale.focused(TvCategory.General)
        val restoring = TvRailHandoff(nav)
        restoring.focused(TvCategory.General)
        restoring.enter(TvCategory.General)
        assertTrue(nav.inRail)
        assertEquals(TvCategory.Geo, restoring.target)
        assertEquals(TvCategory.Geo, nav.category)
        restoring.focused(TvCategory.Geo)
        restoring.focused(TvCategory.Network)
        assertEquals(TvCategory.Network, nav.category)
        restoring.enter(TvCategory.Network)
        assertFalse(nav.inRail)
        nav.back()
        restoring.focused(TvCategory.General)
        restoring.enter(TvCategory.General)
        assertTrue(nav.inRail)
        assertEquals(TvCategory.Network, nav.menu)
    }

    @Test fun pairingNotificationFromDirectoryRestoresTheDirectoryNotItsPreview() {
        val nav = TvNavigation()
        nav.settingsDirectory()
        nav.rememberMenu(TvCategory.Geo)
        nav.pairingRequest()
        nav.pairingRequest()
        assertTrue(nav.back())
        assertTrue(nav.inRail)
        assertEquals(TvSection.Settings, nav.section)
        assertEquals(TvCategory.Geo, nav.menu)
    }

    @Test fun enteringNetworkAlwaysStartsAtVpnEvenWhenEbpfIsSelected() {
        val nav = TvNavigation()
        val rows = listOf("vpn", "tproxy", "ebpf", "access")
        nav.settingsDirectory()
        repeat(3) {
            nav.choose(TvCategory.Network)
            assertEquals(-1, nav.target(emptyList(), 2))
            assertEquals(0, nav.target(rows, 2))
            nav.rememberRow("access", 3)
            nav.settingsOpen("network/access")
            assertEquals(2, nav.target(rows, 2))
            nav.back()
            assertEquals(3, nav.target(rows, 2))
            nav.back()
            assertTrue(nav.inRail)
            assertEquals(TvCategory.Network, nav.menu)
        }
    }

    @Test fun pairingReturnsToTheSettingsShortcutButHomeAndMenuHaveNoStaleParent() {
        val nav = TvNavigation()
        nav.choose(TvCategory.Automation)
        nav.rememberRow("pair", 0)
        nav.open(TvSection.Pair)
        nav.rail()
        nav.rememberMenu(TvCategory.About)
        nav.back()
        assertEquals(TvSection.Pair, nav.section)
        nav.back()
        assertEquals(TvSection.Settings, nav.section)
        assertFalse(nav.inRail)
        assertEquals(TvCategory.Automation, nav.menu)
        assertEquals(1, nav.target(listOf("boot", "pair"), 0))
        nav.back()
        assertTrue(nav.inRail)
        assertEquals(TvCategory.Automation, nav.menu)
        nav.choose(TvCategory.Automation)
        nav.open(TvSection.Pair)
        nav.mainMenu()
        nav.open(TvSection.Pair)
        nav.back()
        assertEquals(TvSection.Home, nav.section)
    }

    @Test fun okCannotLeakThroughAPendingOrEnteringGroup() {
        val nav = TvNavigation()
        nav.open(TvSection.Groups)
        val grid = TvInputGate(nav, false)
        val group = Group("A", "one")
        nav.prepareGroup(7, group)
        val press = TvPress()
        press.begin(1, grid.accepts())
        assertTrue(nav.back())
        assertFalse(press.release(1, grid.accepts()))
        nav.open(TvSection.Groups, group)
        val nodes = TvInputGate(nav, false)
        press.begin(2, nodes.accepts(entrance = .8f))
        assertFalse(press.release(2, nodes.accepts()))
        press.begin(3, nodes.accepts(entrance = 1f))
        assertTrue(press.release(3, nodes.accepts()))
    }

    @Test fun onlyCommittedGroupsHaveATitleAndEnterOnceAfterTheRead() {
        val nav = TvNavigation()
        for (section in TvSection.entries) {
            nav.open(section)
            assertNull(nav.heading)
        }
        val group = Group("A", "one")
        val snapshot = TvNodeSnapshot(listOf("one"), 1, null)
        for (result in listOf(TvNodePage(snapshot), TvNodePage(failed = true),
            TvNodePage(TvNodeSnapshot(emptyList(), 0, null)))) {
            nav.open(TvSection.Groups)
            nav.prepareGroup(7, group)
            val pending = checkNotNull(nav.opening)
            val start = nav.request
            for (page in listOf(null, TvNodePage(), result.copy(validating = true))) {
                nav.finishGroup(pending, 7, group, page)
                assertNull(nav.heading)
                assertEquals(start, nav.request)
                assertSame(pending, nav.opening)
            }
            repeat(2) { nav.finishGroup(pending, 7, group, result) }
            assertEquals(start + 1, nav.request)
            assertEquals(group.title, nav.heading)
            assertNull(nav.opening)
            assertTrue(nav.back())
            assertNull(nav.heading)
        }
    }

    @Test fun lateReadsCannotTakeOverAfterBackMenuFocusChangeOrReconnect() {
        val group = Group("A", "one")
        val page = TvNodePage(TvNodeSnapshot(listOf("one"), 1, null))
        for (cancel in listOf<TvNavigation.() -> Unit>(
            { assertTrue(back()) }, { rail() }, { open(TvSection.Profiles) },
            { rememberRow("group:B", 1) }, { retainGroups(8, null) },
            { retainGroups(7, emptyList()) }, { retainGroups(7, listOf(group.copy(type = "URLTest"))) },
        )) {
            val nav = TvNavigation()
            nav.open(TvSection.Groups)
            nav.prepareGroup(7, group)
            val pending = checkNotNull(nav.opening)
            nav.cancel()
            val request = nav.request
            nav.finishGroup(pending, 7, group, page)
            assertEquals(request, nav.request)
            assertNull(nav.opening)
            assertNull(nav.group)
        }
    }

    @Test fun onlyLatestIntentWinsAndLongPressLocatesTheLiveSelection() {
        val nav = TvNavigation()
        val group = Group("A", "one")
        val page = TvNodePage(TvNodeSnapshot(listOf("one", "two"), 2, null))
        nav.open(TvSection.Groups)
        nav.prepareGroup(7, group)
        val first = checkNotNull(nav.opening)
        nav.prepareGroup(7, group, locate = true)
        val latest = checkNotNull(nav.opening)
        nav.finishGroup(first, 7, group, page)
        assertSame(latest, nav.opening)
        nav.finishGroup(latest, 7, group.copy(selected = "two"), page)
        assertEquals(1, nav.target(listOf("node:one", "node:two"), 0))
    }

    @Test fun revalidationKeepsTheListWithoutAllowingActionsOrPartialRefreshes() {
        val snapshot = TvNodeSnapshot(listOf("one"), 1, null)
        val pending = TvNodePage(snapshot).copy(validating = true)
        assertSame(snapshot, pending.display)
        assertFalse(pending.canSelect(snapshot))
        assertNull(pending.probe)
        val failed = pending.refresh(null)
        assertSame(snapshot, failed.display)
        assertFalse(failed.canSelect(snapshot))
        assertTrue(failed.refresh(snapshot).canSelect(snapshot))
    }

    @Test fun onlyAnAppendToTheSameLiveSessionAllowsStopDuringImport() {
        val state = Dashboard()
        for (pause in listOf(0L, 12L)) {
            state.servicePhase("running", 31, pause)
            val control = state.homeControl
            assertTrue(state.canStopTv(control))
            state.importing = true
            assertFalse(state.canStopTv(control))
            state.appendSession = 31
            assertTrue(state.canStopTv(control))
            assertFalse(state.canPress(control))
            assertFalse(state.readyForProfileWrite)
            state.preparing = true
            assertFalse(state.canStopTv(control))
            state.preparing = false
            state.servicePhase("running", 32, pause)
            assertFalse(state.canStopTv(control))
            assertFalse(state.canStopTv(state.homeControl))
            state.servicePhase("idle", 33)
            assertFalse(state.canStopTv(state.homeControl))
            state.importing = false
            state.appendSession = null
        }
    }

    @Test fun aLiveInvitationOnlyRestartsAtTheQrOnceAcrossSectionChanges() {
        val nav = TvNavigation()
        val address = PairAddress.local("192.168.1.2", PAIR_PORT)
        fun issue() = PairInvite(PairTarget.issue(address, "a".repeat(64)), 301_000L)
        val first = issue()
        val ids = listOf("qr", "cancel", "again", "manual")
        nav.open(TvSection.Pair)
        assertTrue(nav.newCode(first))
        nav.rememberRow("again", 2, first)
        nav.open(TvSection.Settings)
        nav.open(TvSection.Pair)
        assertEquals(2, nav.target(ids, -1, nav.newCode(first)))
        val next = issue()
        nav.rail()
        assertEquals(-1, nav.target(ids, -1, nav.newCode(next)))
        nav.open(TvSection.Pair)
        assertEquals(0, nav.target(ids, -1, nav.newCode(next)))
        nav.rememberRow("qr", 0, next)
        assertFalse(nav.newCode(next))
    }

    @Test fun groupBookmarksSurviveBackAndReorderingButNotRemovalOrReconnect() {
        val nav = TvNavigation()
        val a = Group("a", "1")
        val b = Group("b", "1")
        val ids = List(300) { "node:$it" }
        nav.retainGroups(7, listOf(a, b))
        nav.open(TvSection.Groups, a)
        nav.rememberRow(ids[200], 200)
        nav.open(TvSection.Groups)
        nav.open(TvSection.Groups, b)
        assertEquals(1, nav.target(ids, 1))
        nav.rememberRow(ids[15], 15)
        nav.open(TvSection.Profiles)
        nav.retainGroups(7, null)
        nav.open(TvSection.Groups, a.copy(selected = "4"))
        assertEquals(99, nav.target(ids.reversed(), 4))
        nav.retainGroups(7, listOf(a))
        nav.open(TvSection.Groups, b)
        assertEquals(1, nav.target(ids, 1))
        nav.retainGroups(8, listOf(a, b))
        nav.open(TvSection.Groups, a)
        assertEquals(1, nav.target(ids, 1))
    }

    @Test fun leavingTheTvSurfaceDropsTheWindowBookmarksAndPendingPermission() {
        val window = TvWindowState()
        val first = window.navigation
        first.open(TvSection.Pair)
        assertTrue(window.permission.begin(PairAction.Host(1234, null, true)))
        assertSame(first, window.navigation)
        window.leave()
        assertNull(window.permission.pending)
        assertEquals(TvSection.Home, window.navigation.section)
        assertFalse(window.navigation === first)
    }

    @Test fun aRebindKeepsGroupDetailButTheNextSessionOnlyRestoresTheGroupList() {
        val nav = TvNavigation()
        val group = Group("a", "1")
        nav.retainGroups(17, listOf(group))
        nav.open(TvSection.Groups, group)
        nav.retainGroups(17, null)
        nav.retainGroups(17, listOf(group.copy(selected = "2")))
        assertSame(group, nav.group)
        nav.retainGroups(19, listOf(group))
        assertNull(nav.group)
        assertEquals(TvSection.Groups, nav.section)
        assertFalse(nav.inRail)
    }

    @Test fun focusLeavingARestartActionReturnsToTheLastMenuItemNotTheOpenSection() {
        val nav = TvNavigation()
        nav.open(TvSection.Profiles)
        nav.rail()
        nav.rememberMenu(TvCategory.Network)
        nav.rail(nav.menu)
        assertEquals(TvCategory.Network, nav.menu)
        assertEquals(TvSection.Profiles, nav.section)
        nav.open(TvSection.Groups)
        nav.rememberMenu(TvCategory.About)
        nav.rail()
        assertEquals(TvCategory.Network, nav.menu)
    }

    @Test fun rightFromInlineRestartEntersTheOpenPaneWithoutSwitchingSections() {
        val nav = TvNavigation()
        val group = Group("a", "1")
        nav.open(TvSection.Groups, group)
        nav.rememberRow("node:b", 1)
        nav.rail()
        nav.rememberMenu(TvCategory.General)
        nav.enterContent()
        assertFalse(nav.inRail)
        assertSame(group, nav.group)
        assertEquals(1, nav.target(listOf("node:a", "node:b"), 0))
        nav.rail()
        nav.enterContent(TvSection.Pair)
        assertNull(nav.group)
        assertEquals(TvSection.Pair, nav.section)
    }

    @Test fun firstUnselectedPushReplacesThePairingShortcut() {
        val pushed = ProfileInfo("id", "test", "rev", false, null, 0, 0L, 0L, null, false)
        assertEquals(TvSection.Pair, tvSetupDestination(emptyList()))
        assertEquals(TvSection.Profiles, tvSetupDestination(listOf(pushed)))
        assertEquals(TvSection.Pair, tvSetupDestination(listOf(pushed.copy(encrypted = true))))
        assertEquals(TvSection.Profiles, tvSetupDestination(listOf(pushed.copy(encrypted = true), pushed)))
        assertEquals(TvSection.Profiles, tvSetupDestination(null))
    }

    @Test fun accessWarningOnlyForOtherControllersThatWillBecomeActive() {
        val request = DevicePeer("a".repeat(64), "request", null, fullAccess = true)
        val same = DevicePeer(request.pin, "old", null)
        val other = DevicePeer("b".repeat(64), "other", null)
        val outbound = DevicePeer(other.pin, "out", PairAddress.local("192.168.1.2", 9999))
        assertFalse(tvWarnExistingAccess(false, request, emptyList()))
        assertFalse(tvWarnExistingAccess(false, request, listOf(same, outbound)))
        assertTrue(tvWarnExistingAccess(false, request, listOf(same, other)))
        assertFalse(tvWarnExistingAccess(true, request, listOf(other)))
    }

    @Test fun restoredLanCallbackKeepsOnlyTheOriginalOperationAndConsumesOnce() {
        val draft = TvPermissionDraft()
        val invite = PairAction.Host(1234, null, true)
        assertTrue(draft.begin(invite))
        assertFalse(draft.begin(PairAction.Host(1234, null, false)))
        assertNull(draft.consume())
        draft.delivered(true)
        draft.delivered(false)
        val result = checkNotNull(draft.consume())
        assertSame(invite, result.first)
        assertTrue(result.second)
        assertNull(draft.consume())
    }

    @Test fun denialLeavingPairingAndProcessRecreationCannotReplayPermission() {
        val draft = TvPermissionDraft()
        val listen = PairAction.Host(1234, null, false)
        draft.begin(listen)
        draft.delivered(false)
        assertFalse(checkNotNull(draft.consume()).second)
        draft.begin(listen)
        draft.clearAction()
        draft.delivered(true)
        assertNull(draft.consume())
        val recreated = TvPermissionDraft()
        recreated.delivered(true)
        assertTrue(recreated.begin(listen))
        assertNull(recreated.consume())
    }

    @Test fun freshCodeStartsAtTheQrButMenuFocusWinsOverAsyncUpdates() {
        val nav = TvNavigation()
        val ids = listOf("qr", "cancel", "again", "manual")
        nav.open(TvSection.Pair)
        nav.rememberRow("again", 2)
        assertEquals(0, nav.target(ids, -1, newHeader = true))
        assertEquals(2, nav.target(ids, -1))
        nav.rail()
        assertEquals(-1, nav.target(ids, -1, newHeader = true))
        assertEquals(-1, nav.target(ids.reversed(), -1))
    }

    @Test fun removingAGroupWhileChoosingAnotherMenuEntryDoesNotRefocusTheRail() {
        val nav = TvNavigation()
        val group = Group("g", "a")
        nav.open(TvSection.Groups, group)
        nav.rail()
        val request = nav.request
        nav.groupRemoved(group)
        assertNull(nav.group)
        assertTrue(nav.inRail)
        assertEquals(request, nav.request)
        val other = Group("other", "b")
        nav.open(TvSection.Groups, other)
        nav.groupRemoved(group)
        assertSame(other, nav.group)
    }

    @Test fun heldEnterCannotActivateANewRowOrDialogOnRelease() {
        val press = TvPress()
        assertFalse(press.release(15))
        press.begin(20, false)
        assertFalse(press.release(20))
        press.begin(30, true)
        press.clear()
        assertFalse(press.release(30))
        press.begin(40, true)
        assertFalse(press.release(41))
        press.begin(50, true)
        assertTrue(press.release(50))
        assertFalse(press.release(50))
    }

    @Test fun olderKeyUpCannotCancelOrTriggerANewerPress() {
        val press = TvPress()
        press.begin(70, true, key = 66)
        press.begin(72, true, key = 23)
        assertFalse(press.release(70, key = 66))
        assertTrue(press.release(72, key = 23))
        press.begin(80, true, key = 23, device = 2)
        assertFalse(press.release(80, key = 66, device = 2))
        assertFalse(press.release(80, key = 23, device = 1))
        assertTrue(press.release(80, key = 23, device = 2))
    }

    @Test fun aCancelledOrScrolledAwayButtonAlwaysReleasesItsOwnPressedAppearance() = runBlocking {
        val source = MutableInteractionSource()
        val events = mutableListOf<PressInteraction>()
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            source.interactions.collect { if (it is PressInteraction) events += it }
        }
        val press = TvPress(source)
        press.begin(10, false) // reveal only, no press
        assertFalse(press.release(10))
        press.begin(20, true)
        assertFalse(press.release(20, allowed = false)) // offscreen or Android cancelled
        press.begin(30, true)
        press.clear() // focus moved or item disabled
        assertFalse(press.release(30))
        press.begin(40, true)
        press.begin(41, true) // a new down arrived before the previous up
        assertTrue(press.release(41))
        yield()
        listener.cancelAndJoin()
        assertEquals(8, events.size)
        for (i in listOf(0, 2, 4)) assertSame(events[i], (events[i + 1] as PressInteraction.Cancel).press)
        assertSame(events[6], (events[7] as PressInteraction.Release).press)
    }

    @Test fun initialFocusAndRowChangesAreDeterministic() {
        val ids = listOf("a", "b", "c")
        assertEquals(0, tvFocusIndex(ids, null, 0, -1))
        assertEquals(2, tvFocusIndex(ids, null, 0, 2))
        assertEquals(1, tvFocusIndex(ids, "b", 0, 2))
        assertEquals(1, tvFocusIndex(ids, "removed", 1, 0))
        assertEquals(2, tvFocusIndex(ids, "removed", 3, 0))
        assertEquals(-1, tvFocusIndex(emptyList(), "removed", 3, 0))
    }

    @Test fun groupListAndNodeDetailHaveIndependentInMemoryPositions() {
        val nav = TvNavigation()
        assertFalse(nav.inRail)
        val groups = List(350) { "group:$it" }
        val nodes = List(3000) { "node:$it" }
        nav.open(TvSection.Groups)
        nav.rememberRow(groups[250], 250)
        val group = Group("250", "1600")
        nav.open(TvSection.Groups, group)
        assertEquals(1600, nav.target(nodes, 1600))
        nav.rememberRow(nodes[2800], 2800)
        nav.rail()
        assertTrue(nav.inRail)
        nav.open(TvSection.Groups, group)
        assertEquals(2800, nav.target(nodes, 1600))
        nav.open(TvSection.Groups)
        assertEquals(250, nav.target(groups, -1))
        nav.open(TvSection.Pair)
        nav.rememberRow("invite", 0)
        nav.open(TvSection.Groups)
        assertEquals(99, nav.target(groups.reversed(), -1))
        nav.open(TvSection.Groups, Group("251", "7"))
        assertEquals(7, nav.target(nodes, 7))
    }

    @Test fun backClosesOverlayBeforeResolvingDetailHomeOrSystem() {
        assertEquals(TvBack.Groups, tvBack(TvSection.Groups, true, false))
        assertEquals(TvBack.CloseMenu, tvBack(TvSection.Groups, true, true))
        for (section in TvSection.entries) {
            assertEquals(TvBack.CloseMenu, tvBack(section, false, true))
            assertEquals(if (section == TvSection.Home) TvBack.Exit else TvBack.Home,
                tvBack(section, false, false))
        }
    }

    @Test fun menuAlwaysReturnsHomeEvenDuringSettingsOrGroupNavigation() {
        val nav = TvNavigation()
        val group = Group("g", "n")
        nav.open(TvSection.Groups, group)
        nav.rememberRow("node:2", 2)
        nav.rail()
        assertTrue(nav.inRail)
        nav.rememberMenu(TvCategory.Automation)
        assertEquals(-1, nav.target(listOf("a"), 0))
        nav.enterContent()
        assertSame(group, nav.group)
        assertFalse(nav.inRail)
        assertEquals(2, nav.target(listOf("a", "b", "node:2"), 0))
        nav.rail()
        assertTrue(nav.back())
        assertSame(group, nav.group)
        assertTrue(nav.back())
        assertNull(nav.group)
        nav.mainMenu()
        assertEquals(TvSection.Home, nav.section)
        nav.settingsDirectory()
        nav.choose(TvCategory.Automation)
        nav.settingsOpen("automation/wifi")
        assertEquals(TvSection.Settings, nav.section)
        assertNull(nav.group)
        nav.mainMenu()
        assertEquals(TvSection.Home, nav.section)
        assertFalse(nav.back())
        nav.mainMenu()
        assertFalse(nav.back())
        assertFalse(nav.inRail)
    }

    @Test fun settingsBackRestoresEachListAndThenTheHomeShortcut() {
        val nav = TvNavigation()
        nav.rememberRow(TvSlot.Settings.name, 4)
        nav.settingsDirectory()
        assertTrue(nav.inRail)
        nav.choose(TvCategory.Network)
        nav.rememberRow("apps", 2)
        nav.settingsOpen("network/apps")
        nav.rememberRow("allow", 1)
        nav.settingsOpen("network/allow")
        nav.rememberRow("package", 0)
        assertTrue(nav.back())
        assertEquals(2, nav.target(listOf("x", "y", "allow"), 0))
        assertTrue(nav.back())
        assertEquals(1, nav.target(listOf("x", "apps"), 0))
        assertTrue(nav.back())
        assertTrue(nav.inRail)
        assertEquals(TvCategory.Network, nav.menu)
        assertTrue(nav.back())
        assertEquals(TvSection.Home, nav.section)
        assertEquals(1, nav.homeTarget(listOf("control", "Settings")))
    }

    @Test fun holdFiresOnceAndNeverFallsThroughToClick() = runBlocking {
        val press = TvPress()
        var calls = 0
        press.begin(2, true)
        press.hold(this, 0, { true }) { calls++ }
        yield()
        assertEquals(1, calls)
        assertFalse(press.release(2))
        press.begin(4, true)
        press.hold(this, 0, { false }) { calls++ }
        yield()
        assertFalse(press.release(4))
        assertEquals(1, calls)
    }

    @Test fun releasedOrInterruptedHoldsCannotRunOnNewTarget() = runBlocking {
        val press = TvPress()
        repeat(4) {
            press.begin(3, true)
            press.hold(this, 0, { true }) { error("stale hold") }
            when (it) {
                0 -> press.clear()
                1 -> assertTrue(press.release(3))
                2 -> assertFalse(press.release(3, allowed = false))
                else -> press.begin(4, true)
            }
            yield()
        }
        assertTrue(press.release(4))
    }

    @Test fun repeatedNotificationsReturnToPairingControlsWithoutReplayingTheLastAction() {
        val nav = TvNavigation()
        nav.open(TvSection.Pair)
        nav.rememberRow("peer", 2)
        nav.rail()
        val previous = nav.request
        nav.pairingRequest()
        assertEquals(TvSection.Pair, nav.section)
        assertFalse(nav.inRail)
        assertTrue(nav.request > previous)
        assertEquals(0, nav.target(listOf("invite", "listen", "peer"), -1))
    }
}
