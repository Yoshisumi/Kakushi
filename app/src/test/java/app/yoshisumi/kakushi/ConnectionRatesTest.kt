package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRatesTest {
    private fun row(id: String, up: Long, down: Long, start: Long = 10) =
        JSONObject().put("id", id).put("start", start).put("up", up).put("down", down)

    private fun page(vararg rows: JSONObject) = JSONObject().put("rows", JSONArray().apply {
        rows.forEach { put(it) }
    })

    @Test fun concordWatchReportsByteRates() {
        val raw = JSONObject("""{"id":42,"host":"example.org","destinationPort":443,
            "network":"tcp","process":"Browser","rule":"MATCH","chains":["DIRECT"],
            "start":1700000000123,"upload":125,"download":200}""")
        val inspect = ConcordInspect(object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                assertEquals("connection.watch", method)
                return JSONObject().put("snapshot", JSONObject().put("connections", JSONArray().put(raw)))
            }
        })
        fun concord() = JSONObject(inspect.query("inspectConnections", JSONObject()).toString())
        val rates = ConnectionRates()
        assertTrue(rates.sample(concord(), 100).isEmpty())
        raw.put("upload", 375).put("download", 1200)
        val expected = ConnectionRate(100, 400)
        assertEquals(expected, rates.sample(concord(), 2600)["42"])
    }

    @Test fun reorderReuseAndDisappearanceOnlyCompareConsecutiveMatchingRows() {
        val rates = ConnectionRates()
        rates.sample(page(row("1", 10, 20), row("2", 30, 40)), 0)
        val reordered = page(row("2", 50, 40), row("1", 100, 100, start = 11), row("3", 10, 20))
        assertEquals(mapOf("2" to ConnectionRate(10, 0)), rates.sample(reordered, 2000))
        assertEquals(mapOf("1" to ConnectionRate(0, 0)),
            rates.sample(page(row("1", 100, 100, start = 11)), 4000))
        assertTrue(rates.sample(page(row("2", 60, 50)), 6000).isEmpty())
        rates.sample(page(), 8000)
        assertTrue(rates.sample(reordered, 10000).isEmpty())
    }

    @Test fun independentWindowsAndFreshPageOrResumeNeverShareHistory() {
        val a = ConnectionRates()
        val b = ConnectionRates()
        a.sample(page(row("7", 1, 2)), 1000)
        b.sample(page(row("7", 3, 5)), 2000)
        val current = page(row("7", 7, 8))
        assertTrue(ConnectionRates().sample(current, 3000).isEmpty())
        assertEquals(ConnectionRate(3, 3), a.sample(current, 3000)["7"])
        assertEquals(ConnectionRate(4, 3), b.sample(current, 3000)["7"])
    }

    @Test fun errorsAndInvalidClocksCannotProduceSpikes() {
        val rates = ConnectionRates()
        val first = page(row("1", 1, 2))
        rates.sample(first, 2000)
        assertTrue(rates.sample(first, 2000).isEmpty())
        assertTrue(rates.sample(first, 1000).isEmpty())
        assertTrue(rates.sample(first, Long.MIN_VALUE).isEmpty())
        assertTrue(rates.sample(first, 3000).isEmpty())
        assertTrue(rates.sample(page(row("1", 3, 4)).put("error", "timeout"), 5000).isEmpty())
        assertTrue(rates.sample(first, 7000).isEmpty())
        assertEquals(ConnectionRate(0, 0), rates.sample(first, 9000)["1"])
    }

    @Test fun resetAndInvalidCountersAreIsolatedByDirection() {
        val rates = ConnectionRates()
        rates.sample(page(row("1", 100, 0)), 0)
        assertEquals(ConnectionRate(null, 5), rates.sample(page(row("1", 0, 10)), 2000)["1"])
        assertEquals(ConnectionRate(8, null), rates.sample(page(row("1", 16, Long.MIN_VALUE)), 4000)["1"])
        assertEquals(ConnectionRate(0, null), rates.sample(page(row("1", 16, 100)), 6000)["1"])
        assertEquals(ConnectionRate(null, 1), rates.sample(page(row("1", -1, 102)), 8000)["1"])
        assertEquals(ConnectionRate(null, 1), rates.sample(page(row("1", 80, 104)), 10000)["1"])
        for (unsafe in listOf(JSONObject.NULL, "12", 1.5, Long.MAX_VALUE.toDouble())) {
            assertEquals(null, JSONObject().put("up", unsafe).connectionNumber("up"))
        }
    }

    @Test fun exactLongArithmeticAndSaturation() {
        val rates = ConnectionRates()
        val max = Long.MAX_VALUE
        rates.sample(page(row("1", 0, max - 7)), 0)
        assertEquals(ConnectionRate(max / 2, 3), rates.sample(page(row("1", max, max)), 2000)["1"])
        rates.sample(page(row("1", 0, 0)), 4000)
        assertEquals(ConnectionRate(max, 1000), rates.sample(page(row("1", max, 1)), 4001)["1"])
    }
}
