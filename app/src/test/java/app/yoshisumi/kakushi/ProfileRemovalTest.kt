package app.yoshisumi.kakushi

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileRemovalTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }
    private val root get() = File(temp.root, "profiles")
    private val journal get() = File(root, ".transaction")
    private val active get() = store.list().single { it.active }

    private fun install(name: String): ProfileInfo {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, name) }
        return active
    }

    private fun participants(id: String) = listOf(
        File(root, "$id.properties"), File(root, "$id.previous"), File(root, "$id.previous.plan"),
        File(temp.root, "concord/$id"), File(root, id),
    )

    @Test fun rollbackInterruptedRemovalAtEveryMoveRestoresSelectionHistoryAndCache() {
        val other = install("Other")
        store.stage("mode: global".byteInputStream(), true) {
            store.install(it, "Combined", composite = """{"sources":["${other.id}"]}""")
        }
        store.write(active, CONFIG, "mode: direct".byteInputStream(), false)
        val original = active
        val files = participants(original.id)
        check(files[3].mkdirs())
        File(files[3], "cache").writeText("saved")
        val selected = File(root, "active")
        for (moved in 0..files.size) {
            check(journal.mkdir())
            File(journal, "selection").writeText(original.id)
            File(journal, "ready").writeText("remove\n${original.id}\n${other.id}")
            selected.writeText(other.id)
            for (i in 0 until moved) check(files[i].renameTo(File(journal, "removed-$i")))
            assertTrue(store.hasActiveConfig())
            assertEquals(original, active)
            assertEquals("mode: direct", store.read(original, CONFIG))
            assertEquals("mode: global", files[1].readText())
            assertTrue(files[2].readText().contains(other.id))
            assertEquals("saved", File(files[3], "cache").readText())
            assertFalse(journal.exists())
        }
        store.delete(original)
        assertEquals(other, active)
        assertTrue(files.none(File::exists))
        assertFalse(journal.exists())
    }

    @Test fun committedRemovalIsNotResurrectedDuringCleanup() {
        val other = install("Other")
        val removed = install("Removed")
        check(journal.mkdir())
        File(root, "active").writeText(other.id)
        participants(removed.id).forEachIndexed { i, file ->
            if (file.exists()) check(file.renameTo(File(journal, "removed-$i")))
        }
        assertEquals(listOf(other), store.list())
        assertFalse(journal.exists())
    }

    @Test fun automationRecoversTheOnlyProfileAfterInterruptedRemoval() {
        val original = install("Only")
        check(journal.mkdir())
        File(journal, "selection").writeText(original.id)
        File(journal, "ready").writeText("remove\n${original.id}\nlegacy")
        File(root, "active").writeText("legacy")
        participants(original.id).forEachIndexed { i, file ->
            if (file.exists()) check(file.renameTo(File(journal, "removed-$i")))
        }
        assertTrue(store.hasActiveConfig())
        assertFalse(journal.exists())
        assertEquals(original, active)
        store.delete(original)
        assertFalse(store.hasActiveConfig())
    }

    @Test fun anInterruptedRemovalAlsoRestoresALegacyOnlyInstallation() {
        val cold = store
        val legacy = temp.newFolder("mihomo")
        File(legacy, CONFIG).writeText("mode: rule")
        check(journal.mkdir())
        File(journal, "selection").writeText("legacy")
        File(journal, "ready").writeText("remove\nlegacy\nlegacy")
        check(legacy.renameTo(File(journal, "removed-4")))
        assertTrue(cold.hasActiveConfig())
        assertEquals("mode: rule", store.read(active, CONFIG))
    }

    @Test fun recoveryCannotOverwriteAnExistingProfileOrFollowLinks() {
        val other = install("Other")
        val chosen = install("Selected")
        val from = File(root, chosen.id)
        check(journal.mkdir())
        File(journal, "ready").writeText("remove\n${other.id}\n-")
        val moved = File(journal, "removed-4")
        check(moved.mkdir())
        assertThrows(IllegalStateException::class.java) { store.list() }
        check(moved.delete())
        Files.createSymbolicLink(moved.toPath(), from.toPath())
        assertThrows(IllegalStateException::class.java) { store.list() }
        assertEquals("mode: rule", File(from, CONFIG).readText())
        assertTrue(File(root, other.id).isDirectory)
    }

    @Test fun legacyAndInactiveRemovalDoNotConfuseTheActiveId() {
        val legacy = temp.newFolder("mihomo")
        File(legacy, CONFIG).writeText("mode: global")
        val other = install("Other")
        val selected = install("Selected")
        store.delete(store.list().single { it.id == other.id })
        assertEquals(selected, active)
        store.delete(selected)
        assertEquals("legacy", active.id)
        val cache = temp.newFolder("concord", "mihomo")
        File(cache, "cache").writeText("cached")
        store.delete(active)
        assertFalse(cache.exists())
        assertFalse(legacy.exists())
        assertTrue(store.list().isEmpty())
        assertFalse(journal.exists())
    }
}
