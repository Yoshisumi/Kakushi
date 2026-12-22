package app.yoshisumi.kakushi

import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

// A service process runs one session. Stop cancels queued commands without
// racing cleanup against a native call that has already started.
internal class SessionWorker(private val postStop: (String?) -> Unit = {}) : Closeable {
    private val serial = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    val active = serial + SupervisorJob(serial.coroutineContext.job)
    val tools = active + Dispatchers.IO.limitedParallelism(4)
    private class Stop(val reason: String?)
    private val stopping = AtomicReference<Stop?>()
    @Volatile private var selectionPending = false

    // A binder revoke, native callback or failed edit can run well before
    // main gets the disconnect message. Fence both queues on this thread.
    fun interrupt(reason: String? = null) {
        if (!stopping.compareAndSet(null, Stop(reason))) return
        active.cancel()
        postStop(reason)
    }

    // Main may start a graceful stop before an already-posted failure arrives.
    // Do not classify an expected transport teardown as a new engine failure.
    fun stop() {
        stopping.compareAndSet(null, Stop(null))
        active.cancel()
    }

    fun finalReason(error: String?) =
        if (selectionPending) "selection_save" else stopping.get()?.reason ?: error

    // Called by the single command worker. Once applied, keep the choice
    // pending until disk commit, even when the command scope is cancelled.
    fun select(change: () -> Boolean, persist: () -> Unit): Boolean {
        active.ensureActive()
        selectionPending = true
        val retire = try {
            change()
        } catch (e: Exception) {
            // A lost reply followed by a failed read-back leaves the route
            // unknown. A simultaneous normal stop must not hide that fact.
            if (e is CoreFailure && e.reason == "core_lost") interrupt("selection_save")
            else selectionPending = false
            throw e
        }
        try {
            persist()
        } catch (_: Exception) {
            interrupt("selection_save")
            return false
        }
        selectionPending = false
        return retire
    }

    // A read-only RPC can wait longer than the entire shutdown budget. Let
    // Concord cancel it by id, without interrupting a selection or its write.
    suspend fun checkHealth(check: () -> Unit) {
        try {
            runInterruptible { check() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val reason = (e as? CoreFailure)?.reason
            interrupt(if (reason == "selection" || reason == "concord_provider") reason else "core_lost")
        }
    }

    fun promote(notification: () -> Unit): Boolean {
        if (!active.isActive) return false
        try {
            notification()
        } catch (_: RuntimeException) {
            interrupt("foreground")
            return false
        }
        return active.isActive
    }

    // Main queues this once per actual start, before promotion and connect.
    // Like cleanup it survives active.cancel(), even if connect never runs.
    private var reportPreparation: Job? = null
    fun prepareReports(prepare: () -> Unit) {
        reportPreparation = serial.launch { prepare() }
    }

    // Wait only for report retirement. The serial worker may already be
    // blocked inside the backend when the shutdown deadline expires.
    fun afterReportPreparation(publish: () -> Unit) = serial.launch(Dispatchers.IO) {
        reportPreparation?.join()
        publish()
    }

    fun finish(cleanup: () -> Unit) = serial.launch { cleanup() }

    // Both backend.start and Builder.establish are blocking calls. Keep the
    // descriptor owned by the framework until the final cancellation check.
    fun <T : Closeable> attach(establish: () -> T?, transfer: (T) -> Unit) {
        active.ensureActive()
        val device = establish() ?: throw CoreFailure("permission")
        device.use {
            active.ensureActive()
            transfer(it)
        }
    }

    override fun close() = serial.cancel()
}
