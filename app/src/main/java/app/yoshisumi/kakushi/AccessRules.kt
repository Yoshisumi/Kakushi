package app.yoshisumi.kakushi

internal data class AccessPackage(
    val name: String, val uid: Int, val system: Boolean, val internet: Boolean,
) {
    fun visible(showSystem: Boolean, showOffline: Boolean) =
        (showSystem || !system) && (showOffline || internet)
}

internal enum class AccessBatch { SELECT, REMOVE, INVERT }

internal class AccessIndex(installed: List<AccessPackage>) {
    private val groups = installed.groupBy { it.uid }
    private val byName = installed.associateBy { it.name }

    fun expand(names: Iterable<String>): Set<String> = buildSet {
        for (name in names) {
            if (name in this) continue
            val uid = byName[name]?.uid ?: continue
            groups.getValue(uid).forEach { add(it.name) }
        }
    }

    fun batch(saved: Set<String>, visible: Iterable<String>, action: AccessBatch): Set<String> {
        val affected = expand(visible)
        return when (action) {
            AccessBatch.SELECT -> saved + affected
            AccessBatch.REMOVE -> saved - affected
            AccessBatch.INVERT -> (saved - affected) + (affected - expand(saved))
        }
    }

    fun imported(text: CharSequence): Set<String> {
        if (text.length > 512 * 1024) return emptySet()
        return expand(text.lineSequence().map { it.trim() }.asIterable())
    }

    // Merge with the list read inside the write queue. Android routes by UID,
    // so skip the whole group if even one peer is hidden or ineligible.
    fun addSuggestions(target: AccessMode, visible: Collection<String>, saved: Set<String>): Set<String> {
        val prefixes = when (target) {
            AccessMode.ALLOW -> listOf("com.google.android", "org.telegram", "com.twitter", "com.discord",
                "com.spotify", "com.netflix", "com.instagram", "com.whatsapp", "com.reddit")
            AccessMode.DENY -> listOf("cn", "com.tencent", "com.taobao", "com.eg.android.AlipayGphone",
                "com.baidu", "com.sina", "com.jingdong", "com.sankuai", "tv.danmaku.bili", "com.ss.android.ugc.aweme")
            AccessMode.ALL -> return saved
        }
        val shown = visible.toSet()
        return buildSet {
            addAll(saved)
            for (group in groups.values) {
                if (group.any { it.system || !it.internet || it.name !in shown || it.name in saved }) continue
                if (group.any { app -> prefixes.any { app.name == it || app.name.startsWith("$it.") } }) {
                    group.forEach { add(it.name) }
                }
            }
        }
    }
}
