package app.yoshisumi.kakushi

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class LogReading { Live, Automatic, Manual }

internal fun logReading(hasRows: Boolean, manual: Boolean, away: Boolean, scrolling: Boolean): LogReading =
    when {
        // A restored scroll position or pause flag can precede the first snapshot.
        !hasRows -> LogReading.Live
        manual -> LogReading.Manual
        away || scrolling -> LogReading.Automatic
        else -> LogReading.Live
    }

internal data class InspectLine(val time: Long, val level: String, val text: String)

internal fun inspectFilter(lines: List<InspectLine>, level: String, query: String): List<InspectLine> {
    val terms = SearchTerms(query)
    return lines.filter { (level.isEmpty() || it.level == level) && (terms.isEmpty || terms.matches(it.text, it.level)) }
}

private fun reportTime() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.ROOT)

internal fun InspectLine.copyText(format: SimpleDateFormat = reportTime()): String =
    "${format.format(Date(time))} [$level] $text"

internal fun inspectReport(lines: List<InspectLine>): String {
    val format = reportTime()
    return lines.asReversed().joinToString("\n", postfix = "\n") { it.copyText(format) }
}
