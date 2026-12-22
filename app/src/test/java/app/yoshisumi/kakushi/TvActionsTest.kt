package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvActionsTest {
    @Test fun locateOverridesOnlyTheChosenGroupsBookmarkAndKeepsTheRawMemberName() {
        val nav = TvNavigation()
        val node = "x".repeat(700)
        val group = Group("a", node)
        val other = Group("b", "first")
        nav.retainGroups(1, listOf(group, other))
        for (entry in listOf(group, other)) {
            nav.open(TvSection.Groups, entry)
            nav.rememberRow("node:previous", 1)
        }
        nav.open(TvSection.Groups)
        nav.locateTvMember(group)
        val ids = listOf("node:first", "node:previous", "node:$node")
        assertSame(group, nav.group)
        assertEquals(2, nav.target(ids, 0))
        nav.open(TvSection.Groups, other)
        assertEquals(1, nav.target(ids, 0))
    }

    @Test fun missingSelectionNeverLocatesTheFallbackRoute() {
        val nav = TvNavigation()
        nav.open(TvSection.Groups)
        val request = nav.request
        nav.locateTvMember(Group("test", "DIRECT", selectionMissing = true))
        nav.locateTvMember(Group("test", ""))
        assertNull(nav.group)
        assertEquals(request, nav.request)
    }

    private val group = Group("test", "a", "URLTest", selectable = false)
    private val snapshot = TvNodeSnapshot(listOf("a", "b"), 2, null)
    private val page = TvNodePage(snapshot)
    private val dashboard = Dashboard().apply {
        servicePhase("running", 7)
        groupsLoaded = true
        groups = listOf(group)
    }
    private val owner = dashboard.overviewCache
    private fun canProbe(open: Group? = group, shown: TvNodePage = page) =
        dashboard.canProbeTvNode(7, owner, group, open, shown, snapshot)

    @Test fun automaticGroupChangesItsChoiceWithoutEnablingManualSelection() {
        assertTrue(canProbe())
        dashboard.groups = listOf(group.copy(selected = "b"))
        assertTrue(canProbe())
        assertNull(liveSelectionGroup(group, group.title, owner, dashboard))
        assertFalse(canProbe(open = null))
        assertFalse(canProbe(open = group.copy(title = "other")))
        assertFalse(canProbe(open = group.copy(type = "Selector")))
        dashboard.groups = listOf(group.copy(type = "Fallback"))
        assertFalse(canProbe())
    }

    @Test fun oldNodeOrFailedRefreshCannotStartOrPublishAProbe() {
        assertFalse(canProbe(shown = page.refresh(null)))
        assertFalse(canProbe(shown = page.refresh(TvNodeSnapshot(snapshot.names, 2, null))))
        dashboard.groupsFailed = true
        assertFalse(canProbe())
        dashboard.groupsFailed = false
        dashboard.groupsLoaded = false
        assertFalse(canProbe())
        dashboard.groupsLoaded = true
        assertTrue(canProbe())
        dashboard.servicePhase("running", 8)
        dashboard.groups = listOf(group)
        dashboard.groupsLoaded = true
        assertFalse(canProbe())
        assertFalse(dashboard.canProbeTvNode(8, owner, group, group, page, snapshot))
        assertFalse(dashboard.canProbeTvNode(7, dashboard.overviewCache, group, group, page, snapshot))
    }

    @Test fun delayReplyMustContainExactlyOneNonnegativeInteger() {
        fun reply(vararg values: Any) = JSONObject().put("delays", JSONArray(values.toList()))
        assertEquals(37, tvProbeDelay(reply(37)))
        assertEquals(0, tvProbeDelay(reply(0)))
        assertNull(tvProbeDelay(JSONObject()))
        assertNull(tvProbeDelay(reply()))
        assertNull(tvProbeDelay(reply(1, 2)))
        assertNull(tvProbeDelay(reply(-1)))
        assertNull(tvProbeDelay(reply("1")))
        assertNull(tvProbeDelay(reply(1.5)))
        assertNull(tvProbeDelay(reply(1).put("error", "offline")))
    }
}
