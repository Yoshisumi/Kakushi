package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** App-owned writes survive Activity disposal. A connect waits for all edits
 * submitted before it, including changes made on a different settings page. */
internal class SettingsQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tail: Deferred<*>? = null
    @Volatile private var lastWrite: Deferred<*>? = null
    private var failure: Throwable? = null
    private var revision = 0L
    private val committed = MutableStateFlow(0L)
    val changes = committed.asStateFlow()
    val busy get() = lastWrite?.isCompleted == false

    fun <T> submit(action: () -> T): Deferred<T> = enqueue(true, action)

    // A refresh must wait for earlier writes but is not itself an edit.
    // Surface its failure to its caller without rejecting a later start.
    fun <T> read(action: () -> T): Deferred<T> = enqueue(false, action)

    @Synchronized
    private fun <T> enqueue(write: Boolean, action: () -> T): Deferred<T> {
        val previous = tail
        if (write) revision++
        return scope.async {
            previous?.join()
            try {
                action().also { if (write) committed.update { it + 1 } }
            } catch (e: Throwable) {
                // Joining a failed Deferred lets subsequent edits proceed.
                // Keep its error even if a page refresh becomes the new tail.
                if (write) synchronized(this@SettingsQueue) { if (failure == null) failure = e }
                throw e
            }
        }.also {
            tail = it
            if (write) lastWrite = it
        }
    }

    // Background commands must not race writes or acknowledge a failed
    // edit on behalf of the user. Only a foreground start consumes it.
    @Synchronized fun readyForAutomation() = !busy && failure == null

    // A write may finish entirely during asynchronous permission preflight.
    @Synchronized fun automationStamp() = revision.takeIf { readyForAutomation() }

    // The system consent screen and even the disk read itself can overlap an
    // edit from a second window. Only use a snapshot from a stable revision.
    suspend fun <T> readForStart(read: () -> T): T {
        while (true) {
            currentCoroutineContext().ensureActive()
            flush()
            val stamp = automationStamp() ?: continue
            val value = withContext(Dispatchers.IO) { read() }
            if (stamp == automationStamp()) return value
        }
    }

    suspend fun flush() {
        while (true) {
            // Reads still run in order, but an unrelated page refresh need
            // not delay a connect or invalidate an automation preflight.
            val last = synchronized(this) { lastWrite } ?: return
            last.join()
            synchronized(this) {
                if (lastWrite === last) {
                    lastWrite = null
                    if (tail === last) tail = null
                    val error = failure
                    failure = null
                    if (error != null) throw error
                    return
                }
            }
        }
    }
}

internal val routingWrites = SettingsQueue()
