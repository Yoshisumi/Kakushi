package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray

internal class ConcordInspectLogs(kernel: Kernel = Kernel.CONCORD) {
    private val core = kernel.displayName
    private data class Entry(val index: Long, val time: Long, val level: String, val text: String)

    private val entries = AtomicReferenceArray<Entry>(512)
    private val next = AtomicLong()

    fun add(params: JSONObject) {
        val level = params.opt("level") as? String ?: return
        if (level !in levels) return
        val time = (params.opt("time") as? Number)?.toLong() ?: return
        val text = classify((params.opt("text") as? String ?: return).take(4096))
        val index = next.getAndIncrement()
        entries.set((index % entries.length()).toInt(), Entry(index, time, level, text))
    }

    fun snapshot(): JSONObject {
        val rows = JSONArray()
        val end = next.get()
        for (index in end - 1 downTo maxOf(0L, end - entries.length())) {
            val entry = entries.get((index % entries.length()).toInt()) ?: continue
            if (entry.index == index) {
                rows.put(JSONObject().put("time", entry.time).put("level", entry.level).put("text", entry.text))
            }
        }
        return JSONObject().put("rows", rows)
    }

    // Never interpolate log arguments, even on unrecognized messages or multiline errors.
    private fun classify(raw: String): String {
        val label = prefixes.firstOrNull { raw.startsWith(it) } ?: core
        val reason = reasons.firstOrNull { raw.contains(it, ignoreCase = true) }
        return when {
            reason != null -> "$label: $reason"
            label == core -> "$core […]"
            else -> label
        }
    }

    private companion object {
        val levels = setOf("debug", "info", "warning", "error")
        val prefixes = WifiObservation.entries.map { "[Wi-Fi] ${it.label}" } + listOf(
            "[Wi-Fi] capture", "[Wi-Fi] bypass",
            "[TCP] dial", "[UDP] dial", "[TCP]", "[UDP]", "[DNS] cache hit", "[DNS] resolve",
            "[DNS]", "[DNS Server]", "[Rule]", "[Process]", "[Metadata]", "[Provider]",
            "[TUN]", "[Sniffer]", "[TLS]", "[CacheFile]", "Health Checking", "Health Checked",
        )
        val reasons = listOf(
            "context deadline exceeded", "context canceled", "i/o timeout", "timeout", "timed out",
            "connection refused", "connection reset by peer", "no such host", "no route to host",
            "network is unreachable", "certificate has expired", "certificate signed by unknown authority",
            "TLS handshake", "authentication failed", "permission denied", "too many open files",
            "invalid argument", "unexpected EOF", "EOF", "pull error", "content update", "cache hit",
            "failed", "error", "alive: true", "alive: false", "successful",
        )
    }
}
