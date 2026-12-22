package app.yoshisumi.kakushi

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

internal data class UsageBytes(val up: Long = 0, val down: Long = 0) {
    operator fun plus(other: UsageBytes) =
        UsageBytes(Math.addExact(up, other.up), Math.addExact(down, other.down))
}

// A missing counter is not a reset. Coercing it to zero would cause the
// recorder to add the entire session again on the next valid sample.
internal fun JSONObject.statusCounter(name: String): Long? {
    if (has("error")) return null
    val value = opt(name)
    if (value is Int && value >= 0) return value.toLong()
    return (value as? Long)?.takeIf { it >= 0 }
}

internal fun JSONObject.usageTotals(up: String = "upTotal", down: String = "downTotal"): UsageBytes? {
    return UsageBytes(statusCounter(up) ?: return null, statusCounter(down) ?: return null)
}

// Local wall-clock buckets: travel never shifts a saved day. The repeated hour
// at the end of daylight saving time contributes twice to the same bar.
internal fun Calendar.usageDay() =
    get(Calendar.YEAR) * 10000 + (get(Calendar.MONTH) + 1) * 100 + get(Calendar.DAY_OF_MONTH)

internal enum class UsagePeriod(val field: Int) {
    DAY(Calendar.DATE), WEEK(Calendar.WEEK_OF_YEAR), MONTH(Calendar.MONTH);

    fun days(today: Int, offset: Int): List<Int> {
        val date = GregorianCalendar(today / 10000, today / 100 % 100 - 1, today % 100, 12, 0)
        when (this) {
            DAY -> Unit
            WEEK -> date.add(Calendar.DATE, -(date.get(Calendar.DAY_OF_WEEK) + 5).rem(7))
            MONTH -> date.set(Calendar.DATE, 1)
        }
        date.add(field, -offset)
        val size = when (this) {
            DAY -> 1
            WEEK -> 7
            MONTH -> date.getActualMaximum(Calendar.DATE)
        }
        return List(size) { date.usageDay().also { date.add(Calendar.DATE, 1) } }
    }
}

private const val MAX_HOURS = 90 * 24
private const val HOUR_MS = 3_600_000L
private const val MAX_GAP_HOURS = 7 * 24
private const val MAX_GAP_MS = MAX_GAP_HOURS * HOUR_MS
private const val CLOCK_TOLERANCE_MS = 2_000L

internal data class UsageTime(val wall: Long, val elapsed: Long, val zone: TimeZone)

// Compute the cumulative share at each cut, rounding once. Splitting the
// quotient first keeps both products in range even for Long.MAX_VALUE bytes.
private fun share(bytes: Long, elapsed: Long, duration: Long) =
    bytes / duration * elapsed + (bytes % duration * elapsed + duration / 2) / duration

private fun TimeZone.nextCut(start: Long, end: Long): Long {
    val offset = getOffset(start)
    val boundary = minOf(end, start + HOUR_MS - Math.floorMod(start + offset, HOUR_MS))
    if (getOffset(boundary - 1) == offset) return boundary
    // Some transitions are half an hour, or occur away from the hour.
    var lo = start
    var hi = boundary - 1
    while (hi - lo > 1) {
        val mid = lo + (hi - lo) / 2
        if (getOffset(mid) == offset) lo = mid else hi = mid
    }
    return hi
}

