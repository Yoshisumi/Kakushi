package app.yoshisumi.kakushi

import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

// Immutable per reply: a racing first-page poll must not replace the order
// behind a button that's still on screen. Never retain RPC objects or searches.
internal class ConnectionOrders(private val now: () -> Long = System::nanoTime) {
    private class Entry(val query: ByteArray, val traffic: Boolean, val ids: LongArray) {
        var touched = 0L
        var cleanup: ScheduledFuture<*>? = null
    }
    private val entries = linkedMapOf<String, Entry>()

    private fun digest(q: String) = MessageDigest.getInstance("SHA-256").digest(q.toByteArray())

    @Synchronized
    fun save(q: String, traffic: Boolean, ids: LongArray): String? {
        if (ids.size > LIMIT) return null
        if (entries.size == 8) entries.remove(entries.keys.first())?.cleanup?.cancel(false)
        val token = UUID.randomUUID().toString()
        touch(token, Entry(digest(q), traffic, ids))
        return token
    }

    @Synchronized
    fun read(token: String, q: String, traffic: Boolean): LongArray? {
        val entry = entries[token] ?: return null
        if (entry.traffic != traffic || !entry.query.contentEquals(digest(q))) return null
        entries.remove(token)
        entry.cleanup?.cancel(false)
        if (now() - entry.touched >= TTL) return null
        touch(token, entry)
        return entry.ids
    }

    private fun touch(token: String, entry: Entry) {
        entries[token] = entry
        entry.touched = now()
        entry.cleanup = expiry.schedule({
            synchronized(this) {
                if (now() - entry.touched >= TTL) entries.remove(token)
            }
        }, TTL, TimeUnit.NANOSECONDS)
    }

    companion object {
        const val LIMIT = 65_536
        private val TTL = TimeUnit.MINUTES.toNanos(1)
        private val expiry = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "connection-order-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
