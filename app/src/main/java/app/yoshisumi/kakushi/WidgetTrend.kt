package app.yoshisumi.kakushi

internal const val OVERVIEW_INTERVAL_MS = 1_000L
internal const val OVERVIEW_TTL_MS = 2 * OVERVIEW_INTERVAL_MS

internal class WidgetTrend private constructor(val points: List<Point>) {
    data class Point(val time: Long, val value: Long)

    fun isFresh(now: Long): Boolean =
        points.isNotEmpty() && now - points.last().time in 0L until OVERVIEW_TTL_MS

    fun append(now: Long, value: Long?): WidgetTrend {
        if (points.isNotEmpty() && now < points.last().time) return this
        if (value == null || value < 0) return Empty
        if (points.isNotEmpty() && now == points.last().time) return this
        val history = if (isFresh(now)) points else emptyList()
        return WidgetTrend(buildList {
            if (history.size == 36) addAll(history.subList(1, history.size)) else addAll(history)
            add(Point(now, value))
        })
    }

    companion object {
        val Empty = WidgetTrend(emptyList())
    }
}