internal data class UsageHistory(
    val recording: Boolean = true,
    val chart: Boolean = true,
    val generation: Long = 0,
    val hours: Map<Int, UsageBytes> = emptyMap(),
) {
    fun bars(days: List<Int>): List<UsageBytes> {
        fun hour(day: Int, h: Int) = hours[day * 100 + h] ?: UsageBytes()
        if (days.size == 1) return List(24) { hour(days.first(), it) }
        return days.map { day -> (0..23).fold(UsageBytes()) { sum, h -> sum + hour(day, h) } }
    }

    fun adding(start: UsageTime?, end: UsageTime, bytes: UsageBytes): UsageHistory {
        val values = hours.toSortedMap()
        val date = GregorianCalendar(end.zone)
        fun encodable(at: Long): Boolean {
            date.timeInMillis = at
            return date.get(Calendar.ERA) == GregorianCalendar.AD && date.get(Calendar.YEAR) in 1..2147
        }
        fun add(at: Long, part: UsageBytes) {
            if (part.up == 0L && part.down == 0L) return
            check(encodable(at))
            val hour = date.usageDay() * 100 + date.get(Calendar.HOUR_OF_DAY)
            values[hour] = (values[hour] ?: UsageBytes()) + part
        }
        val duration = if (start == null) 0L else end.wall - start.wall
        // elapsedRealtime includes deep sleep. A wall-clock correction, travel
        // or an extreme gap has no reliable local timeline to interpolate.
        if (!encodable(end.wall)) {
            add(checkNotNull(start).wall, bytes)
        } else if (start == null || end.wall <= start.wall || duration !in 1..MAX_GAP_MS ||
            end.elapsed - start.elapsed !in (duration - CLOCK_TOLERANCE_MS)..(duration + CLOCK_TOLERANCE_MS) ||
            end.elapsed < start.elapsed || start.zone.id != end.zone.id || !encodable(start.wall)) {
            add(end.wall, bytes)
        } else {
            var cursor = start.wall
            var allocated = UsageBytes()
            // Allow partial edge hours and DST transitions within a fixed budget.
            var cutsLeft = MAX_GAP_HOURS + 4
            while (cursor < end.wall) {
                val cut = if (--cutsLeft == 0) end.wall else end.zone.nextCut(cursor, end.wall)
                val elapsed = cut - start.wall
                val cumulative = if (cut == end.wall) bytes else UsageBytes(
                    share(bytes.up, elapsed, duration), share(bytes.down, elapsed, duration))
                add(cursor, UsageBytes(cumulative.up - allocated.up, cumulative.down - allocated.down))
                allocated = cumulative
                cursor = cut
            }
        }
        while (values.size > MAX_HOURS) values.remove(values.firstKey())
        return copy(hours = values)
    }
}

internal fun UsageHistory.recordedTotal(day: Int): Long? {
    if (!recording) return null
    return try {
        bars(listOf(day)).fold(0L) { sum, hour -> Math.addExact(sum, Math.addExact(hour.up, hour.down)) }
    } catch (_: ArithmeticException) {
        null
    }
}

internal class UsageFile(base: File) {
    val file = File(base, "usage.bin")
    private val lock = File(base, "usage.lock")
    private val temp = File(base, "usage.tmp")

    fun read(settingsOnly: Boolean = false): UsageHistory {
        if (!file.exists()) return UsageHistory()
        val stream = file.inputStream()
        return DataInputStream(if (settingsOnly) stream.buffered(4 + 2 + 8) else stream.buffered()).use { input ->
            check(input.readInt() == 1)
            val settings = UsageHistory(input.readBoolean(), input.readBoolean(), input.readLong())
            if (settingsOnly) return settings
            val hours = sortedMapOf<Int, UsageBytes>()
            val count = input.readInt()
            check(count in 0..MAX_HOURS)
            repeat(count) {
                val key = input.readInt()
                val value = UsageBytes(input.readLong(), input.readLong())
                check(key > 0 && key % 100 < 24 && value.up >= 0 && value.down >= 0)
                check(hours.put(key, value) == null)
            }
            check(input.read() == -1)
            settings.copy(hours = hours)
        }
    }

    fun clear() = update(clear = true) { it.copy(hours = emptyMap(), generation = it.generation + 1) }

    fun recording(enabled: Boolean) = update {
        if (enabled == it.recording) it else it.copy(recording = enabled, generation = it.generation + 1)
    }

    // A JVM monitor also covers overlapping channels in one process. The lock
    // inode stays fixed while Android's same-directory rename publishes data.
    fun update(clear: Boolean = false, edit: (UsageHistory) -> UsageHistory): UsageHistory =
        synchronized(UsageFile::class.java) {
            RandomAccessFile(lock, "rw").use { owner ->
                owner.channel.lock()
                val old = if (clear) runCatching { read() }.getOrElse {
                    UsageHistory(recording = false, generation = System.currentTimeMillis())
                } else read()
                val next = edit(old)
                if (next !== old) {
                    try {
                        temp.outputStream().use { stream ->
                            val out = DataOutputStream(stream.buffered())
                            out.writeInt(1)
                            out.writeBoolean(next.recording)
                            out.writeBoolean(next.chart)
                            out.writeLong(next.generation)
                            out.writeInt(next.hours.size)
                            for ((hour, bytes) in next.hours) {
                                out.writeInt(hour)
                                out.writeLong(bytes.up)
                                out.writeLong(bytes.down)
                            }
                            out.flush()
                            stream.fd.sync()
                        }
                        check(temp.renameTo(file))
                    } finally {
                        temp.delete()
                    }
                }
                next
            }
        }
}

