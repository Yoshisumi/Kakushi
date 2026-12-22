package app.yoshisumi.kakushi

import org.json.JSONObject
import java.math.BigInteger

internal data class ConnectionRate(val up: Long?, val down: Long?)

// One instance per resumed page. Keep only opaque IDs and counters, never the JSON rows.
internal class ConnectionRates {
    private class Sample(val start: Long, val up: Long?, val down: Long?)

    private var previous = emptyMap<String, Sample>()
    private var lastMs = 0L

    fun sample(page: JSONObject, nowMs: Long): Map<String, ConnectionRate> {
        val rows = page.optJSONArray("rows")
        if (page.has("error") || rows == null || nowMs < 0) {
            previous = emptyMap()
            return emptyMap()
        }
        val elapsed = nowMs - lastMs
        val next = HashMap<String, Sample>(rows.length())
        val rates = HashMap<String, ConnectionRate>(rows.length())
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = row.opt("id") as? String ?: continue
            if (id.isEmpty()) continue
            val start = row.connectionNumber("start") ?: continue
            val current = Sample(start, row.connectionNumber("up"), row.connectionNumber("down"))
            next[id] = current
            val old = previous[id] ?: continue
            if (elapsed <= 0 || old.start != start) continue
            rates[id] = ConnectionRate(perSecond(old.up, current.up, elapsed),
                perSecond(old.down, current.down, elapsed))
        }
        previous = next
        lastMs = nowMs
        return rates
    }

    private fun perSecond(old: Long?, current: Long?, elapsed: Long): Long? {
        if (old == null || current == null || current < old) return null
        val delta = current - old
        if (delta <= Long.MAX_VALUE / 1000) return delta * 1000 / elapsed
        return BigInteger.valueOf(delta).multiply(BigInteger.valueOf(1000))
            .divide(BigInteger.valueOf(elapsed)).min(BigInteger.valueOf(Long.MAX_VALUE)).toLong()
    }
}

// optLong can silently round oversized JSON numbers or coerce strings.
internal fun JSONObject.connectionNumber(key: String): Long? {
    val value = opt(key) as? Number ?: return null
    if (value !is Int && value !is Long) return null
    return value.toLong().takeIf { it >= 0 }
}
