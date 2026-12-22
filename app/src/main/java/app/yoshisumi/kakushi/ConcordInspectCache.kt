package app.yoshisumi.kakushi

import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

// One entry per session and data set. Expiry is absolute, including when the UI goes idle.
internal class ConcordInspectCache<T : Any>(private val seconds: Long) {
    private class Slot<T>(val value: T? = null, val created: Long = System.nanoTime())
    private val current = AtomicReference(Slot<T>())
    private var cleanup: ScheduledFuture<*>? = null

    fun clear() {
        current.set(Slot())
    }

    // Serialize expensive reads, but let invalidation discard even an in-flight load.
    @Synchronized
    fun read(reuse: (T) -> Boolean, retain: (T) -> Boolean, load: () -> T): T {
        val slot = current.get()
        if (slot.value != null && System.nanoTime() - slot.created < TimeUnit.SECONDS.toNanos(seconds) &&
            reuse(slot.value)) return slot.value
        cleanup?.cancel(false)
        val loading = Slot<T>()
        current.compareAndSet(slot, loading)
        val result = load()
        if (retain(result)) {
            val entry = Slot(result)
            if (current.compareAndSet(loading, entry)) {
                val stamp = entry.created
                cleanup = expiry.schedule({ expire(stamp) }, seconds, TimeUnit.SECONDS)
            }
        }
        return result
    }

    private fun expire(stamp: Long) {
        val slot = current.get()
        if (slot.created == stamp) current.compareAndSet(slot, Slot())
    }

    private companion object {
        val expiry = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "concord-inspect-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
