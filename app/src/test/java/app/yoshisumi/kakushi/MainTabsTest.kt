package app.yoshisumi.kakushi

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainTabsTest {
    @Test fun threeDestinationsHaveDistinctIconsAndAccessibleNamesInOrder() {
        assertEquals(listOf(MainTab.Home, MainTab.Groups, MainTab.Devices), MainTab.entries.toList())
        assertEquals(listOf(R.string.tab_home, R.string.groups, R.string.paired_devices),
            MainTab.entries.map { it.title })
        assertEquals(6, MainTab.entries.flatMap { listOf(it.icon, it.selectedIcon) }.distinct().size)
    }

    @Test fun fastSwitchesNeedNoActivityResumeAndReselectionIsSilent() {
        val tabs = TabNavigation()
        assertFalse(tabs.canGoBack)
        repeat(50) {
            for (target in listOf(MainTab.Groups, MainTab.Devices, MainTab.Groups, MainTab.Home)) {
                assertTrue(tabs.select(target))
                assertFalse(tabs.select(target))
                assertEquals(target, tabs.current)
                assertEquals(target != MainTab.Home, tabs.canGoBack)
            }
        }
    }

    @Test fun activityRestoresOnlyAKnownDestinationAndDefaultsToHome() {
        for (name in listOf(null, "", "unknown")) assertEquals(MainTab.Home, TabNavigation(name).current)
        for (target in MainTab.entries) {
            val original = TabNavigation()
            original.select(target)
            val restored = TabNavigation(original.current.name)
            assertEquals(target, restored.current)
            assertEquals(original.canGoBack, restored.canGoBack)
        }
    }

    @Test fun onlyCommittedBackReturnsDirectlyHomeWithOrWithoutAReminder() {
        for (visible in listOf(false, true)) for (tab in listOf(MainTab.Groups, MainTab.Devices)) {
            val tabs = TabNavigation()
            tabs.select(if (tab == MainTab.Groups) MainTab.Devices else MainTab.Groups)
            tabs.select(tab)
            val overlay = RestartOverlay()
            overlay.back = { tabs.select(MainTab.Home) }
            assertFalse(overlay.handlesBack(visible, imeVisible = true, toHome = tabs.canGoBack))
            assertTrue(overlay.handlesBack(visible, imeVisible = false, toHome = tabs.canGoBack))
            val canceled = overlay.begin(visible)
            assertTrue(overlay.end(canceled, commit = false))
            assertEquals(tab, tabs.current)
            val committed = overlay.begin(visible)
            assertFalse(overlay.end(canceled, commit = true))
            assertTrue(overlay.end(committed, commit = true))
            assertEquals(MainTab.Home, tabs.current)
            assertFalse(tabs.canGoBack)
            assertFalse(overlay.swiping)
        }
    }

    @Test fun switchingAwayDropsOnlyTheTabSubscriptionAndNeverTheHomeBinding() {
        var releases = 0
        val pages = PageVisibility { releases++ }
        pages.start(false) // HomeActivity starts.
        repeat(10) {
            pages.start(true) // Groups tab enters.
            pages.start(true) // Detail or remote request overlaps.
            pages.stop(true) // Tab leaves.
            assertTrue(pages.needsGroups)
            assertEquals(it, releases)
            pages.stop(true)
            assertEquals(it + 1, releases)
            assertTrue(pages.visible)
            assertFalse(pages.needsGroups)
        }
        pages.stop(false)
        assertFalse(pages.visible)
    }

    @Test fun navigationIconsStayReadableOnMaterialContainerRoles() {
        for (colors in listOf(
            lightColorScheme(), darkColorScheme(),
            lightColorScheme(secondaryContainer = Color.White, onSecondaryContainer = Color.White,
                surfaceContainer = Color.White, onSurfaceVariant = Color.White),
            darkColorScheme(secondaryContainer = Color.Black, onSecondaryContainer = Color.Black,
                surfaceContainer = Color.Black, onSurfaceVariant = Color.Black),
        )) {
            val indicator = colors.secondaryContainer
            assertTrue(readableForeground(indicator, colors.onSecondaryContainer).hasGraphicContrast(indicator))
            val background = colors.surfaceContainer
            assertTrue(readableForeground(background, colors.onSurfaceVariant).hasGraphicContrast(background))
        }
    }
}
