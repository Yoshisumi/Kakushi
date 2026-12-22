package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupRoutesTest {
    @Test fun nestedChoicesKeepTheMemberNameAndFollowSnapshotChanges() {
        val root = Group("root", "auto")
        val auto = Group("auto", "backup", "URLTest", false)
        val backup = Group("backup", "A", "Fallback", false)
        val routes = GroupRoutes(listOf(root, auto, backup))
        assertEquals("auto → A", routes.summary(root))
        assertEquals("A", routes.selection("auto", "URLTest"))
        assertEquals("A", routes.summary(backup))
        assertNull(routes.selection("auto", "Direct"))
        assertNull(routes.selection("absent", "Selector"))
        assertEquals("auto → B", GroupRoutes(listOf(root, auto, backup.copy(selected = "B"))).summary(root))
    }

    @Test fun uncertainGroupsNeverSupplyAnInferredNode() {
        val root = Group("root", "nested")
        for (type in listOf("LoadBalance", "Smart", "Relay", "", "unknown")) {
            val nested = Group("nested", "A", type, false)
            val routes = GroupRoutes(listOf(root, nested))
            assertNull(routes.selection("nested", type))
            assertEquals("nested", routes.summary(root))
        }
        assertNull(GroupRoutes(listOf(root, Group("nested", "  "))).selection("root", "Selector"))
        assertNull(GroupRoutes(listOf(root, root.copy(selected = "B"))).selection("root", "Selector"))
        assertNull(GroupRoutes(emptyList()).selection("root", "Selector"))
    }

    @Test fun cyclesInvalidateTheirWholePathWithoutAffectingOtherGroups() {
        val groups = listOf(Group("root", "a"), Group("a", "b"), Group("b", "a"),
            Group("self", "self"), Group("other", "DIRECT"))
        val routes = GroupRoutes(groups)
        groups.take(4).forEach { assertNull(routes.selection(it.title, it.type)) }
        assertEquals("DIRECT", routes.selection("other", "Selector"))
    }

    @Test fun deepRoutesDoNotRecurse() {
        val groups = List(20_000) { Group("g$it", "g${it + 1}") }
        assertEquals("g1 → g20000", GroupRoutes(groups).summary(groups.first()))
    }
}
