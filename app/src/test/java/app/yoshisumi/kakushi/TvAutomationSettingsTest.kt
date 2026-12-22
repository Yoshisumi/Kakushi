package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvAutomationSettingsTest {
    private val vpn = NetworkSettings()
    private val before = WifiPolicy(enabled = true, ssids = listOf("home"))
    private val next = before.copy(logging = true)

    @Test fun modeChangeDoesNotReadOrOverwriteTheOtherWifiList() {
        for (routing in listOf(vpn.copy(routeSystemTraffic = false), vpn.copy(captureMode = CaptureMode.TPROXY))) {
            assertFalse(tvCommitWifi(true, routing, before, next, { error("wrong mode") }, { error("write") }))
        }
        assertFalse(tvCommitWifi(false, vpn, before, next, { error("wrong mode") }, { error("write") }))
    }

    @Test fun wifiCommitChecksOriginalAndEntryValidity() {
        var stored = before
        fun commit(value: WifiPolicy) = tvCommitWifi(true, vpn, before, value, { stored }, { stored = it })
        assertFalse(commit(before.copy(ssids = listOf(" "))))
        assertFalse(commit(before.copy(bssids = listOf("02:00:00:00:00:00"))))
        assertFalse(commit(before.copy(ssids = List(WIFI_LIST_LIMIT + 1) { "home" })))
        assertTrue(commit(next))
        assertFalse(commit(before.copy(enabled = false)))
        assertEquals(next, stored)
    }

    @Test fun resetIsLimitedToStillDamagedPolicy() {
        val reset = WifiPolicy()
        var result: WifiPolicy? = null
        val damaged = { throw InvalidWifiPolicy() }
        assertFalse(tvCommitWifi(true, vpn, null, reset, { before }, { result = it }))
        assertFalse(tvCommitWifi(true, vpn, null, next, damaged, { result = it }))
        assertFalse(tvCommitWifi(true, vpn, before, next, damaged, { result = it }))
        assertNull(result)
        assertTrue(tvCommitWifi(true, vpn, null, reset, damaged, { result = it }))
        assertEquals(reset, result)
    }

    @Test fun emptyAllowlistWarningFollowsActiveMatching() {
        val empty = WifiPolicy(enabled = true, allowList = true)
        assertTrue(empty.tvEmptyAllow)
        assertFalse(empty.copy(connected = false).tvEmptyAllow)
        assertFalse(empty.copy(enabled = false).tvEmptyAllow)
        assertFalse(empty.copy(match = false).tvEmptyAllow)
        assertFalse(empty.copy(allowList = false).tvEmptyAllow)
        assertFalse(empty.copy(ssids = listOf("home")).tvEmptyAllow)
        assertFalse(empty.copy(bssids = listOf("12:34:56:78:90:ab")).tvEmptyAllow)
    }

    @Test fun historyUsesLocalHoursAndCalendarPeriodsEvenAfterRecordingStops() {
        val history = UsageHistory(recording = false, hours = mapOf(
            2024022923 to UsageBytes(10, 11), 2024030100 to UsageBytes(2, 3), 2024030401 to UsageBytes(4, 7)))
        val yesterday = history.tvRange(20240301, UsagePeriod.DAY, 1)!!
        assertEquals(24, yesterday.bars.size)
        assertEquals(UsageBytes(10, 11), yesterday.bars[23])
        assertEquals(UsageBytes(12, 14), history.tvRange(20240304, UsagePeriod.WEEK, 1)!!.total)
        assertEquals(UsageBytes(6, 10), history.tvRange(20240304, UsagePeriod.MONTH, 0)!!.total)
        assertEquals(29, history.tvRange(20240304, UsagePeriod.MONTH, 1)!!.bars.size)
        assertEquals(UsageBytes(), history.tvRange(20240304, UsagePeriod.DAY, 1)!!.total)
    }

    @Test fun overflowingHistoryCanStillBeCleared() {
        val history = UsageHistory(hours = mapOf(
            2024030100 to UsageBytes(Long.MAX_VALUE, 0), 2024030101 to UsageBytes(1, 0)))
        for (period in UsagePeriod.entries) assertNull(history.tvRange(20240301, period, 0))
    }

    @Test fun rankingQueryNeverEnablesRecordingAndReadsEveryPageOfOneSnapshot() = runBlocking {
        val ledger = SessionUsage()
        assertFalse(tvReadRanking("node") { ledger.query(it) }!!.enabled)
        ledger.start()
        val entries = JSONArray()
        repeat(217) { entries.put(JSONObject().put("node", "edge $it").put("up", it).put("down", 1)) }
        ledger.add(entries)
        val result = tvReadRanking("node") {
            assertEquals("query", it.getString("action"))
            assertEquals("node", it.getString("group"))
            ledger.query(it)
        }!!
        assertTrue(result.enabled)
        assertEquals((1..217).toList(), result.rows.map { it.getInt("rank") })
        assertEquals("edge 216", result.rows.first().getString("name"))
    }

    @Test fun staleMissingOrMalformedPagesDoNotProduceAPartialRanking() = runBlocking {
        fun page(rank: Int, generation: Int = 1) = JSONObject().put("enabled", true)
            .put("generation", generation).put("total", 2).put("next", rank)
            .put("rows", JSONArray().put(JSONObject().put("rank", rank)))
        for (bad in listOf(page(2, 2), page(2).put("next", 1), page(2).put("rows", JSONArray().put(123)),
            page(1).put("next", 2), JSONObject().put("error", "stale"))) {
            assertNull(tvReadRanking("app") { if (it.has("offset")) bad else page(1) })
        }
        val cleared = tvReadRanking("app") { if (it.has("offset")) JSONObject().put("enabled", false) else page(1) }
        assertFalse(cleared!!.enabled)
        assertTrue(cleared.rows.isEmpty())
    }
}
