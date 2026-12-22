package app.yoshisumi.kakushi

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The embedded engine returns from config.apply *before* external resources
 * are ready. A first-load event wakes the service worker, never the RPC reader.
 * A failed revalidation can keep the previous populated provider. */
internal class ConcordProviders(
    private val count: Int,
    private val resubscribe: () -> Unit = { throw CoreFailure("concord_provider") },
    private val onUpdate: () -> Unit = {},
) {
    private val changes = Semaphore(0)
    private val failures = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val detached = AtomicBoolean()
    @Volatile private var watching = false

    fun resync() {
        detached.set(true)
        signal()
    }

    private fun signal() {
        if (watching) onUpdate() else changes.release()
    }

    fun event(event: JSONObject) {
        if (event.optString("type") != "resourceUpdate") return
        val kind = event.optString("kind")
        if (kind != "proxyProvider" && kind != "ruleProvider") return
        val key = kind.removeSuffix("Provider") to event.optString("name")
        when (event.optString("phase")) {
            "failed" -> failures.add(key)
            "updated", "unchanged" -> failures.remove(key)
            else -> return
        }
        signal()
    }

    private fun ready(rpc: ConcordRpc): Boolean {
        if (count == 0) return true
        if (detached.getAndSet(false)) resubscribe()
        val providers = rpc.call("provider.list").getJSONArray("providers")
        if (providers.length() != count) throw CoreFailure("concord_provider", StartupIssue.PROVIDER_LIST)
        var loaded = true
        for (i in 0 until providers.length()) {
            val p = providers.getJSONObject(i)
            val issue = when (p.opt("type")) {
                "proxy" -> StartupIssue.PROXY_PROVIDER
                "rule" -> StartupIssue.RULE_PROVIDER
                else -> null
            }
            if (p.isNull("updatedAt")) {
                // A missing local snapshot cannot heal during startup. An HTTP
                // provider may succeed on its next retry, independently of others.
                if (p.optString("vehicleType") == "File" &&
                    (p.optString("type") to p.optString("name")) in failures)
                    throw CoreFailure("concord_provider", issue)
                loaded = false
            }
            else if (p.optLong("count") <= 0) throw CoreFailure("concord_provider", issue)
        }
        if (loaded) checkConcordWarnings(rpc.call("core.lastWarnings"))
        return loaded
    }

    // Not a resource event. Just interrupt the startup wait so the serial
    // worker can deliver the new network before the provider retries.
    fun networkChanged() { changes.release() }

    fun await(rpc: ConcordRpc, timeoutMs: Long = 55_000, refresh: () -> Unit = {}) {
        if (count == 0) return
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            changes.drainPermits()
            refresh()
            if (ready(rpc)) break
            val left = end - System.nanoTime()
            if (left <= 0) throw CoreFailure("concord_provider", StartupIssue.PROVIDER_TIMEOUT)
            // One 20 s initial download, 10 s backoff and one full retry.
            // Recheck even if the event bus did not publish a completion.
            changes.tryAcquire(minOf(left, TimeUnit.SECONDS.toNanos(5)), TimeUnit.NANOSECONDS)
        }
        watching = true
        // Do not miss a publication between the first ready snapshot and
        // enabling event-driven revalidation.
        checkCurrent(rpc)
    }

    fun checkCurrent(rpc: ConcordRpc) {
        if (!ready(rpc)) throw CoreFailure("concord_provider")
    }
}

internal fun verifySelections(rpc: ConcordRpc, selections: JSONObject, timeoutMs: Long = 15_000) {
    if (selections.length() == 0) return
    val groups = rpc.call("proxy.groups", timeoutMs = timeoutMs).getJSONArray("groups")
    val remaining = selections.keys().asSequence().toMutableSet()
    for (index in 0 until groups.length()) {
        val group = groups.getJSONObject(index)
        val name = group.getString("name")
        if (!remaining.remove(name)) continue
        if (group.optString("type") != "Selector" || group.opt("now") != selections.getString(name))
            throw CoreFailure("selection")
    }
    if (remaining.isNotEmpty()) throw CoreFailure("selection")
}

// A timeout cancels the request, not necessarily the edit: Concord stages a
// selection before awaiting its reply. Never blindly retry a mutation or
// continue with a different route than the one the user sees and we save.
private fun ConcordRpc.edit(method: String, params: JSONObject, confirm: () -> Unit): JSONObject {
    return try {
        call(method, params)
    } catch (e: CoreFailure) {
        if (e.reason != "timeout") throw e
        try { confirm() } catch (_: Exception) { throw CoreFailure("core_lost") }
        // The old connection set may predate the confirmed change.
        JSONObject().put("changed", true)
    }
}

internal fun ConcordRpc.choose(group: String, node: String): Boolean =
    edit("proxy.select", JSONObject().put("group", group).put("proxy", node)) {
        verifySelections(this, JSONObject().put(group, node), 4_000)
    }.optBoolean("changed")

internal fun ConcordRpc.changeMode(name: String) {
    edit("config.patch", JSONObject().put("mode", name)) {
        check(call("config.general", timeoutMs = 4_000).getString("mode") == name)
    }
}

internal class ConcordHealth(private val inheritedTun: Boolean) {
    private var missing = 0
    private var timeouts = 0

    fun check(rpc: ConcordRpc, timeoutMs: Long = 4_000) {
        // EngineStatus.running may outlive a finished inherited TUN runner.
        // A try_lock in the native stats sampler can omit the slot once.
        // Don't count a delayed RPC as a second observation of a missing TUN.
        val healthy = try {
            if (inheritedTun) {
                rpc.call("core.stats", JSONObject().put("view", "detail"), timeoutMs).optJSONObject("tun") != null
            } else {
                // A quiet changes-only traffic feed is not a liveness probe.
                val state = rpc.call("engine.state", timeoutMs = timeoutMs).optJSONObject("snapshot")
                    ?: throw CoreFailure("core_lost")
                if (!state.runningWithoutFaults()) throw CoreFailure("core_lost")
                true
            }
        } catch (e: CoreFailure) {
            if (e.reason != "timeout") throw e
            if (++timeouts >= 2) throw CoreFailure("core_lost")
            return
        }
        if (healthy) {
            // Reset only on a verified sample: alternating misses and timeouts
            // cannot hide a broken tunnel for more than three probes.
            missing = 0
            timeouts = 0
        } else if (++missing >= 2) {
            throw CoreFailure("core_lost")
        }
    }
}

internal fun JSONObject.runningWithoutFaults() =
    opt("state") == "running" && (!has("faults") || optJSONArray("faults")?.length() == 0)
