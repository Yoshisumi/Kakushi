package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionSortTest {
    private val connections = JSONArray()
    private val inspect = ConcordInspect(object : ConcordRpc {
        override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            assertEquals("connection.watch", method)
            return JSONObject().put("snapshot", JSONObject().put("connections", connections))
        }
    })

    private fun add(id: Int, start: Int, up: Long, down: Long, process: String = "Browser") {
        connections.put(JSONObject().put("id", id).put("start", start).put("upload", up)
            .put("download", down).put("process", process).put("destinationPort", 443))
    }

    private fun query(sort: String? = null, offset: Int = 0) = inspect.query("inspectConnections",
        JSONObject().put("q", "browser 443").put("sort", sort).put("offset", offset))

    @Test fun exactUnsignedTotalsThenNewestThenLexicalId() {
        add(2, 10, 4, 6)
        add(10, 10, 10, 0)
        add(3, 11, 0, 10)
        add(4, 2, Long.MAX_VALUE, 1)
        add(5, 1, 2, Long.MAX_VALUE)
        add(6, 12, Long.MAX_VALUE, 0)
        fun ids(sort: String?) = query(sort).inspectRows().map { it.getString("id") }
        val recent = listOf("6", "3", "10", "2", "4", "5")
        assertEquals(recent, ids(null))
        assertEquals(recent, ids("unknown"))
        assertEquals(listOf("5", "4", "6", "3", "10", "2"), ids("traffic"))
    }

    @Test fun sortAllMatchesBeforePagingAndRefreshCounters() {
        add(0, 999, Long.MAX_VALUE, Long.MAX_VALUE, "other")
        for (id in 1..257) add(id, 258 - id, 0, id.toLong())
        val first = query("traffic")
        assertEquals(257, first.getInt("total"))
        assertEquals(256, first.getInt("next"))
        assertEquals("257", first.inspectRows().first().getString("id"))
        val last = query("traffic", first.getInt("next")).inspectRows().single()
        assertEquals("1", last.getString("id"))
        connections.getJSONObject(1).put("upload", 300L)
        assertEquals("1", query("traffic").inspectRows().first().getString("id"))
        assertEquals(0L, last.getLong("up"))
    }

    @Test fun stableSlotsAcrossWindowsAndClosesWithLiveRanksAndBytes() {
        for (id in 1..515) add(id, id, id.toLong(), 0)
        add(516, 516, 516, 0, "other")
        val first = query("traffic")
        val request = JSONObject().put("q", "browser 443").put("sort", "traffic")
            .put("offset", first.getInt("next")).put("snapshot", first.getString("snapshot"))
        fun read() = inspect.query("inspectConnections", request)
        connections.getJSONObject(0).put("upload", 999)
        connections.getJSONObject(515).put("process", "Browser")
        connections.remove(514) // first page
        connections.remove(257) // second page
        add(517, 517, 1000, 0)
        val other = query("traffic")
        assertEquals("517", other.inspectRows().first().getString("id"))
        val second = read()
        assertEquals(513, second.getInt("total"))
        assertEquals(255, second.getInt("from"))
        assertEquals(511, second.getInt("next"))
        assertEquals(513, second.getInt("cursor"))
        assertEquals((259 downTo 3).filter { it != 258 }, second.inspectRows().map { it.getInt("id") })
        request.put("offset", second.getInt("cursor"))
        connections.remove(250)
        val third = read().inspectRows()
        assertEquals(listOf("2", "1"), third.map { it.getString("id") })
        assertEquals(999L, third.last().getLong("up"))
        request.put("q", "other")
        assertEquals("snapshot", read().getString("error"))
        request.put("q", "browser 443").put("sort", "recent")
        assertEquals("snapshot", read().getString("error"))
        request.put("sort", "traffic").put("refresh", true)
        assertEquals("517", read().inspectRows().first().getString("id"))
        request.remove("refresh")
        connections.remove(1)
        connections.remove(0)
        assertEquals(0, read().inspectRows().size)
    }

    @Test fun previousSkipsClosedIntervalsAndNeverBorrowsFromFollowingPage() {
        for (id in 0..513) add(id, -id, 0, 0)
        val token = query().getString("snapshot")
        fun read(offset: Int, before: Int? = null) = inspect.query("inspectConnections",
            JSONObject().put("q", "browser 443").put("snapshot", token)
                .put("offset", offset).put("before", before))
        val history = listOf(0, 256, 512)
        repeat(255) { connections.remove(257) }
        val third = read(512)
        assertEquals(listOf(0, 256), connectionPrevious(history, third.getInt("prior")))
        val second = read(256, 512)
        assertEquals(256, second.inspectRows().single().getInt("id"))
        assertEquals(259, second.getInt("total"))
        assertEquals(listOf(512, 513), read(second.getInt("cursor")).inspectRows().map { it.getInt("id") })
        connections.remove(256)
        assertEquals(0, read(256, 512).inspectRows().size)
        assertEquals(listOf(0), connectionPrevious(history, read(512).getInt("prior")))
        assertEquals(listOf(0, 256), connectionPrevious(listOf(0, 256, 512, 768), 380))
        repeat(256) { connections.remove(0) }
        assertEquals(listOf(0), connectionPrevious(history, read(512).getInt("prior")))
        assertEquals(listOf(512, 513), query().inspectRows().map { it.getInt("id") })
        connections.remove(1)
        connections.remove(0)
        assertEquals(0, read(512).getInt("total"))
        assertEquals(-1, read(512).getInt("prior"))
    }

    @Test fun ordersAreBoundedAndExpireAfterIdleTime() {
        var clock = 0L
        val orders = ConnectionOrders { clock }
        fun save() = orders.save("", false, longArrayOf(1))!!
        val oldest = save()
        val next = save()
        repeat(6) { save() }
        assertEquals(1L, orders.read(oldest, "", false)!!.single())
        save()
        assertNull(orders.read(next, "", false))
        val atLimit = orders.save("", false, LongArray(65_536))!!
        assertEquals(65_536, orders.read(atLimit, "", false)!!.size)
        assertNull(orders.save("", false, LongArray(ConnectionOrders.LIMIT + 1)))
        clock += 60_000_000_000L
        assertNull(orders.read(oldest, "", false))
    }
}
