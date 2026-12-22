package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UsageCollectorTest {
    private class Source : UsageSource {
        var takes = 0
        var acknowledgements = 0
        var stopped = 0
        var failedStop = false
        var id: Long? = null
        var entries = JSONArray()

        override fun takeUsage(): JSONObject {
            takes++
            return JSONObject().put("entries", entries).put("id", id)
        }
        override fun acknowledgeUsage(id: Long) {
            assertEquals(this.id, id)
            if (++acknowledgements == 1) throw CoreFailure("timeout")
        }
        override fun stopUsage() {
            stopped++
            if (failedStop) throw CoreFailure("offline")
        }
    }

    private fun request(action: String) = JSONObject().put("action", action).put("group", "app")
    private fun row(i: Int) = JSONObject().put("app", "app.yoshisumi.test$i").put("up", 1).put("down", 2)

    @Test fun onlyExplicitStartSamplesAndPaginationDoesNotCollectAgain() {
        val source = Source()
        val collector = UsageCollector(source) { error("unexpected shutdown") }
        collector.sample()
        assertFalse(collector.query(request("query")).getBoolean("enabled"))
        assertThrows(CoreFailure::class.java) { collector.query(request("typo")) }
        assertEquals(0, source.takes)
        collector.query(request("start"))
        collector.query(request("start"))
        assertEquals(1, source.takes)
        repeat(120) { source.entries.put(row(it)) }
        val first = collector.query(request("query"))
        assertEquals(120, first.getInt("total"))
        val next = collector.query(request("query").put("offset", first.getInt("next"))
            .put("generation", first.getLong("generation")))
        assertEquals(120, next.getInt("next"))
        assertEquals(2, source.takes)
        assertFalse(collector.query(request("stop")).getBoolean("enabled"))
        collector.sample()
        assertEquals(2, source.takes)
        assertEquals(1, source.stopped)
    }

    @Test fun lostAckReplaysWithoutAddingBytesTwice() {
        val source = Source()
        val collector = UsageCollector(source) { error("unexpected shutdown") }
        collector.query(request("start"))
        source.id = 42
        source.entries.put(row(1))
        assertThrows(CoreFailure::class.java) { collector.sample() }
        val row = collector.query(request("query")).inspectRows().single()
        assertEquals(1, row.getLong("up"))
        assertEquals(2, row.getLong("down"))
        assertEquals(2, source.acknowledgements)
    }

    @Test fun failedNativeStopDropsRankingAndRequestsProcessShutdown() {
        val source = Source()
        var failures = 0
        val collector = UsageCollector(source) { failures++ }
        collector.query(request("start"))
        source.failedStop = true
        assertThrows(CoreFailure::class.java) { collector.stop() }
        assertFalse(collector.query(request("query")).getBoolean("enabled"))
        assertEquals(1, failures)
    }

    @Test fun recordingDoesNotOverrideDisabledProcessLookup() {
        for (initial in listOf("off", "always", "strict")) {
            var mode = initial
            val recording = ConcordUsage(object : ConcordRpc {
                override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                    if (method == "config.patch") mode = params.getString("findProcessMode")
                    return JSONObject().put("findProcessMode", mode)
                }
            })
            recording.beginUsage()
            assertEquals(if (initial == "off") "off" else "always", mode)
            recording.stopUsage()
            assertEquals(initial, mode)
        }
    }
}
