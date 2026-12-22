package app.yoshisumi.kakushi

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLayoutTest {
    @Test fun savingWifiAndCheckingRootBlockRepeatPressesWithoutFlashingLocks() {
        for (id in listOf("connected", "capture:TPROXY", "capture:EBPF")) {
            for (selected in listOf(false, true)) {
                for (busy in listOf(false, true, true, false)) {
                    val row = TvItem(id, id, selected = selected, available = !busy)
                    assertEquals(!busy, row.available)
                    assertEquals(selected, row.selected)
                    assertFalse(row.locked)
                }
            }
        }
    }

    @Test fun explicitRestrictionRemainsLockedEvenAfterTheWriteCompletes() {
        for (busy in listOf(false, true, false)) {
            val row = TvItem("profile", "Profile", available = !busy, locked = true)
            assertTrue(row.locked)
            assertFalse(row.available)
        }
    }

    @Test fun settingsInkUsesTheWordmarkBoundsInsteadOfTheFontLineBox() {
        for (height in listOf(30f, 36f, 76f, 108f)) {
            for ((top, bottom) in listOf(-.86f to .10f, -.90f to .13f, -.78f to .16f)) {
                val title = TvTitleInk(height, top * height, bottom * height)
                val first = title.baseline + top * title.fontSize
                val last = title.baseline + bottom * title.fontSize
                assertEquals(height / 56f, first, .01f)
                assertEquals(52f * height / 56f, last, .01f)
                for (short in listOf(true, false)) {
                    val density = height / if (short) 30f else 36f
                    val header = (if (short) 48f else 68f) * density
                    val y = tvHeadingTop(header, height)
                    assertEquals(y + first, header - y - last, .01f)
                    assertTrue(y + first >= 10f * density)
                }
            }
        }
    }

    @Test fun selectedFocusKeepsEachGradientStopBrightAndControlFitsItsSlot() {
        val white = Color(0xFFE6E1E5)
        val idle = Color(0xFF1C2421)
        for (stop in tvRise) {
            val rest = tvFocusColor(stop, false, idle, white)
            val focus = tvFocusColor(stop, true, idle, white)
            assertEquals(stop, rest)
            assertEquals(white, focus)
            for (frame in 0..12) {
                val background = lerp(rest, focus, frame / 12f)
                assertTrue(background.luminance() > .5f)
                val ink = Color(0xFF00382D)
                assertEquals(ink, readableForeground(background, ink))
            }
        }
        assertEquals(idle, tvFocusColor(null, false, idle, white))
        assertEquals(white, tvFocusColor(null, true, idle, white))
        assertTrue(72f * TV_CONTROL_FOCUS_SCALE in 80f..82f)
    }

    @Test fun buttonContentIsCenteredInsideTheSurfaceEvenWhenItsRowIsShorter() {
        var placement: Alignment? = null
        val scope = object : BoxScope {
            override fun Modifier.align(alignment: Alignment) = apply { placement = alignment }
            override fun Modifier.matchParentSize() = apply { error("must measure multiline text") }
        }
        for (iconOnly in listOf(true, false)) for (min in listOf(48, 54)) for (row in listOf(43, 44, 65, 91)) {
            placement = null
            Modifier.tvButtonRow(scope, iconOnly)
            val height = maxOf(min, row)
            val y = checkNotNull(placement).align(IntSize(210, row), IntSize(210, height), LayoutDirection.Ltr).y
            assertTrue(kotlin.math.abs(2 * y + row - height) <= 1)
        }
    }

    @Test fun forcedLandscapeTvUsesTheActualBottomInsetAndFitsFiveButtons() {
        for ((width, height) in listOf(900f to 400f, 800f to 360f, 740f to 320f, 896f to 356f)) {
            val tv = TvLayout(width, height, 1f, overscan = false)
            assertEquals(0f, tv.insetY, 0f)
            assertEquals(height, tv.safeHeight, .001f)
            assertEquals(32f, tv.bottom(32f), .001f)
            assertTrue(tv.insetX in 8f..16f)
            val railHeight = tv.safeHeight - (if (height < 368f) 48f else 68f) - tv.bottom(0f)
            val rail = TvRailSize(railHeight)
            assertTrue(rail.button >= 48)
            assertTrue(5 * rail.button + 4 * rail.spacing <= railHeight)
        }
        val tv = TvLayout(1920f, 1080f, 1f)
        val remaining = tv.safeHeight - 68f
        val rail = TvRailSize(remaining)
        assertTrue(TvCategory.entries.size * (rail.button + rail.spacing) - rail.spacing <= remaining)
        assertEquals(27f, tv.bottom(0f), .001f)
        assertEquals(39f, tv.bottom(24f), .001f)
        assertEquals(48, TvRailSize(113f).button)
    }

    @Test fun finalTvActionScrollsClearOfTheScreenEdgeWithoutDoublingOverscan() {
        for (tv in listOf(TvLayout(912f, 420f, 1f, false), TvLayout(740f, 320f, 1f, false),
            TvLayout(1920f, 1080f, 1f), TvLayout(3840f, 2160f, 1f))) {
            val end = tv.bottom(0f)
            assertEquals(maxOf(16f, tv.insetY / tv.scale), end, .001f)
            val viewport = tv.safeHeight - 68f
            for (height in listOf(54f, 70f, 92f)) {
                val bounds = TvFocusBounds(end)
                val scroll = bounds.calculateScrollDistance(viewport - height, height, viewport)
                assertEquals(end, scroll, .001f)
                assertEquals(0f, bounds.calculateScrollDistance(viewport - height - scroll, height, viewport), .001f)
            }
        }
    }

    @Test fun focusScrollKeepsBothEdgesOfTheButtonInsideTheSafePane() {
        for (height in listOf(96, 216, 540, 980)) for (end in listOf(0, 24, 54)) {
            val bounds = TvFocusBounds(end.toFloat())
            for (size in listOf(44, 54, 92, 208)) for (top in -110..height step 3) {
                val delta = bounds.calculateScrollDistance(top.toFloat(), size.toFloat(), height.toFloat())
                val y = top - delta
                if (size > height - end) {
                    assertTrue(y <= 0 && y + size >= height - end)
                } else {
                    assertTrue(y >= 0 && y + size <= height - end)
                    if (top >= 0 && top + size <= height - end) assertEquals(0f, delta, 0f)
                }
            }
        }
    }

    @Test fun oversizedHeaderCanBeReadInBothDirectionsAndThenReleasesFocus() {
        assertEquals(0f, tvReadingStep(0, 54, 100, true), 0f)
        assertEquals(0f, tvReadingStep(0, 200, 100, false), 0f)
        assertEquals(65f, tvReadingStep(0, 200, 100, true), .01f)
        assertEquals(35f, tvReadingStep(-65, 200, 100, true), .01f)
        assertEquals(0f, tvReadingStep(-100, 200, 100, true), 0f)
        assertEquals(-65f, tvReadingStep(-100, 200, 100, false), .01f)
        assertEquals(-35f, tvReadingStep(-35, 200, 100, false), .01f)
    }

    @Test fun upRevealsTheIntroEvenWhenTheFirstButtonIsAlreadyFullyVisible() {
        assertEquals(-70f, tvReadingStep(-70, 176, 230, down = false, header = true), .01f)
        assertEquals(0f, tvReadingStep(0, 176, 230, down = false, header = true), .01f)
        assertEquals(0f, tvReadingStep(-70, 176, 230, down = false), .01f)
        assertEquals(0f, tvReadingStep(-70, 176, 230, down = true, header = true), .01f)
    }

    @Test fun enterMustRevealAnOffscreenActionBeforeItCanRun() {
        // The first item's measured height includes a long, non-clickable intro.
        assertFalse(tvActionInView(bottom = 330, button = 54, height = 200))
        assertFalse(tvActionInView(bottom = 225, button = 54, height = 200))
        assertFalse(tvActionInView(bottom = 45, button = 54, height = 200))
        assertTrue(tvActionInView(bottom = 200, button = 54, height = 200))
        assertTrue(tvActionInView(bottom = 54, button = 54, height = 200))
        assertTrue(tvActionInView(bottom = 280, button = 330, height = 200))
        assertFalse(tvActionInView(bottom = 144, button = 330, height = 200))
        assertFalse(tvActionInView(bottom = 54, button = 54, height = 0))
    }

    @Test fun unusuallyLongLabelsPreserveTheDistinctiveSuffixAndWholeCodePoints() {
        val typical = "a".repeat(510) + "01"
        assertEquals(typical, tvReadableTitle(typical))
        val pair = String(Character.toChars(0x20000))
        val prefix = "a".repeat(255) + pair + "b".repeat(300) + pair
        val first = tvReadableTitle(prefix + "a".repeat(254) + "1")
        val second = tvReadableTitle(prefix + "a".repeat(254) + "2")
        assertTrue(first.length <= 513 && first.endsWith("1") && second.endsWith("2"))
        assertEquals(first, first.encodeToByteArray().decodeToString())
        assertFalse(second == first)
    }

    @Test fun shortOrLargeTypeTvKeepsTheRestartActionInsideTheScrollableMenu() {
        assertTrue(TvLayout(730f, 220f, 1f, false).restartInRail)
        assertTrue(TvLayout(730f, 330f, 2f, false).restartInRail)
        assertFalse(TvLayout(1920f, 1080f, 1f).restartInRail)
    }

    @Test fun pagingTheRailAwayFromRestartMakesTheNextConfirmationRevealOnly() {
        val press = TvPress()
        for (tail in listOf(0, 24, 56)) {
            val viewport = 162 + tail
            fun shown(remaining: Int, button: Int = 54) =
                tvRailEndInView(remaining, button, viewport, tail)
            assertTrue(shown(0))
            assertFalse(shown(1))
            assertFalse(shown(Int.MAX_VALUE))
            press.begin(71, shown(162)) // PageUp left focus on the old row.
            assertTrue(shown(0))
            assertFalse(press.release(71))
            press.begin(72, shown(0))
            assertTrue(press.release(72))
            assertTrue(shown(30, 192))
            assertFalse(shown(31, 192))
        }
        assertFalse(tvRailEndInView(0, 54, 0, 0))
    }

    @Test fun manualModesNeverQueryHardwareAndLeanbackShortCircuitsUiMode() {
        fun unexpected(): Boolean = error("unexpected system query")
        assertTrue(InterfaceMode.Tv.resolve(::unexpected, ::unexpected))
        assertFalse(InterfaceMode.Phone.resolve(::unexpected, ::unexpected))
        assertTrue(InterfaceMode.Auto.resolve({ true }, ::unexpected))
        assertTrue(InterfaceMode.Auto.resolve({ false }, { true }))
        assertFalse(InterfaceMode.Auto.resolve({ false }, { false }))
    }

    @Test fun fullHdAndUltraHdKeepRelativeViewingSizeAcrossLogicalDensities() {
        for (multiple in listOf(1f, 4f / 3f, 1.5f, 2f)) {
            val layout = TvLayout(960f * multiple, 540f * multiple, 1f)
            assertEquals(multiple, layout.scale, .001f)
            assertEquals(864f, layout.frame, .01f)
            assertEquals(486f, layout.safeHeight, .01f)
            assertEquals(48f * multiple, layout.insetX, .01f)
            assertEquals(27f * multiple, layout.insetY, .01f)
            assertFalse(layout.compact)
            assertTrue(layout.inlineQr)
            assertTrue(TvOverviewLayout(layout.content, 1f, true).split)
        }
    }

    @Test fun largerFontsAndShortOrNarrowWindowsReflowInsteadOfShrinkingText() {
        val bigText = TvLayout(960f, 540f, 1.8f)
        assertTrue(bigText.compact)
        assertFalse(bigText.inlineQr)
        val small = TvLayout(640f, 360f, 1.5f)
        assertEquals(1f, small.scale, 0f)
        assertTrue(small.compact)
        assertFalse(TvOverviewLayout(small.content, 1.5f, true).split)
        val ultraWide = TvLayout(2400f, 540f, 1f)
        assertEquals(1f, ultraWide.scale, 0f)
        assertEquals(2160f, ultraWide.frame, 0f)
        assertEquals(2.5f, TvLayout(3840f, 2160f, 1f).scale, 0f)
    }

    @Test fun railContentAndQrStayInsideBothSafeAxes() {
        for (w in listOf(320, 480, 640, 793, 794, 960, 1280, 1920, 3840))
            for (h in listOf(240, 360, 480, 540, 720, 1080, 2160))
                for (font in listOf(.85f, 1f, 1.25f, 2f)) {
                    val t = TvLayout(w.toFloat(), h.toFloat(), font)
                    assertTrue(t.rail < t.frame && t.rail > 0f)
                    assertEquals(t.frame, t.content, 0f)
                    assertTrue(t.frame * t.scale <= w * .9f + .01f)
                    assertTrue(t.safeHeight * t.scale <= h * .9f + .01f)
                    assertTrue(t.qr > 0 && t.qr <= t.content && t.qr <= t.safeHeight)
                    if (t.inlineQr) assertTrue(t.content - t.qr >= 280f * font.coerceAtLeast(1f))
                }
    }

    @Test fun theMenuNeverTakesSpaceFromThePage() {
        for (w in listOf(320f, 720f, 860f, 960f, 1920f, 3840f)) {
            for (tv in listOf(true, false)) {
                val layout = TvLayout(w, w * .5625f, 1f, tv)
                assertEquals(w, layout.content * layout.scale + 2 * layout.insetX, .01f)
                assertTrue(layout.rail <= layout.content * .9f)
                assertTrue(layout.rail >= 230f)
            }
        }
        assertTrue(tvRestScale(false) < tvRestScale(true))
        assertTrue(tvRestScale(true) < 1f)
        assertTrue(1f / tvRestScale(false) > 1.05f)
    }

    @Test fun invitationCountdownUsesMonotonicDeadlineAndRoundsUpOnlyBeforeExpiry() {
        assertEquals(300, tvSecondsLeft(500_000, 100_000))
        assertEquals(300, tvSecondsLeft(500_000, 200_000))
        assertEquals(2, tvSecondsLeft(500_000, 498_999))
        assertEquals(1, tvSecondsLeft(500_000, 499_999))
        assertEquals(0, tvSecondsLeft(500_000, 500_000))
        assertEquals(0, tvSecondsLeft(500_000, 500_001))
    }
}
