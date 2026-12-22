package app.yoshisumi.kakushi

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class TvNodeSnapshot(
    val names: List<String>,
    val total: Int,
    val membership: String?,
)

// Keep a failed background probe from replacing a long list with a single
// button. The last good list is for reading only until a full walk succeeds.
internal data class TvNodePage(
    val display: TvNodeSnapshot? = null, val failed: Boolean = false, val validating: Boolean = false,
) {
    val ready get() = !validating && (display != null || failed)
    val probe get() = display.takeUnless { failed || validating }
    fun canSelect(expected: TvNodeSnapshot) = ready && !failed && display === expected
    fun refresh(fresh: TvNodeSnapshot?) = TvNodePage(fresh ?: display, failed = fresh == null)
}

// Keep previous local to one visible session and group. A single-page response
// has no membership stamp, so always read its names (including an empty list).
internal suspend fun refreshTvNodeSnapshot(
    previous: TvNodeSnapshot?,
    request: suspend (offset: Int) -> JSONObject,
): TvNodeSnapshot? {
    val context = currentCoroutineContext()
    suspend fun read(offset: Int): JSONObject {
        context.ensureActive()
        return request(offset).also { context.ensureActive() }
    }

    val first = read(0)
    val stamp = first.opt("membership") as? String
    val next = first.optInt("next", -1)
    if (previous != null && !stamp.isNullOrBlank() && stamp == previous.membership &&
        !first.has("error") && first.optInt("total", -1) == previous.total &&
        next > 0 && next < previous.total) {
        val rows = first.optJSONArray("rows") ?: return null
        if (rows.length() != next) return null
        val prefix = LinkedHashSet<String>()
        for (i in 0 until next) prefix.add(rows.optJSONObject(i)?.nodeName() ?: return null)
        if (prefix.toList() != previous.names.take(prefix.size)) return null
        context.ensureActive()
        return previous
    }

    // Consume the probe exactly once. A consistency restart must fetch a fresh
    // first page and record its stamp, even if the retry fits in one page.
    var pending: JSONObject? = first
    var membership: String? = null
    val rows = inspectPages(nodes = true) { offset ->
        val page = pending ?: read(offset)
        pending = null
        if (offset == 0) membership = page.opt("membership") as? String
        page
    } ?: return null
    val names = LinkedHashSet<String>()
    for (row in rows) {
        context.ensureActive()
        names.add(row.nodeName() ?: return null)
    }
    val result = names.toList()
    context.ensureActive()
    if (previous != null && previous.total == rows.size && previous.membership == membership &&
        previous.names == result) return previous
    return TvNodeSnapshot(result, rows.size, membership)
}

private fun JSONObject.nodeName() = (opt("name") as? String)?.takeIf { it.isNotEmpty() }
