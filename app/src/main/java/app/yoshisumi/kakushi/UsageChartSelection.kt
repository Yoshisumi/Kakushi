package app.yoshisumi.kakushi

import kotlin.math.abs
import kotlin.math.roundToInt

// Accessibility reserves position zero for the period total.
internal fun usageProgressIndex(progress: Float, count: Int): Int =
    if (progress.isNaN()) -1 else progress.roundToInt().coerceIn(0, count) - 1

internal class UsageChartGesture(
    private val count: Int,
    private val width: Int,
    private val startX: Float,
    private val startY: Float,
    private val slop: Float,
) {
    private fun index(x: Float) =
        (x * count / width.coerceAtLeast(1)).toInt().coerceIn(0, count - 1)

    var bar = index(startX)
        private set
    var dragging = false
        private set
    private var lastTick: Long? = null

    // Vertical wins a tie. Once horizontal wins, keep tracking outside the plot.
    fun move(x: Float, y: Float, time: Long, tick: () -> Unit): Boolean {
        if (!dragging) {
            val dx = abs(x - startX)
            val dy = abs(y - startY)
            if (maxOf(dx, dy) < slop) return true
            if (dy >= dx) return false
            dragging = true
        }
        val next = index(x)
        if (next != bar) {
            bar = next
            if (lastTick?.let { time - it >= 60 } != false) {
                lastTick = time
                tick()
            }
        }
        return true
    }

    fun release(previous: Int, held: Boolean) =
        if (!dragging && !held && previous == bar) -1 else bar
}
