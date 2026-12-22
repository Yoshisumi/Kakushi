package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import java.net.IDN
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val MAX_NAMES = 2048
private const val MAX_BATCH = 65536
// At most 128 UTF-16 units per name, without JSON escapes. Leave room for
// counts, ranks, framing and the Messenger envelope in either wire encoding.
private const val PAGE_SIZE = 96
private val nextSnapshot = AtomicLong()

private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
private val nodePattern = Regex("[\\p{L}\\p{M}\\p{N}\\p{So} _()\\[\\]【】（）|·+\\-]+")
private val nodeMultiplier = Regex("(?i)\\b[0-9]{1,2}\\.[0-9]{1,2}(?:x|倍)")
private val credential = Regex(
    "(?i)(?:password|passwd|secret|token|bearer|private[ _-]?key|api[ _-]?key|authorization|" +
        "sk-|gh[pousr]_|AKIA|-----|[a-z0-9_+\\-]{28,}|[a-f0-9]{8}-[a-f0-9]{4}-|[0-9]{8,})"
)
private val localSuffix = setOf("arpa", "local", "localhost", "internal", "lan", "onion")

private fun JSONObject.label(key: String): String {
    val value = opt(key) as? String ?: return ""
    if (value.length !in 1..128 || credential.containsMatchIn(value)) return ""
    return value.trim(' ')
}

private fun nodeName(name: String): String {
    val check = if ('.' in name) nodeMultiplier.replace(name, "x") else name
    return if (nodePattern.matches(check) && check.any(Char::isLetterOrDigit) &&
        !check.startsWith("0x", ignoreCase = true)) name else ""
}

// Both native cores reduce hosts using a full public suffix list. Do not cut
// the result down to two labels: alice.github.io and bob.github.io are distinct
// sites. Never read a raw host as a substitute for a missing domain.
private fun mainDomain(raw: String): String {
    if (raw.isEmpty() || raw.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return ""
    val ascii = try {
        IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT).removeSuffix(".")
    } catch (_: IllegalArgumentException) {
        return ""
    }
    if (ascii.length > 128 || ascii.any { it !in 'a'..'z' && it !in '0'..'9' && it !in ".-" }) return ""
    val labels = ascii.split('.')
    val tld = labels.last()
    if (labels.size < 2 || labels.any { it.isEmpty() } || tld.length < 2 ||
        (!tld.startsWith("xn--") && tld.any { it !in 'a'..'z' }) ||
        tld in localSuffix) return ""
    return ascii
}

private fun JSONObject.bytes(key: String): Long? {
    val n = opt(key)
    if (n !is Int && n !is Long) return null
    return (n as Number).toLong().takeIf { it >= 0 }
}

private fun Long.plusBytes(delta: Long) = this + delta.coerceAtMost(Long.MAX_VALUE - this)

private class Counter(var up: Long = 0, var down: Long = 0) {
    fun add(sent: Long, received: Long) {
        up = up.plusBytes(sent)
        down = down.plusBytes(received)
    }
}

private data class Ranked(val name: String, val up: Long, val down: Long) {
    // Unsigned addition preserves exact order even for two saturated counters.
    val bytes = up.toULong() + down.toULong()
}

private class Ranking {
    private val counters = mutableMapOf<String, Counter>()
    private var snapshot = emptyList<Ranked>()
    private var generation = 0L
    private var sum = 0.0

    fun add(name: String, up: Long, down: Long) {
        val key = if (counters.size >= MAX_NAMES && name !in counters) "" else name
        counters.getOrPut(key) { Counter() }.add(up, down)
    }

    fun page(args: JSONObject): JSONObject {
        val offset = args.optLong("offset", 0).coerceIn(0, MAX_NAMES + 1L).toInt()
        if (offset == 0) {
            snapshot = counters.map { (name, count) -> Ranked(name, count.up, count.down) }
                .sortedWith(compareByDescending<Ranked> { it.bytes }.thenBy { it.name })
            sum = snapshot.sumOf { it.bytes.toDouble() }
            generation = nextSnapshot.incrementAndGet()
        } else if (generation == 0L || args.optLong("generation", -1) != generation) {
            return JSONObject().put("error", "stale")
        }
        val end = minOf(snapshot.size, offset + PAGE_SIZE)
        val rows = JSONArray()
        for (i in offset until end) {
            val row = snapshot[i]
            rows.put(JSONObject().put("name", row.name).put("up", row.up).put("down", row.down)
                .put("rank", i + 1).put("share", row.bytes.toDouble() / sum))
        }
        return JSONObject().put("generation", generation).put("total", snapshot.size)
            .put("next", end).put("rows", rows)
    }
}

/** Owned by one service session. All calls run serially on its worker. */
internal class SessionUsage {
    private val groups = mutableMapOf<String, Ranking>()
    val enabled: Boolean get() = groups.isNotEmpty()

    fun start() {
        if (enabled) return
        for (key in listOf("app", "domain", "node")) groups[key] = Ranking()
    }

    fun stop() = groups.clear()

    fun add(entries: JSONArray) {
        if (!enabled) return
        for (i in 0 until minOf(entries.length(), MAX_BATCH)) {
            val row = entries.optJSONObject(i) ?: continue
            val up = row.bytes("up") ?: continue
            val down = row.bytes("down") ?: continue
            if (up == 0L && down == 0L) continue
            val app = row.label("app").takeIf { it == "android" || packageNamePattern.matches(it) }.orEmpty()
            val node = nodeName(row.label("node"))
            groups.getValue("app").add(app, up, down)
            groups.getValue("domain").add(mainDomain(row.label("domain")), up, down)
            groups.getValue("node").add(node, up, down)
        }
    }

    fun query(args: JSONObject): JSONObject {
        val ranking = groups[args.optString("group", "app")]
        return (ranking?.page(args) ?: JSONObject().put("rows", JSONArray()).put("total", 0).put("next", 0))
            .put("enabled", enabled)
    }
}
