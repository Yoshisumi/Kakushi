package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class GroupNavigationTest {
    private val group = Group("route", "A")

    @Test fun missingSelectionDoesNotCheckLocateOrResolveTheGuardAsARealReject() {
        val row = JSONObject().put("name", "route").put("type", "Selector")
            .put("now", "REJECT").put("selectable", true)
        val legacy = Group(row)
        val lost = Group(row.put("selectionMissing", true))
        val parent = Group("outer", "route")
        val nodes = NodeRows(listOf(InspectNode("REJECT")), SearchTerms(""), NodeOrder.Original, false)
        assertNull(lost.selectedMember)
        assertEquals(-1, nodes.selection(lost.selectedMember).selectedIndex)
        val routes = GroupRoutes(listOf(parent, lost))
        assertNull(routes.selection("route", "Selector"))
        assertEquals("route", routes.summary(parent))
        assertEquals("REJECT", legacy.selectedMember)
        assertEquals(0, nodes.selection(legacy.selectedMember).selectedIndex)
        assertEquals("route → REJECT", GroupRoutes(listOf(parent, legacy)).summary(parent))
    }

    @Test fun realRejectCanReplaceTheGuardOnceAndPendingChoicesStillWin() {
        val recovered = group.copy(selected = "REJECT")
        val lost = recovered.copy(selectionMissing = true)
        val intents = GroupIntents()
        assertEquals(true, intents.request(lost, "REJECT", 1))
        assertEquals(false, intents.request(lost, "REJECT", 2))
        intents.reply(1, true)
        assertEquals(false, intents.request(lost, "REJECT", 3))
        intents.refreshed()
        assertEquals(false, intents.request(recovered, "REJECT", 4))
        assertEquals(true, intents.request(recovered, "DIRECT", 5))
        assertEquals(true, intents.request(lost, "REJECT", 6))
        intents.reply(5, true)
        intents.refreshed()
        assertEquals(false, intents.request(lost, "REJECT", 7))
        intents.reply(6, false)
        assertEquals(true, intents.request(lost, "REJECT", 8))
    }

    @Test fun backToTheCheckedNodeIsStillAnIntentUntilTheCoreCatchesUp() {
        val intents = GroupIntents()
        assertEquals(false, intents.request(group, "A", 1))
        assertEquals(true, intents.request(group, "B", 2))
        assertEquals(false, intents.request(group, "B", 3))
        assertEquals(true, intents.request(group, "A", 4))
        intents.reply(2, true)
        intents.refreshed()
        val changed = group.copy(selected = "B")
        assertEquals(false, intents.request(changed, "A", 5))
        intents.reply(4, true)
        assertEquals(true, intents.request(changed, "B", 6))
        intents.refreshed()
        assertEquals(false, intents.request(group, "B", 7))
        intents.reply(6, false)
        assertEquals(true, intents.request(group, "B", 8))
    }

    @Test fun independentGroupsAndRebindDoNotSharePendingSelectionState() {
        val intents = GroupIntents()
        val second = group.copy(title = "elsewhere")
        assertEquals(true, intents.request(group, "B", 1))
        assertEquals(true, intents.request(second, "B", 2))
        intents.reply(1, true)
        intents.refreshed()
        assertEquals(true, intents.request(group, "B", 3))
        assertEquals(false, intents.request(second, "B", 4))
        intents.clear()
        assertEquals(false, intents.request(second, "A", 5))
        assertEquals(false, intents.request(group.copy(selectable = false), "B", 6))
    }

    @Test fun settingsKeepsStatusBindingWithoutFetchingHiddenGroups() {
        val pages = PageVisibility()
        pages.start(groups = true) // home
        pages.start(groups = false) // settings enters
        assertEquals(true, pages.needsGroups)
        pages.stop(groups = true)
        assertEquals(true, pages.visible)
        assertEquals(false, pages.needsGroups)
        pages.start(groups = true) // predictive back preview
        assertEquals(true, pages.needsGroups)
        pages.stop(groups = true) // cancelled
        assertEquals(false, pages.needsGroups)
        pages.stop(groups = false)
        assertEquals(false, pages.visible)
    }

    @Test fun overlappingHomeAndGroupShareTheSameSubscription() {
        val pages = PageVisibility()
        pages.start(groups = false)
        assertEquals(false, pages.needsGroups)
        pages.start(groups = true)
        pages.stop(groups = false)
        pages.start(groups = true)
        pages.stop(groups = true)
        assertEquals(true, pages.needsGroups)
        pages.stop(groups = true)
        assertEquals(false, pages.needsGroups)
        assertEquals(false, pages.visible)
    }

    @Test fun recreationWaitsForSnapshotEvenWhenThereIsACachedGroup() {
        for (phase in listOf("checking", "starting", "running")) {
            assertEquals(GroupDestination.Waiting, groupDestination("route", phase, false, listOf(group)))
            assertEquals(GroupDestination.Waiting, groupDestination("route", phase, false, emptyList()))
        }
    }

    @Test fun selectOnlyAfterTheRequestedGroupIsAvailable() {
        assertEquals(GroupDestination.Ready(group), groupDestination("route", "running", true, listOf(group)))
        assertEquals(GroupDestination.Close, groupDestination("other", "running", true, listOf(group)))
        assertEquals(GroupDestination.Close, groupDestination("route", "running", true, emptyList()))
    }

    @Test fun disconnectReturnsToHomeInsteadOfOpeningSettings() {
        assertEquals(GroupDestination.Close, groupDestination("route", "idle", false, emptyList()))
    }

    @Test fun tapFromOldCheckMarkUsesTheSnapshotAfterThePendingIntentClears() {
        val state = Dashboard()
        state.servicePhase("running", 1L)
        val session = state.overviewCache
        val intents = GroupIntents()
        assertEquals(true, intents.request(group, "B", 1))
        intents.reply(1, true)
        val live = group.copy(selected = "B")
        state.groups = listOf(live)
        state.groupsLoaded = true
        intents.refreshed()
        val resolved = checkNotNull(liveSelectionGroup(group, "route", session, state))
        assertSame(live, resolved)
        assertEquals(true, intents.request(resolved, "A", 2))
    }

    @Test fun lateTapRequiresTheSameSessionActiveGroupTypeAndPermission() {
        val other = group.copy(title = "other")
        val groups = listOf(other, group)
        val state = Dashboard()
        state.servicePhase("running", 1L)
        val session = state.overviewCache
        fun resolve(rendered: Group = group, active: String = "route") =
            liveSelectionGroup(rendered, active, session, state)
        state.groups = groups
        assertNull(resolve())
        state.groupsLoaded = true
        assertSame(group, resolve())
        assertNull(resolve(active = "other"))
        assertNull(resolve(group.copy(selectable = false)))
        state.groups = listOf(other)
        assertNull(resolve())
        state.groups = listOf(group.copy(selectable = false))
        assertNull(resolve())
        state.groups = listOf(group.copy(type = "URLTest"))
        assertNull(resolve())
        state.phase = "checking"
        state.groups = groups
        state.groupsLoaded = true
        assertNull(resolve())
        state.servicePhase("running", 2L)
        state.groups = groups
        state.groupsLoaded = true
        assertNull(resolve())
    }

    @Test fun providerBookmarksSurviveRebindingAndIgnoreDisposalFromAPreviousSession() {
        val state = Dashboard()
        val model = NodeBookmarks()
        state.servicePhase("running", 1L)
        val first = model.forSession(state.overviewCache)
        first.save("Aa", "tokyo", true, NodeGrid(2, true, true).bookmark(14, 17))
        first.save("BB", "osaka", true, NodeBookmark(8, 5))
        state.phase = "checking"
        state.servicePhase("running", 1L)
        val restored = model.forSession(state.overviewCache)
        restored.save("Aa", "tokyo", false, NodeBookmark())
        assertEquals(GroupVisit("tokyo", NodeBookmark(22, 17)), restored["Aa"])
        assertEquals(23, NodeGrid(1, false, false).restoreIndex(restored["Aa"]!!.bookmark, 100))
        assertEquals(GroupVisit("osaka", NodeBookmark(8, 5)), restored["BB"])
        state.servicePhase("running", 2L)
        val fresh = model.forSession(state.overviewCache)
        first.save("Aa", "old", true, NodeBookmark(33, 9))
        assertNull(fresh["Aa"])
        assertNull(fresh["BB"])
    }

    @Test fun visitsUseFullNamesEvenWithHashCollisionsAndReorderedTabs() {
        val prefix = "shared".repeat(200)
        val a = prefix + "Aa"
        val b = prefix + "BB"
        assertEquals(a.hashCode(), b.hashCode())
        val visits = GroupVisits()
        visits.save(a, "tokyo", true, NodeGrid(1, false, false).bookmark(101, 27))
        visits.save(b, "osaka", true, NodeBookmark(4))
        visits.retain(listOf(group.copy(title = b), group.copy(title = a)))
        assertEquals(GroupVisit("tokyo", NodeBookmark(100, 27)), visits[a])
        assertEquals(52, NodeGrid(2, true, false).restoreIndex(visits[a]!!.bookmark, 101))
        assertEquals(GroupVisit("osaka", NodeBookmark(4)), visits[b])
        visits.retain(listOf(group.copy(title = b)))
        assertEquals(null, visits[a])
    }

    @Test fun quickSwitchDuringLoadingPreservesBookmarkUnlessQueryChanged() {
        val visits = GroupVisits()
        visits.save("route", "abc", true, NodeBookmark(77, 14))
        visits.save("route", "abc", false, NodeBookmark())
        assertEquals(GroupVisit("abc", NodeBookmark(77, 14)), visits["route"])
        visits.save("route", "new", false, NodeBookmark())
        assertEquals(GroupVisit("new"), visits["route"])
        visits.save("route", "new", true, NodeBookmark(5, 12))
        visits.save("route", "new", true, NodeBookmark())
        assertEquals(GroupVisit("new"), visits["route"])
    }
}
