package app.yoshisumi.kakushi

import org.json.JSONObject

// A provider can swap while a list is loading. Restart one read-only walk
// instead of publishing a mixed list (or looping on a constantly changing one).
internal suspend fun inspectPages(nodes: Boolean, request: suspend (Int) -> JSONObject): List<JSONObject>? {
    repeat(2) {
        val rows = mutableListOf<JSONObject>()
        var total = -1
        var membership: String? = null
        while (true) {
            val page = request(rows.size)
            if (nodes && page.optString("error") == "membership") break
            if (page.has("error")) return null
            val data = page.optJSONArray("rows") ?: return null
            val count = page.optInt("total", -1)
            val next = page.optInt("next", -1)
            if (count < 0 || next < rows.size || next - rows.size != data.length()) return null
            if (total == -1) {
                total = count
                // A membership stamp guards against reordered pages.
                if (next < total && (nodes || page.has("membership"))) {
                    membership = page.opt("membership") as? String ?: return null
                    if (membership.isEmpty()) return null
                }
            } else if (total != count || page.opt("membership") != membership) break
            if (next > total || next == rows.size && next < total) return null
            for (index in 0 until data.length()) rows.add(data.optJSONObject(index) ?: return null)
            if (rows.size == total) return rows
        }
    }
    return null
}
