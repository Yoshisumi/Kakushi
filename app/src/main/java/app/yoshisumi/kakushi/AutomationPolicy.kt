package app.yoshisumi.kakushi

import java.net.URI
import java.net.URLDecoder

internal enum class AutomationCommand(val action: String) {
    Start("app.yoshisumi.kakushi.action.START_CLASH"),
    Stop("app.yoshisumi.kakushi.action.STOP_CLASH"),
    Toggle("app.yoshisumi.kakushi.action.TOGGLE_CLASH"),
}

internal const val STOP = "app.yoshisumi.kakushi.STOP"
internal const val TOGGLE = "app.yoshisumi.kakushi.TOGGLE"

// PendingIntent matching ignores extras. Put the session in the private
// broadcast action so a delayed tap can only stop the indicated session.
internal fun notificationStopAction(session: Long) = "$STOP.$session"
internal fun notificationStopTarget(action: String?): Long? =
    action?.substringAfterLast('.')?.toLongOrNull()?.takeIf { it > 0 && action == notificationStopAction(it) }

internal fun serviceCommand(action: String?, phase: String) = when (action) {
    null -> AutomationCommand.Start
    STOP -> AutomationCommand.Stop
    TOGGLE -> AutomationCommand.Toggle
    else -> null
}?.resolve(phase)

// Older releases wrote PID:phase. A real start now persists the service
// generation too; a read-only BIND_AUTO_CREATE never changes this record.
internal class AutomationPhase(val pid: Int, val session: Long, val phase: String)

internal fun automationPhase(record: String): AutomationPhase? {
    val fields = record.split(':', limit = 4)
    if (fields.size !in 2..3) return null
    val pid = fields[0].toIntOrNull()?.takeIf { it > 0 } ?: return null
    val session = if (fields.size == 2) 0L else fields[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
    val phase = fields.last()
    if (phase !in listOf("idle", "starting", "running", "stopping")) return null
    return AutomationPhase(pid, session, phase)
}

// null: process list unavailable. Zero: no service process. A saved PID alone
// is not enough to mark a tunnel active after a crash or reboot.
internal fun tilePhase(record: String, servicePid: Int?): String {
    if (servicePid == null) return "checking"
    if (servicePid == 0) return "idle"
    val saved = automationPhase(record) ?: return "checking"
    return if (saved.pid == servicePid) saved.phase else "idle"
}

internal fun externalCommand(allowed: Boolean, action: String?, hasData: Boolean): AutomationCommand? {
    if (!allowed || hasData) return null
    return AutomationCommand.entries.firstOrNull { it.action == action }
}

// Static launcher shortcuts are sent as the publishing app, never via the
// exported automation component. Do not interpret external control actions.
internal fun shortcutCommand(action: String?, hasData: Boolean): AutomationCommand? =
    if (hasData) null else when (action) {
        "app.yoshisumi.kakushi.shortcut.START" -> AutomationCommand.Start
        "app.yoshisumi.kakushi.shortcut.STOP" -> AutomationCommand.Stop
        "app.yoshisumi.kakushi.shortcut.TOGGLE" -> AutomationCommand.Toggle
        else -> null
    }

// Do not turn a repeated Start into a disconnect, or queue another start during shutdown.
internal fun AutomationCommand.resolve(phase: String): AutomationCommand? = when (phase) {
    "idle" -> AutomationCommand.Start.takeUnless { this == AutomationCommand.Stop }
    "running", "starting" -> AutomationCommand.Stop.takeUnless { this == AutomationCommand.Start }
    else -> null
}

// A positive, PID-checked active reading may narrow a toggle to STOP only.
// All other toggles still require startup preflight and live service resolution.
internal fun AutomationCommand.stopOnly(phase: String?) =
    this == AutomationCommand.Stop ||
        (this == AutomationCommand.Toggle && (phase == "running" || phase == "starting"))

// Keep the URL out of generated toString(), saved state, labels and exception messages.
internal class AutomationLink(val url: String, val host: String, val origin: String)

internal fun parseAutomationLink(raw: String?): AutomationLink? {
    if (raw == null || raw.length !in 1..16384) return null
    return try {
        val outer = URI(raw)
        if (outer.scheme !in setOf("clash", "clashmeta") || outer.rawAuthority != "install-config" ||
            outer.rawPath !in setOf("", "/") || outer.rawFragment != null) return null
        val query = outer.rawQuery ?: return null
        // Match Android URI parameters while preserving literal '+' in signed URLs.
        fun decode(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        val parameter = query.splitToSequence('&').singleOrNull {
            decode(it.substringBefore('=')) == "url"
        } ?: return null
        val url = decode(parameter.substringAfter('=', ""))
        if (url.any { it.isISOControl() || it == '\uFFFD' || it == '\\' }) return null
        val target = URI(url)
        val host = target.host ?: return null
        if (!target.scheme.equals("https", true) || target.rawUserInfo != null ||
            target.rawFragment != null || host.isBlank() || '%' in host ||
            (target.port != -1 && target.port !in 1..65535)) return null
        val origin = host + if (target.port == -1) "" else ":${target.port}"
        if (target.rawAuthority != origin) return null
        // Untrusted name/type/update-interval fields cannot select a file, a title or a schedule.
        AutomationLink(url, host, origin)
    } catch (_: Exception) {
        null
    }
}
