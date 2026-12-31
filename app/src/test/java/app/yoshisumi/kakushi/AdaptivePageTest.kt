package app.yoshisumi.kakushi

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class AdaptivePageTest {
    @Test fun gestureAreaBelongsToTheListButNotToFixedControls() {
        val density = Density(1.75f)
        val safe = WindowInsets(42, 63, 17, 54)
        val list = PageEdges(safe, WindowInsets(0, 0, 0, 0))
        assertEquals(42, list.viewport.getLeft(density, LayoutDirection.Ltr))
        assertEquals(17, list.viewport.getRight(density, LayoutDirection.Ltr))
        assertEquals(63, list.viewport.getTop(density))
        assertEquals(0, list.viewport.getBottom(density))
        assertEquals(54, list.end.getBottom(density))
        val tabs = PageEdges(safe, safe)
        assertEquals(54, tabs.viewport.getBottom(density))
        assertEquals(0, tabs.end.getBottom(density))
    }

    @Test fun keyboardTaskbarAndCutoutOnlyConsumeTheOverlappingPartOnce() {
        val density = Density(2.5f)
        for (nav in listOf(0, 32, 54, 80, 144)) for (blocking in 0..480) {
            val full = maxOf(nav, blocking)
            val bounds = PageEdges(WindowInsets(bottom = full), WindowInsets(bottom = blocking))
            val outer = bounds.viewport.getBottom(density)
            assertEquals(blocking, outer)
            assertEquals(full, outer + bounds.end.getBottom(density))
        }
        assertFalse(PageLayout(960f, 503f, 1f, scrollEnd = 24f).split)
        assertTrue(PageLayout(960f, 504f, 1f, scrollEnd = 24f).split)
    }

    @Test fun footerAndReminderNeverConsumeTheGestureInsetTwiceOrCoverTheLastRow() {
        for (d in listOf(1f, 1.75f, 2.625f, 3f)) with(Density(d)) {
            for (system in listOf(0, 32, 54, 112)) for (reminder in listOf(0, 48, 116)) {
                val overlay = RestartOverlay()
                val padding = PagePadding(this, system.toDp(), overlay)
                assertFalse(overlay.onScreen)
                overlay.heightPx = reminder
                for (footer in listOf(0, 36, 84, 142)) {
                    padding.footerPx = footer
                    assertEquals(system + reminder, padding.reservedPx)
                    assertEquals(maxOf(36.dp.roundToPx(), system + 16.dp.roundToPx()) + reminder + footer,
                        padding.calculateBottomPadding().roundToPx())
                }
                assertEquals(reminder > 0, overlay.onScreen)
            }
        }
    }

    @Test fun aConstrainedFooterPreservesSpaceForTheListAndNeverReachesTheTitle() {
        for (height in 0..730) for (blocked in listOf(0, 54, 104, 182)) {
            val limit = footerViewport(height, blocked, 72)
            val spare = maxOf(0, height - blocked)
            assertTrue(limit in 0..spare)
            if (spare >= 144) assertTrue(spare - limit >= 72)
            if (spare >= 2) assertTrue(limit > 0 && spare > limit)
        }
        assertTrue(PageLayout(820f, 242f, 1f, 32f).restartInHeader)
        assertTrue(PageLayout(360f, 300f, 1.6f, 24f).restartInHeader)
        assertFalse(PageLayout(390f, 800f, 1f, 24f).restartInHeader)
    }

    @Test fun actionOverflowReservesBackTitleAndShortWindowRestartSlots() {
        assertTrue(PageLayout(176f, 220f, 1f).overflowActions(2))
        assertTrue(PageLayout(176f, 600f, 1f).overflowActions(2))
        assertTrue(PageLayout(224f, 220f, 1f).overflowActions(3))
        assertTrue(PageLayout(224f, 220f, 1f).overflowActions(2))
        assertFalse(PageLayout(224f, 220f, 1f).overflowActions(1))
        assertTrue(PageLayout(319f, 220f, 1f).overflowActions(3))
        assertFalse(PageLayout(320f, 220f, 1f).overflowActions(3))
        assertFalse(PageLayout(272f, 640f, 1f).overflowActions(3))
    }

    @Test fun shortDialogsScrollAsAWholeAndKeepPagedListsBounded() {
        for (scale in listOf(.85f, 1f, 1.5f, 2f)) {
            for (height in listOf(88, 120, 144, 180, 224)) {
                val dialog = DialogLayout(340.dp, height.dp, scale)
                assertTrue(dialog.wholeScroll)
                val content = dialog.pickerHeight
                assertTrue(content.value.isFinite())
                // Title (two lines), padding, progress, pager and Cancel.
                assertTrue(content >= (72 + 32 + 8 + 48 + 48 + 48).dp * maxOf(1f, scale))
            }
        }
        assertTrue(DialogLayout(176.dp, 680.dp, 1f).wholeScroll)
        assertTrue(DialogLayout(340.dp, 380.dp, 1.75f).wholeScroll)
        val normal = DialogLayout(340.dp, 560.dp, 1f)
        assertFalse(normal.wholeScroll)
        assertEquals(560.dp, normal.pickerHeight)
    }

    @Test fun phoneTabletDesktopAndSplitScreenUseActualSafeViewport() {
        for (width in listOf(240, 320, 390, 599, 600, 720, 839)) {
            val layout = PageLayout(width.toFloat(), 1000f, 1f)
            assertFalse(layout.split)
            assertEquals(1, layout.groups)
        }
        assertEquals(12, PageLayout(390f, 860f, 1f).gutter(true))
        assertEquals(22, PageLayout(600f, 960f, 1f).gutter(true))
        assertFalse(PageLayout(900f, 380f, 1f).split)
        assertFalse(PageLayout(840f, 640f, 1.4f).split)
        assertEquals(2, PageLayout(840f, 640f, 1f).groups)
        assertEquals(3, PageLayout(1200f, 720f, 1f).groups)
        assertEquals(1440, PageLayout(1800f, 1200f, 1f).maxWidth)
        assertTrue(TAB_BAR_HEIGHT in 48..64)
    }

    @Test fun everySplitReservesBothTouchTargetsAndReadableLabels() {
        for (width in 220..2048 step 7) for (scale in listOf(.85f, 1f, 1.25f, 1.5f, 1.8f, 2f)) {
            val layout = PageLayout(width.toFloat(), 720f, scale)
            if (layout.split) {
                val usable = minOf(width, layout.maxWidth) - 2 * layout.margin
                assertTrue((usable - layout.gap) / 2f >= 208f + 156f * maxOf(1f, scale))
                assertTrue((usable - (layout.groups - 1) * layout.gap) / layout.groups.toFloat() >=
                    176f + 154f * maxOf(1f, scale))
            }
        }
    }

    @Test fun wideNodeGridRestoresSameNodeThroughEveryColumnChange() {
        assertEquals(692f / 3, nodeCellWidth(704f, 3), .001f)
        assertEquals(577f, nodeCellWidth(1160f, 2), .001f)
        for (old in 1..3) for (new in 1..3) {
            val from = NodeGrid(old, false, true)
            val to = NodeGrid(new, false, false)
            val bookmark = from.bookmark(from.firstRow + 17, 28)
            val restored = to.restoreIndex(bookmark, 100) - to.firstRow
            assertTrue(17 * old in (restored * new) until ((restored + 1) * new))
        }
    }

    @Test fun groupGridReflowsByMemberInsteadOfRowNumber() {
        for (from in 1..3) for (to in 1..3) for (row in 0..70) {
            val next = groupRowAfterResize(row, from, to, 83)
            assertTrue(minOf(row * from, 82) in next * to until (next + 1) * to)
        }
        assertEquals(0, groupRowAfterResize(19, 1, 2, 0))
        assertEquals(4, groupRowAfterResize(Int.MAX_VALUE, 3, 2, 10))
    }

    @Test fun secondPaneRetainsAnchorWhenResizingOrChangingOtherDeviceCount() {
        for (size in 1..33) for (row in 0..33) {
            val single = PanePosition(size + row, 21)
            val right = checkNotNull(movePanePosition(true, size, false, single))
            assertEquals(PanePosition(row, 21), right)
            assertEquals(single, movePanePosition(false, size, true, right))
            assertEquals(PanePosition(size + row + 2, 21), movePanePosition(false, size + 2, true, right))
            assertNull(movePanePosition(false, size, false, right))
            assertNull(movePanePosition(true, size, true, PanePosition(size - 1, 10)))
        }
    }
}
