package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Test

class TvNetworkSettingsTest {
    private val apps = listOf(
        RemoteAccessApp(AccessPackage("c.app", 1, false, true), "Alpha", 3, 4),
        RemoteAccessApp(AccessPackage("a.app", 2, false, true), "Beta", 2, 4),
        RemoteAccessApp(AccessPackage("b.app", 3, false, true), "alpha", 1, 5),
        RemoteAccessApp(AccessPackage("system.app", 1, true, true), "System", 4, 6),
        RemoteAccessApp(AccessPackage("offline.app", 4, false, false), "Offline", 5, 7),
    )

    @Test fun sortMatchesPhoneIncludingTiesAndReverse() {
        val cases = mapOf(
            AccessSort.NAME to listOf("b.app", "c.app", "a.app"),
            AccessSort.PACKAGE to listOf("a.app", "b.app", "c.app"),
            AccessSort.INSTALLED to listOf("b.app", "a.app", "c.app"),
            AccessSort.UPDATED to listOf("a.app", "c.app", "b.app"),
        )
        for ((sort, expected) in cases) {
            assertEquals(expected, apps.tvAccessOrder(sort, false, false, false).map { it.rule.name })
            assertEquals(expected.reversed(), apps.tvAccessOrder(sort, true, false, false).map { it.rule.name })
        }
    }

    @Test fun filtersHideRowsWithoutSplittingSharedUids() {
        val index = AccessIndex(apps.map { it.rule })
        fun shown(system: Boolean, offline: Boolean) =
            apps.tvAccessOrder(AccessSort.PACKAGE, false, system, offline).map { it.rule.name }
        val regular = shown(false, false)
        assertEquals(regular + "system.app", shown(true, false))
        assertEquals(regular + "offline.app", shown(false, true))
        assertEquals(regular + listOf("offline.app", "system.app"), shown(true, true))
        val selected = index.expand(listOf("system.app"))
        val visible = regular.filter { it in selected }
        assertEquals(listOf("c.app"), visible)
        assertEquals(setOf("offline.app"), index.batch(selected + "offline.app", visible, AccessBatch.INVERT))
    }
}
