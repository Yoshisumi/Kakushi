package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupFilterTest {
    private val auto = Group("auto", "A", "URLTest", false)
    private val root = Group("root", "auto")

    @Test fun mixedGroupsFollowCapabilityAndKeepSourceOrder() {
        val other = Group("first", "", "Other", true)
        val groups = listOf(auto, root, Group("locked", "", "Selector", false), other)
        val all = GroupFilter(groups, false)
        assertTrue(all.canToggle)
        assertSame(groups, all.visible)
        val manual = GroupFilter(groups, true)
        assertTrue(manual.canToggle)
        assertEquals(listOf(root, other), manual.visible)
        assertEquals("auto → A", GroupRoutes(groups).summary(manual.visible.first()))
    }

    @Test fun emptyOrUniformSnapshotsNeverNeedAToggleOrLoseRows() {
        for (groups in listOf(emptyList(), listOf(root), listOf(auto),
            listOf(auto, Group("balance", "", "LoadBalance", false)), listOf(root, Group("next", "")))) {
            for (manualOnly in listOf(false, true)) {
                val filter = GroupFilter(groups, manualOnly)
                assertFalse(filter.canToggle)
                assertSame(groups, filter.visible)
            }
        }
    }

    @Test fun groupLabelSkipsUnicodePaddingButKeepsInternalSpacingAndFormatMarks() {
        val padding = " \t\n\u0085\u00A0\u1680\u2007\u2009\u2028\u202F\u205F\u3000" +
            "\uFEFF\u200B\u200C\u200D\u200E\u2060\u2066\u034F"
        val name = "东\u200B京  01"
        assertEquals(GroupLabel("🚀", name), groupLabel("${padding}🚀$padding$name$padding"))
        assertEquals(GroupLabel(null, name), groupLabel("$padding$name$padding"))
        assertEquals(GroupLabel(null, ""), groupLabel(padding))
        assertEquals(GroupLabel(null, ""), groupLabel(""))
    }

    @Test fun groupLabelMovesOnlyTheFirstCompleteEmojiEvenWithoutSeparators() {
        for (icon in listOf("🇯🇵", "⚡", "✈", "✈️", "👍🏽", "🏳️‍🌈", "👩🏽‍💻", "👨‍👩‍👧‍👦",
            "👩🏿‍❤️‍💋‍👨🏻", "🧑🏽‍🦽‍➡️", "\uD83E\uDEEB")) {
            assertEquals(GroupLabel(icon, "🇸🇬节点"), groupLabel("${icon}🇸🇬节点"))
            assertEquals(GroupLabel(icon, ""), groupLabel(" $icon\u200B"))
        }
        assertEquals(GroupLabel("🚀", "12"), groupLabel("🚀\u200D12"))
    }

    @Test fun groupLabelPreservesFlagTagsAtEitherEnd() {
        val england = "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F"
        assertEquals(GroupLabel(england, "UK"), groupLabel("$england UK"))
        assertEquals(GroupLabel(england, ""), groupLabel(england))
        assertEquals(GroupLabel("🇬🇧", england), groupLabel("🇬🇧 $england "))
        val incomplete = england.dropLast(2)
        assertEquals(GroupLabel(null, incomplete), groupLabel(incomplete))
        assertEquals(GroupLabel(null, "$incomplete UK"), groupLabel("$incomplete UK"))
    }

    @Test fun groupLabelRequiresKeycapMarkAfterAnAsciiBase() {
        for (base in "0123456789#*") {
            for (variation in listOf("", "\uFE0F")) {
                val prefix = "$base$variation"
                assertEquals(GroupLabel(null, "${prefix}01"), groupLabel("${prefix}01"))
                val keycap = "$prefix\u20E3"
                assertEquals(GroupLabel(keycap, "01"), groupLabel("${keycap}01"))
            }
        }
    }

    @Test fun groupLabelLeavesOrdinarySymbolsTextVariantsAndBrokenPrefixesInPlace() {
        for (name in listOf("代理 🚀", "𠀀节点", "★ 推荐", "→ 自动", "♞", "🂡", "☆\uFE0F", "A\u20E3",
            "✈\uFE0E 航线", "🇯 东京", "🏿 肤色", "\uD83D alone", "\uDE80")) {
            assertEquals(GroupLabel(null, name), groupLabel(name))
        }
    }
}
