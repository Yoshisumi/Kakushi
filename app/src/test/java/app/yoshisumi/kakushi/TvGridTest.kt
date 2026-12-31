package app.yoshisumi.kakushi

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.key.Key
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvGridTest {
    private class Frames : MonotonicFrameClock {
        var count = 0
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            yield()
            check(++count < 200)
            return onFrame(count * 16_666_667L)
        }
    }

    @Test fun aGridLineTracksOnlyItsOwnContentThatFitsInTheSafePane() {
        val tiles = intArrayOf(85, 116, 89, 54, 66)
        fun line(first: Int, columns: Int = 3, safe: Int = 360) =
            tvGridLineHeight(first, columns, tiles.size, safe, tiles::get)
        assertEquals(116, line(0))
        assertEquals(66, line(3))
        tiles[1] = 360
        assertEquals(360, line(0))
        assertEquals(89, line(0, safe = 359))
        tiles[1] = 54
        assertEquals(89, line(0))
        assertEquals(85, line(0, columns = 2))
        assertEquals(66, line(4, columns = 2))
        assertEquals(0, line(0, safe = 0))
    }

    @Test fun neighboringLinesMoveByOneRowNotAWholeScreen() {
        for (height in listOf(54, 87, 120)) for (count in 2..9) {
            val step = height + 8
            val safe = count * step - 8
            for (lines in 1..4) {
                assertEquals((step * lines).toFloat(),
                    tvUnmeasuredDistance(safe - height, height, 8, safe, lines, false), 0f)
                assertEquals((-step * lines).toFloat(),
                    tvUnmeasuredDistance(0, height, 8, safe, -lines, false), 0f)
            }
        }
        assertEquals(104f, tvUnmeasuredDistance(-384, 480, 8, 96, 1, true), 0f)
    }

    @Test fun revealTracksTheMeasuredNextRowInOneContinuousAnimation() = runBlocking(Frames()) {
        for (direction in listOf(-1f, 1f)) {
            var y = 0f
            val samples = mutableListOf<Float>()
            val grid = ScrollableState { delta ->
                y += delta
                samples.add(y * direction)
                delta
            }
            grid.animateTvReveal {
                val row = if (samples.isEmpty()) 54 else 90
                (row + 8) * direction - y
            }
            assertTrue(samples.size >= 6)
            assertTrue(samples.first() in 0.1f..49f)
            assertTrue(samples.zipWithNext().all { (a, b) -> b >= a && b - a < 49f })
            assertEquals(98f * direction, y, .01f)
        }
    }

    @Test fun noOpSkipsTheClockAndDisabledMotionReachesTheTargetInOneStep() {
        val frames = Frames()
        val disabled = object : MotionDurationScale { override val scaleFactor = 0f }
        runBlocking(frames + disabled) {
            val samples = mutableListOf<Float>()
            val grid = ScrollableState { samples.add(it); it }
            grid.animateTvReveal { 0f }
            assertEquals(0, frames.count)
            grid.animateTvReveal { 74f }
            assertEquals(listOf(74f), samples)
        }
    }

    @Test fun aReversalStartsAtTheInterruptedFrameAndCannotCommitTheOldFocus() = runBlocking(Frames()) {
        var y = 0f
        var committed = false
        val grid = ScrollableState { y += it; it }
        val forward = launch {
            grid.animateTvReveal { 124f - y }
            committed = true
        }
        while (y == 0f && forward.isActive) yield()
        forward.cancelAndJoin()
        assertTrue(y > 0f && y < 124f)
        grid.animateTvReveal { -62f - y }
        assertEquals(-62f, y, .01f)
        assertTrue(!committed && !grid.isScrollInProgress)
    }

    @Test fun readingLongTextUsesTheSameClockInBothDirections() = runBlocking(Frames()) {
        val samples = mutableListOf<Float>()
        val scroll = ScrollableState { delta -> samples.add(delta); delta }
        for (distance in listOf(65f, -65f)) {
            samples.clear()
            scroll.tvScrollBy(distance)
            assertTrue(samples.count { it != 0f } >= 6)
            assertTrue(samples.all { it * distance >= 0 })
            assertEquals(distance, samples.sum(), .01f)
        }
    }

    @Test fun sameFrameReadingStepsAccumulateReverseAndStopAtTheLastLine() = runBlocking(Frames()) {
        var position = 0f
        val reader = TvReader()
        val scroll = ScrollableState { delta -> position += delta; delta }
        fun step(down: Boolean) = reader.move(this, scroll, position.toInt()) {
            tvReadingStep(-it, 260, 100, down)
        }
        assertTrue(step(true) && step(false))
        assertTrue(!reader.moving)
        assertEquals(0f, position, 0f)
        assertTrue(step(true) && step(true))
        while (reader.moving) yield()
        assertEquals(130f, position, .01f)
        assertTrue(step(true) && step(true))
        while (reader.moving) yield()
        assertEquals(160f, position, .01f)
        assertTrue(!step(true))
        assertTrue(step(false))
        reader.cancel()
        yield()
        assertEquals(160f, position, .01f)
    }

    @Test fun refreshResolvesTheRequestedIdBeforeTheOldBookmarkWithoutReclaimingFocus() {
        val nav = TvNavigation()
        nav.open(TvSection.Groups)
        nav.rememberRow("old", 0)
        val items = listOf("other", "old", "destination").map { TvItem(it, it) }
        val ids = items.map { it.id }
        assertEquals(2, nav.tvGridStart(ids, items, true, true, "destination"))
        assertEquals(0, nav.tvGridStart(ids.reversed(), items.reversed(), true, true, "destination"))
        assertEquals(1, nav.tvGridStart(ids, items, true, true, "gone"))
        assertEquals(-1, nav.tvGridStart(ids, items, true, false, "destination"))
        nav.rail()
        assertEquals(-1, nav.tvGridStart(ids, items, true, true, "destination"))
    }

    @Test fun firstMeasureStartsNextToTheBookmarkEvenInLongGroups() {
        for (columns in 1..3) for (target in listOf(-1, 0, 1, 4, 1900, 2799)) {
            val first = tvInitialRow(target, columns)
            assertEquals(0, first % columns)
            assertTrue(first in 0..target.coerceAtLeast(0))
            assertTrue(target - first < 2 * columns)
        }
    }

    @Test fun breakpointsUseTheUsablePaneAndRespectLargeType() {
        for (scale in listOf(1f, 1.25f, 1.5f, 2f)) {
            assertEquals(1, tvGridColumns(480f * scale - 1, scale))
            assertEquals(2, tvGridColumns(480f * scale, scale))
            assertEquals(2, tvGridColumns(720f * scale - 1, scale))
            assertEquals(3, tvGridColumns(720f * scale, scale))
        }
        assertEquals(1, tvGridColumns(360f, .75f))
        assertEquals(3, tvGridColumns(2400f, 1f))
        assertEquals(2, tvGridColumns(720f, 1.5f))
        assertEquals(1, tvGridColumns(720f, 2f))
    }

    @Test fun tvOverscanAndScalingStillLeaveRoomForThreeColumns() {
        for (width in listOf(960f, 1280f, 1920f, 3840f)) {
            val tv = TvLayout(width, width * 9 / 16, 1f)
            assertEquals(3, tvGridColumns(tv.content, 1f))
        }
        val phone = TvLayout(800f, 360f, 1f, overscan = false)
        assertEquals(3, tvGridColumns(phone.content, 1f))
    }

    @Test fun onlyTheFirstColumnStopsLeftAndOnlyTheFinalLineStopsDown() {
        for (columns in 2..3) for (count in 1..73) for (index in 0 until count) {
            fun move(key: Key) = checkNotNull(tvGridNext(index, count, columns, key))
            val left = move(Key.DirectionLeft)
            val right = move(Key.DirectionRight)
            val up = move(Key.DirectionUp)
            val down = move(Key.DirectionDown)
            val line = index / columns
            val lastLine = (count - 1) / columns
            assertEquals(index % columns == 0, left == index)
            assertEquals(index % columns == columns - 1 || index == count - 1, right == index)
            assertEquals(line, left / columns)
            assertEquals(line, right / columns)
            assertEquals(if (line == 0) index else index - columns, up)
            assertEquals(line == lastLine, down == index)
            assertEquals(minOf(line + 1, lastLine), down / columns)
            assertTrue(down < count)
            if (down != count - 1) assertEquals(index % columns, down % columns)
        }
    }

    @Test fun downFromAMissingColumnLandsOnTheLastRealButton() {
        assertEquals(6, tvGridNext(5, 7, 3, Key.DirectionDown))
        assertEquals(7, tvGridNext(5, 8, 3, Key.DirectionDown))
        assertEquals(6, tvGridNext(3, 8, 3, Key.DirectionDown))
        assertEquals(4, tvGridNext(3, 5, 2, Key.DirectionDown))
        assertEquals(4, tvGridNext(7, 8, 3, Key.DirectionUp))
    }

    @Test fun rapidRepeatsUseThePreviousDestinationWithoutWrappingAtEitherSide() {
        var requested = 0
        fun press(key: Key) {
            requested = checkNotNull(tvGridNext(requested, 10_001, 3, key))
        }
        repeat(3) { press(Key.DirectionRight) }
        assertEquals(2, requested)
        repeat(3_332) { press(Key.DirectionDown) }
        assertEquals(9_998, requested)
        repeat(5) { press(Key.DirectionDown) }
        assertEquals(10_000, requested)
        repeat(2) { press(Key.DirectionLeft) }
        assertEquals(9_999, requested)
        press(Key.DirectionUp)
        assertEquals(9_996, requested)
    }

    @Test fun nonDirectionalKeysStayWithTheButtonOrWindow() {
        for (key in listOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.Back, Key.Menu, Key.PageDown))
            assertNull(tvGridNext(1, 5, 3, key))
    }

    @Test fun selectionAndBookmarksFollowIdsAcrossReorderingAndColumnChanges() {
        val nav = TvNavigation()
        nav.open(TvSection.Groups, Group("group", "1"))
        val rows = List(2_000) { TvItem("node:$it", "same label", selected = it == 1901) }
        val ids = rows.map { it.id }
        assertEquals(0, nav.tvGridStart(ids, rows, false, null))
        assertEquals(1901, nav.tvGridStart(ids, rows, true, null))
        nav.rememberRow(ids[1607], 1607)
        val reversed = rows.reversed()
        val moved = nav.tvGridStart(ids.reversed(), reversed, true, true)
        assertEquals(392, moved)
        assertEquals(ids[1607], reversed[moved].id)
        assertEquals(395, tvGridNext(moved, rows.size, 3, Key.DirectionDown))
        assertEquals(394, tvGridNext(moved, rows.size, 2, Key.DirectionDown))
        nav.rememberRow(reversed[moved].id, moved)
        val shorter = reversed.take(120)
        assertEquals(119, nav.tvGridStart(shorter.map { it.id }, shorter, true, true))
    }

    @Test fun refreshCannotTakeFocusFromRestartOrTheOpenMenu() {
        val nav = TvNavigation()
        nav.open(TvSection.Profiles)
        val rows = listOf(TvItem("one", "name", "detail"), TvItem("two", "name", available = false))
        val ids = rows.map { it.id }
        nav.rememberRow("two", 1)
        assertEquals(-1, nav.tvGridStart(ids, rows, true, false))
        nav.rail()
        assertEquals(-1, nav.tvGridStart(ids, rows, true, null))
        assertEquals(-1, nav.tvGridStart(ids, rows, true, true))
        nav.enterContent()
        assertEquals(1, nav.tvGridStart(ids, rows, true, null))
        assertEquals(-1, nav.tvGridStart(emptyList(), emptyList(), true, true))
    }
}
