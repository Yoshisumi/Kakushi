package app.yoshisumi.kakushi

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class ProfileListing(
    val rows: List<ProfileInfo> = emptyList(), val stamp: String? = null, val custom: Boolean = false,
)

internal fun moveProfile(ids: List<String>, id: String, to: Int): List<String> {
    if (to !in ids.indices || ids[to] == id) return ids
    val from = ids.indexOf(id)
    if (from == -1) return ids
    return ids.toMutableList().apply { add(to, removeAt(from)) }
}

// A drag can start and finish before the first frame callback. Resolve the
// release against actual row centers, not an estimated uniform row height.
internal inline fun <T> profileDropTarget(
    visible: List<T>, active: T, center: Float, middle: (T) -> Float,
): T? {
    val start = middle(active)
    return if (center > start) {
        visible.lastOrNull { middle(it) > start && middle(it) <= center }
    } else {
        visible.firstOrNull { middle(it) < start && middle(it) >= center }
    }
}

internal fun List<ProfileInfo>.arranged(ids: List<String>): List<ProfileInfo> {
    val remaining = associateByTo(LinkedHashMap()) { it.id }
    return buildList(size) {
        for (id in ids) remaining.remove(id)?.let(::add)
        addAll(remaining.values)
    }
}

// Keep presentation out of profile revisions, automated update order, backup
// contents and the service's choice of fallback when a profile is removed.
internal class ProfileOrder(private val store: ProfileStore, private val file: File) {
    companion object {
        val changes = MutableStateFlow(0L)
    }

    private fun read(): List<String>? {
        if (!file.isFile || file.canonicalFile != file || file.length() !in 1L..1_048_576L) return null
        return file.readLines().takeIf { lines ->
            val stamp = lines.firstOrNull() ?: return@takeIf false
            stamp.length == 36 && runCatching { UUID.fromString(stamp).toString() }.getOrNull() == stamp
        }
    }

    private fun write(stamp: String, ids: List<String>) {
        check(file.canonicalFile == file)
        val text = ids.joinToString("\n", prefix = "$stamp\n")
        require(text.length <= 1_048_576)
        file.atomicWrite { it.write(text.toByteArray()) }
    }

    private fun listing(rows: List<ProfileInfo>, stored: List<String>?, reconcile: Boolean): ProfileListing {
        val stamp = stored?.firstOrNull() ?: return ProfileListing(rows)
        // A reset is also a write: leave a version but no IDs. Do not freeze
        // the default (current-first) order after the first subsequent load.
        if (stored.size == 1) return ProfileListing(rows, stamp)
        val order = stored.drop(1)
        val sorted = rows.arranged(order)
        // Structure can change while an order dialog is open. Append new IDs
        // without treating that reconciliation as a competing user edit.
        if (reconcile) {
            val current = sorted.map { it.id }
            if (current != order) try {
                write(stamp, current)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // The display preference is optional. Retry on a later read.
            }
        }
        return ProfileListing(sorted, stamp, custom = sorted.isNotEmpty())
    }

    fun load(): ProfileListing = store.snapshot {
        val rows = store.list()
        val stored = try { read() }
        catch (_: IOException) { null }
        catch (_: SecurityException) { null }
        listing(rows, stored, reconcile = true)
    }

    fun save(expected: String?, ids: List<String>?) = store.snapshot {
        check(file.canonicalFile == file)
        val current = listing(store.list(), read(), reconcile = false)
        if (current.stamp != expected) throw ProfileConflict()
        write(UUID.randomUUID().toString(), if (ids == null) emptyList() else current.rows.arranged(ids).map { it.id })
        changes.update { it + 1 }
    }
}
