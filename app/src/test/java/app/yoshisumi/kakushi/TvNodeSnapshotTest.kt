package app.yoshisumi.kakushi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvNodeSnapshotTest {
    private fun page(stamp: String?, total: Int, next: Int, vararg names: String) =
        JSONObject().put("total", total).put("next", next)
            .put("rows", JSONArray(names.map { JSONObject().put("name", it) }))
            .apply { if (stamp != null) put("membership", stamp) }

    private suspend fun initial() = requireNotNull(refreshTvNodeSnapshot(null) {
        if (it == 0) page("v1", 3, 2, "a", "a") else page("v1", 3, 3, "b")
    })

    @Test fun unchangedStampChecksOnlyFirstPageAndPreservesDistinctOrder() = runBlocking {
        val old = initial()
        assertEquals(listOf("a", "b"), old.names)
        val offsets = mutableListOf<Int>()
        assertSame(old, refreshTvNodeSnapshot(old) {
            offsets.add(it)
            page("v1", 3, 2, "a", "a")
        })
        assertEquals(listOf(0), offsets)
    }

    @Test fun sameSizeTailReplacementUsesProbeAsFirstPage() = runBlocking {
        val offsets = mutableListOf<Int>()
        val updated = refreshTvNodeSnapshot(initial()) {
            offsets.add(it)
            if (it == 0) page("v2", 3, 2, "a", "a") else page("v2", 3, 3, "c")
        }
        assertEquals(listOf(0, 2), offsets)
        assertEquals(listOf("a", "c"), updated?.names)
        assertEquals("v2", updated?.membership)
    }

    @Test fun unstampedSinglePageDetectsReorderAndEmptyGroup() = runBlocking {
        val old = refreshTvNodeSnapshot(null) { page(null, 2, 2, "a", "b") }
        assertSame(old, refreshTvNodeSnapshot(old) { page(null, 2, 2, "a", "b") })
        val reordered = refreshTvNodeSnapshot(old) { page(null, 2, 2, "b", "a") }
        assertEquals(listOf("b", "a"), reordered?.names)
        assertEquals(emptyList<String>(), refreshTvNodeSnapshot(reordered) { page(null, 0, 0) }?.names)
    }

    @Test fun restartDiscardsProbeAndUsesNewStamp() = runBlocking {
        val offsets = mutableListOf<Int>()
        val result = refreshTvNodeSnapshot(initial()) {
            offsets.add(it)
            when {
                offsets.size == 1 -> page("v2", 2, 1, "stale")
                it == 0 -> page("v3", 2, 1, "b")
                else -> page("v3", 2, 2, "a")
            }
        }
        assertEquals(listOf(0, 1, 0, 1), offsets)
        assertEquals(listOf("b", "a"), result?.names)
        assertEquals("v3", result?.membership)
    }

    @Test fun repeatedChurnOrOfflineNeverFallsBackToOldNames() = runBlocking {
        val old = initial()
        var reads = 0
        assertNull(refreshTvNodeSnapshot(old) { page("r${++reads}", 2, it + 1, "x") })
        assertEquals(4, reads)
        assertNull(refreshTvNodeSnapshot(old) {
            if (it == 0) page("v2", 2, 1, "x") else JSONObject().put("error", "offline")
        })
    }

    @Test fun failedRefreshRetainsReadingPositionButNeverEnablesAStaleSelection() = runBlocking {
        val old = initial()
        val empty = TvNodePage().refresh(null)
        assertNull(empty.display)
        assertTrue(empty.failed)
        val loaded = empty.refresh(old)
        assertTrue(loaded.canSelect(old))
        val failed = loaded.refresh(null)
        assertSame(old, failed.display)
        assertFalse(failed.canSelect(old))
        assertNull(failed.probe)
        val fresh = initial()
        val recovered = failed.refresh(fresh)
        assertFalse(recovered.failed)
        assertFalse(recovered.canSelect(old))
        assertTrue(recovered.canSelect(fresh))
        assertSame(fresh, recovered.probe)
    }

    @Test fun invalidProbeOrMissingNameFailsClosed() = runBlocking {
        val old = initial()
        assertNull(refreshTvNodeSnapshot(old) { page("v1", 3, 2, "a") })
        assertNull(refreshTvNodeSnapshot(old) { page("v1", 3, 1, "x") })
        assertNull(refreshTvNodeSnapshot(old) { page(null, 3, 1, "a") })
        assertNull(refreshTvNodeSnapshot(old) {
            page(null, 1, 1, "a").apply { getJSONArray("rows").getJSONObject(0).remove("name") }
        })
    }

    @Test fun cancellationDuringProbeStopsBeforeReuseOrNextPage() = runBlocking {
        val old = initial()
        for (stamp in listOf("v1", "v2")) {
            var published = false
            var reads = 0
            val job = async {
                refreshTvNodeSnapshot(old) {
                    reads++
                    cancel()
                    page(stamp, 3, 2, "a", "a")
                }
                published = true
            }
            try {
                job.await()
                fail("Expected cancellation")
            } catch (_: CancellationException) {
                assertFalse(published)
                assertEquals(1, reads)
            }
        }
    }
}
