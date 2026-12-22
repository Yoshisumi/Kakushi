package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class LauncherIconsTest {
    private val original = LauncherIcon.Original
    private val dynamic = LauncherIcon.Dynamic
    private val enabled = mutableSetOf(original)
    private val changes = mutableListOf<Pair<LauncherIcon, Boolean>>()

    private fun legacy(onWrite: (LauncherIcon, Boolean) -> Unit = { _, _ -> }) =
        IconSwitch(enabled::contains, change = { icon, on ->
            changes += icon to on
            onWrite(icon, on)
            if (on) enabled.add(icon) else enabled.remove(icon)
            assertTrue("must always have a launcher", enabled.isNotEmpty())
        }, atomic = null)

    @Test fun originalIsTheUpgradeEntryAndReadsDoNotPublishChanges() {
        assertEquals("MainActivity", original.alias)
        assertEquals(original, legacy().read())
        assertEquals(original, legacy().select(original))
        assertTrue(changes.isEmpty())
    }

    @Test fun legacyEnablesNewEntryFirstAndSurvivesRecreation() {
        assertEquals(dynamic, legacy().select(dynamic))
        assertEquals(dynamic, legacy().read())
        assertEquals(original, legacy().select(original))
        assertEquals(listOf(dynamic to true, original to false, original to true, dynamic to false), changes)
        assertEquals(setOf(original), enabled)
    }

    @Test fun legacyRollsBackRejectedSecondWrite() {
        val icons = legacy { icon, on -> if (icon == original && !on) throw SecurityException() }
        assertThrows(SecurityException::class.java) { icons.select(dynamic) }
        assertEquals(setOf(original), enabled)
        assertEquals(dynamic to false, changes.last())
    }

    @Test fun legacyRollsBackWhenFirstWriteSucceedsButItsReplyIsLost() {
        for (target in LauncherIcon.entries) {
            enabled.clear()
            enabled.add(target.other)
            val icons = legacy { icon, on ->
                if (icon == target && on) {
                    enabled.add(icon)
                    throw IllegalStateException()
                }
            }
            assertThrows(IllegalStateException::class.java) { icons.select(target) }
            assertEquals(setOf(target.other), enabled)
            assertEquals(target to false, changes.last())
        }
    }

    @Test fun legacyNeverDisablesAnEntryIfTheFirstWriteWasRejected() {
        val icons = legacy { _, _ -> throw SecurityException() }
        assertThrows(SecurityException::class.java) { icons.select(dynamic) }
        assertEquals(listOf(dynamic to true), changes)
        assertEquals(setOf(original), enabled)
    }

    @Test fun legacyNeverRollsBackSoleEntryWhenBinderReplyIsLost() {
        val icons = legacy { icon, on ->
            if (icon == original && !on) {
                enabled.remove(original)
                throw IllegalStateException()
            }
        }
        assertThrows(IllegalStateException::class.java) { icons.select(dynamic) }
        assertEquals(setOf(dynamic), enabled)
        assertEquals(dynamic, legacy().read())
    }

    @Test fun interruptedLegacyChangeRecoversOneDefaultIcon() {
        enabled.add(dynamic)
        assertEquals(original, legacy().read())
        assertEquals(setOf(original), enabled)
        enabled.clear()
        assertEquals(original, legacy().read())
        assertEquals(setOf(original), enabled)
    }

    @Test fun newerAndroidUsesExactlyOneBatchPerRealChange() {
        val batches = mutableListOf<LauncherIcon>()
        val icons = IconSwitch(enabled::contains, { _, _ -> fail("sequential write") }) { icon ->
            batches += icon
            enabled.clear()
            enabled.add(icon)
        }
        icons.select(dynamic)
        icons.select(dynamic)
        assertEquals(dynamic, icons.read())
        icons.select(original)
        assertEquals(listOf(dynamic, original), batches)
        assertEquals(setOf(original), enabled)
    }

    @Test fun upgradeAfterInterruptedLegacySwitchRepairsAliasesInOneBatch() {
        enabled.add(dynamic)
        val batches = mutableListOf<LauncherIcon>()
        val icons = IconSwitch(enabled::contains, { _, _ -> fail("sequential write") }) { target ->
            batches += target
            enabled.clear()
            enabled.add(target)
        }
        assertEquals(original, icons.read())
        assertEquals(original, icons.read())
        assertEquals(listOf(original), batches)
        assertEquals(setOf(original), enabled)
    }
}
