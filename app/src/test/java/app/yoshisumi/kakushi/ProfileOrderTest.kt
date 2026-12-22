package app.yoshisumi.kakushi

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileOrderTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }
    private val order get() = store.displayOrder
    private val file get() = File(temp.root, "profiles/display-order")
    private fun ids() = order.load().rows.map { it.id }
    private fun install(label: String): ProfileInfo {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, label, "https://source.invalid/") }
        return store.list().single { it.active }
    }

    @Test fun customOrderOnlyAffectsPresentationAndSurvivesSelectionAndRenames() {
        val a = install("A")
        val b = install("B")
        val c = install("C")
        assertEquals(listOf(c.id, a.id, b.id), ids())
        assertFalse(file.exists())
        val manual = listOf(a.id, c.id, b.id)
        order.save(null, manual)
        assertTrue(order.load().custom)
        val stamp = order.load().stamp
        assertNotNull(stamp)
        assertEquals(manual, ids())
        assertEquals(c.id, store.list().first().id)
        store.select(b)
        store.edit(a, "Z", 0)
        assertEquals(manual, ids())
        assertEquals("Z", order.load().rows.first().name)
        assertEquals(b.id, order.load().rows.single { it.active }.id)
        assertFalse(file.readText().contains("source"))
        order.save(stamp, null)
        assertFalse(order.load().custom)
        assertEquals(listOf(b.id, c.id, a.id), ids())
        assertFalse(file.readText().contains(a.id))
        assertFalse(file.readText().contains(b.id))
        assertFalse(file.readText().contains(c.id))
    }

    @Test fun separateWindowsNeverOverwriteANewerOrder() {
        val a = install("Same")
        val b = install("Same")
        val first = order
        val second = order
        val initial = second.load()
        first.save(null, listOf(a.id, b.id))
        assertThrows(ProfileConflict::class.java) { second.save(initial.stamp, listOf(b.id, a.id)) }
        val after = second.load()
        first.save(after.stamp, listOf(b.id, a.id))
        assertThrows(ProfileConflict::class.java) { second.save(after.stamp, null) }
        assertEquals(listOf(b.id, a.id), ids())
    }

    @Test fun aResetInvalidatesDraftsOpenedBeforeTheFirstManualSort() {
        val a = install("A")
        val b = install("B")
        val draft = order.load()
        order.save(draft.stamp, listOf(a.id, b.id))
        order.save(order.load().stamp, null)
        assertThrows(ProfileConflict::class.java) { order.save(draft.stamp, listOf(a.id, b.id)) }
        assertEquals(listOf(b.id, a.id), ids())
        store.select(a)
        assertEquals(listOf(a.id, b.id), ids())
    }

    @Test fun reconciliationFailureDoesNotHideProfilesButExplicitWriteFails() {
        val a = install("A")
        val b = install("B")
        order.save(null, listOf(a.id, b.id))
        val stamp = order.load().stamp
        val c = install("C")
        // Simulate an unavailable temporary-file directory without relying
        // on filesystem permissions or exhausting the host volume.
        val unwritable = object : File(file.path) {
            override fun getParentFile(): File = File(path)
        }
        val offline = ProfileOrder(store, unwritable)
        assertEquals(listOf(a.id, b.id, c.id), offline.load().rows.map { it.id })
        assertThrows(java.io.IOException::class.java) { offline.save(stamp, null) }
        assertEquals(stamp, order.load().stamp)
    }

    @Test fun interveningImportsAppendAndDeletionsCannotBeReintroduced() {
        val a = install("Same")
        val b = install("Same")
        val c = install("Same")
        order.save(null, listOf(b.id, c.id, a.id))
        val initial = order.load()
        store.delete(store.list().single { it.id == b.id })
        val d = install("Same")
        assertEquals(listOf(c.id, a.id, d.id), ids())
        assertFalse(file.readText().contains(b.id))
        assertTrue(file.readText().contains(d.id))
        order.save(initial.stamp, listOf(a.id, b.id, c.id, a.id, "missing"))
        assertEquals(listOf(a.id, c.id, d.id), ids())
        store.select(c)
        assertEquals(listOf(a.id, c.id, d.id), ids())
    }

    @Test fun orderDoesNotInvalidateProfilesOrRequireDisconnecting() {
        val a = install("A")
        val b = install("B")
        val original = store.list()
        store.beginSession()
        val version = ProfileStore.changes.value
        order.save(null, listOf(a.id, b.id))
        assertEquals(version, ProfileStore.changes.value)
        assertEquals(original, store.list())
        assertEquals(listOf(a.id, b.id), ids())
    }

    @Test fun badOrderCannotHideProfilesOrFollowLinks() {
        val a = install("A")
        file.writeText("malformed\nmissing\n${a.id}")
        assertEquals(listOf(a), order.load().rows)
        check(file.delete())
        val other = temp.newFile().apply { writeText("keep") }
        Files.createSymbolicLink(file.toPath(), other.toPath())
        assertEquals(listOf(a), order.load().rows)
        assertThrows(IllegalStateException::class.java) { order.save(null, listOf(a.id)) }
        assertEquals("keep", other.readText())
    }

    @Test fun dragAndButtonsHaveIdenticalFinalIndices() {
        val ids = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "d", "a"), moveProfile(ids, "a", 3))
        assertEquals(listOf("a", "d", "b", "c"), moveProfile(ids, "d", 1))
        assertSame(ids, moveProfile(ids, "a", -1))
        assertSame(ids, moveProfile(ids, "a", 0))
        assertSame(ids, moveProfile(ids, "gone", 1))
        assertSame(ids, moveProfile(ids, "d", 4))
    }

    @Test fun fastReleaseCrossesOnlyActualVisibleMidpointsInEitherDirection() {
        val centers = listOf(-18f, 60f, 180f, 243f, 312f)
        val ids = listOf("a", "b", "c", "d", "e")
        fun drop(start: String, end: Float): List<String> {
            val target = profileDropTarget(ids, start, end) { centers[ids.indexOf(it)] }
            return if (target == null) ids else moveProfile(ids, start, ids.indexOf(target))
        }
        assertSame(ids, drop("b", 179f))
        assertSame(ids, drop("c", 61f))
        assertEquals(listOf("a", "c", "d", "b", "e"), drop("b", 243f))
        assertEquals(listOf("a", "e", "b", "c", "d"), drop("e", 60f))
        assertEquals(listOf("e", "a", "b", "c", "d"), drop("e", -250f))
        assertEquals(listOf("a", "c", "d", "e", "b"), drop("b", 600f))
    }

    @Test fun readFailureFallsBackToDefaultWithoutLosingProtectionOnSave() {
        val a = install("A")
        val b = install("B")
        order.save(null, listOf(a.id, b.id))
        val unreadable = object : File(file.path) {
            override fun getCanonicalFile(): File = throw java.io.IOException()
        }
        val offline = ProfileOrder(store, unreadable)
        assertEquals(listOf(b.id, a.id), offline.load().rows.map { it.id })
        assertThrows(java.io.IOException::class.java) { offline.save(null, listOf(b.id, a.id)) }
        assertEquals(listOf(a.id, b.id), ids())
    }
}
