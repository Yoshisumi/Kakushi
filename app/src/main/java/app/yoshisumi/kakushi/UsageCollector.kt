package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject

internal const val SESSION_USAGE = "inspectSessionUsage"

internal interface UsageSource {
    fun beginUsage() {}
    fun takeUsage(): JSONObject
    fun acknowledgeUsage(id: Long) {}
    fun stopUsage()
}

internal class ConcordUsage(private val rpc: ConcordRpc) : UsageSource {
    private var restoreStrict = false

    override fun beginUsage() {
        // Strict normally resolves only on demand for rules. Resolve new
        // connections while ranking is on, but never override explicit "off".
        if (rpc.call("config.general").getString("findProcessMode") == "strict") {
            restoreStrict = true
            rpc.call("config.patch", JSONObject().put("findProcessMode", "always"))
        }
    }

    override fun takeUsage() = rpc.call("usage.take", timeoutMs = 4_000)
    override fun acknowledgeUsage(id: Long) {
        rpc.call("usage.ack", JSONObject().put("id", id), timeoutMs = 4_000)
    }
    override fun stopUsage() {
        rpc.call("usage.stop", timeoutMs = 2_000)
        if (restoreStrict) {
            rpc.call("config.patch", JSONObject().put("findProcessMode", "strict"), 2_000)
            restoreStrict = false
        }
    }
}

// The service runs both periodic collections and UI requests on its serial
// worker. No host names, apps or nodes are passed to the historical recorder.
internal class UsageCollector(
    private val source: UsageSource,
    private val failedStop: () -> Unit,
) {
    private val ledger = SessionUsage()
    private var consumed = 0L

    fun query(args: JSONObject): JSONObject {
        when (args.optString("action")) {
            "start" -> if (!ledger.enabled) {
                ledger.start()
                try {
                    source.beginUsage()
                    sample()
                } catch (e: Exception) {
                    stop()
                    throw e
                }
            }
            "stop" -> stop()
            "query" -> if (args.optInt("offset") == 0) sample()
            else -> throw CoreFailure("request")
        }
        return ledger.query(args)
    }

    fun sample() {
        if (!ledger.enabled) return
        val batch = source.takeUsage()
        val entries: JSONArray = batch.getJSONArray("entries")
        if (!batch.has("id")) {
            // The Go bridge moves deltas to the caller in one synchronous call.
            ledger.add(entries)
            return
        }
        // A lost Concord ACK replays the exact same batch. Add it only once.
        val id = batch.getLong("id")
        if (id == 0L) return
        require(id > 0L)
        if (id != consumed) {
            ledger.add(entries)
            consumed = id
        }
        source.acknowledgeUsage(id)
    }

    fun stop() {
        if (!ledger.enabled) return
        ledger.stop()
        consumed = 0L
        try {
            source.stopUsage()
        } catch (e: Exception) {
            // Never leave a recording running after the UI has switched it off.
            failedStop()
            throw e
        }
    }
}
