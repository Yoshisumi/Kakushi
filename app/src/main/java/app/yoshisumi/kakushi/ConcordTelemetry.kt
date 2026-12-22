package app.yoshisumi.kakushi

import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.TimeUnit

/** Log and traffic feeds are advisory. Only the service worker may reopen them;
 * issuing a synchronous RPC on the reply reader would block its own reply. */
internal class ConcordTelemetry(
    private val rpc: ConcordSession,
    inspector: ConcordInspect,
    now: () -> Long = System::nanoTime,
) : Closeable {
    internal class Feed(private val now: () -> Long, private val open: (Long, State) -> Closeable) {
        class State {
            @Volatile var detached = false
                private set
            @Volatile var latest = JSONObject()

            fun detach() { detached = true }
        }

        private var state = State()
        private var subscription: Closeable? = null
        val detached get() = state.detached
        val latest get() = state.latest
        private var failures = 0
        private var retryAt = 0L

        fun ready() = detached && (failures == 0 || now() - retryAt >= 0)

        fun subscribe(timeoutMs: Long) {
            // The reader may already own an old event or resync callback.
            // Give each open its own state before any credit can be issued.
            close()
            state = State()
            try {
                subscription = open(timeoutMs, state)
                failures = 0
            } catch (e: CoreFailure) {
                state.detach()
                failures = minOf(failures + 1, 5)
                // Allow one immediate retry for a fast rejection. Timeouts
                // always cool down, even when the UI polls continuously.
                val seconds = if (failures == 1 && e.reason != "timeout") 0L else 1L shl failures
                retryAt = now() + TimeUnit.SECONDS.toNanos(seconds)
            }
        }

        fun close() {
            state.detach()
            subscription?.close()
            subscription = null
        }
    }

    private var logsFirst = false

    private val logs = Feed(now) { timeout, state ->
        rpc.watch("log.watch", onResync = state::detach, timeoutMs = timeout) {
            inspector.event("log.watch", it)
        }
    }

    private val traffic = Feed(now) { timeout, state ->
        rpc.watch("traffic.watch", JSONObject().put("changesOnly", true),
            onResync = state::detach, timeoutMs = timeout) { state.latest = it }
    }

    fun watchLogs() = logs.subscribe(1_500)
    fun watchTraffic() = traffic.subscribe(1_500)

    // Never establish a new recording baseline with pre-detach counters.
    // The speed card can retain its last totals until a fresh snapshot arrives.
    private fun current(): JSONObject =
        if (traffic.detached) JSONObject().put("up", 0).put("down", 0) else traffic.latest

    // Restart only at a recording boundary, not on every status. A separate
    // one-off snapshot could be followed by an older queued stream event.
    fun recordingBaseline(): UsageBytes? {
        if (traffic.detached) return null
        traffic.subscribe(150)
        return current().usageTotals("totalUp", "totalDown")
    }

    fun sample(final: Boolean): JSONObject {
        if (final) return runCatching {
            rpc.call("traffic.watch", timeoutMs = 450).getJSONObject("snapshot")
        }.getOrElse { current() }
        // Budget one short open per status, alternating when both need repair.
        val feed = when {
            logsFirst && logs.ready() -> logs
            traffic.ready() -> traffic
            logs.ready() -> logs
            else -> return current()
        }
        logsFirst = feed === traffic
        feed.subscribe(150)
        return current()
    }

    override fun close() {
        logs.close()
        traffic.close()
    }
}