// One recorder per core counter lifetime. Prime with sample(0, 0) before
// startup so a clear or a recording change inside the first minute is visible.
internal class UsageRecorder(
    val base: File,
    private val fresh: (() -> UsageBytes?)? = null,
    private val clock: () -> UsageTime = {
        UsageTime(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime(), TimeZone.getDefault())
    },
) {
    private val store = UsageFile(base)
    private var generation: Long? = null
    private var previous = UsageBytes()
    private var latest = UsageBytes()
    private var previousTime: UsageTime? = null
    private var latestTime: UsageTime? = null

    private data class Snapshot(val day: Int, val generation: Long, val modified: Long, val size: Long)
    private var committed: Pair<Snapshot, Long>? = null

    // Sample only after observing a new recording interval. A cached event
    // may predate a clear or include time when recording was switched off.
    // Never call the backend while holding the history file lock.
    private fun advance(history: UsageHistory, current: UsageBytes, end: UsageTime): Boolean {
        val refresh = fresh != null && history.recording && generation != null && generation != history.generation
        val baseline = if (refresh) fresh.invoke() ?: return false else current
        val at = if (refresh) clock() else end
        generation = history.generation
        previous = baseline
        latest = baseline
        previousTime = at
        latestTime = at
        return true
    }

    private fun withPending(history: UsageHistory, current: UsageBytes, end: UsageTime): UsageHistory {
        // Discard the interval crossing a privacy boundary, even if recording
        // was turned off and back on between two samples.
        if (!history.recording || (generation != null && generation != history.generation) ||
            current == previous) return history
        fun delta(now: Long, old: Long) = if (now < old) now else now - old
        return history.adding(previousTime, end,
            UsageBytes(delta(current.up, previous.up), delta(current.down, previous.down)))
    }

    // Call on the sampling worker. Only the daily subtotal is cached; another
    // process can replace settings even within one filesystem timestamp tick.
    fun previewToday(upTotal: Long, downTotal: Long): Long? {
        if (upTotal < 0 || downTotal < 0) return null
        return try {
            val end = clock()
            val date = GregorianCalendar(end.zone).apply { timeInMillis = end.wall }
            if (date.get(Calendar.ERA) != GregorianCalendar.AD || date.get(Calendar.YEAR) !in 1..2147) return null
            val day = date.usageDay()
            val settings = store.read(settingsOnly = true)
            if (!settings.recording) {
                committed = null
                return null
            }
            val key = Snapshot(day, settings.generation, store.file.lastModified(), store.file.length())
            val saved = committed?.takeIf { it.first == key }?.second ?: run {
                committed = null
                val history = store.read()
                if (history.generation != settings.generation) return null
                val total = history.recordedTotal(day) ?: return null
                committed = key to total
                total
            }
            val current = UsageBytes(upTotal, downTotal)
            if (generation != null && generation != settings.generation) {
                return if (advance(settings, current, end)) saved else null
            }
            // The settings snapshot has no hours. Split just the pending delta
            // using the same local timeline and rounding as a real commit.
            val pending = withPending(settings, current, end)
            Math.addExact(saved, pending.recordedTotal(day) ?: return null)
        } catch (_: Exception) {
            committed = null
            null
        }
    }

    fun sample(status: JSONObject) {
        status.usageTotals()?.let { sample(it.up, it.down) }
    }

    fun sample(upTotal: Long, downTotal: Long) {
        if (upTotal < 0 || downTotal < 0) return
        latest = UsageBytes(upTotal, downTotal)
        val end = clock()
        latestTime = end
        if (previous == latest) {
            // An idle minute is also a valid baseline after a clear.
            runCatching { advance(store.read(settingsOnly = true), latest, end) }
                .onFailure { generation = Long.MIN_VALUE }
            return
        }
        flush()
    }

    fun flush() {
        val end = latestTime ?: return
        if (previous == latest) return
        try {
            val saved = store.update { withPending(it, latest, end) }
            committed = null
            advance(saved, latest, end)
        } catch (_: Exception) {
            // Keep the last committed cursor. Accounting must never stop the tunnel.
        }
    }
}
