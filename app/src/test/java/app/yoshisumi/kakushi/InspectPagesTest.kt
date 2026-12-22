package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InspectPagesTest {
    private fun page(stamp: String, start: Int, count: Int, vararg names: String) =
        JSONObject().put("total", count).put("membership", stamp).put("next", start + names.size)
            .put("rows", JSONArray(names.map { JSONObject().put("name", it) }))

    @Test fun equalSizeSwapRestartsAtZeroAndDiscardsOldPrefix() = runBlocking {
        val offsets = mutableListOf<Int>()
        val result = inspectPages(true) { offset ->
            offsets.add(offset)
            when {
                offsets.size == 1 -> page("v1", 0, 3, "a", "b")
                offset == 0 -> page("v2", 0, 3, "new", "a")
                else -> page("v2", 2, 3, "b")
            }
        }
        assertEquals(listOf(0, 2, 0, 2), offsets)
        assertEquals(listOf("new", "a", "b"), result?.map { it.getString("name") })
    }

    @Test fun changingOrBrokenSnapshotsNeverBecomeCompleteLists() = runBlocking {
        var reads = 0
        assertNull(inspectPages(true) { page((++reads).toString(), it, 2, "a") })
        assertEquals(4, reads)
        assertNull(inspectPages(false) { page("", 0, 2) })
        assertNull(inspectPages(true) { page("", 0, 2, "a") })
        assertNull(inspectPages(true) { page("v1", 0, 1, "a").put("next", 2) })
        assertEquals(emptyList<JSONObject>(), inspectPages(true) { page("", 0, 0) })
    }

    @Test fun unstampedGroupsRemainValidButLosingAStampFailsAfterOneRetry() = runBlocking {
        fun unstamped(offset: Int) = page("", offset, 2, "g$offset").apply { remove("membership") }
        val rows = inspectPages(false) { unstamped(it) }
        assertEquals(listOf("g0", "g1"), rows?.map { it.getString("name") })
        val offsets = mutableListOf<Int>()
        assertNull(inspectPages(false) { offset ->
            offsets.add(offset)
            if (offset == 0) page("v1", 0, 2, "g0") else unstamped(offset)
        })
        assertEquals(listOf(0, 1, 0, 1), offsets)
    }

    @Test fun onlyMembershipFailuresAreRetried() = runBlocking {
        var requests = 0
        assertNull(inspectPages(true) { requests++; JSONObject().put("error", "offline") })
        assertEquals(1, requests)
        val result = inspectPages(true) {
            if (++requests == 2) JSONObject().put("error", "membership") else page("", 0, 1, "ok")
        }
        assertEquals(3, requests)
        assertEquals("ok", result?.single()?.getString("name"))
    }
}
