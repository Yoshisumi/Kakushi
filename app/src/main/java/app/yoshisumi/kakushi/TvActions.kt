package app.yoshisumi.kakushi

import android.content.Context
import android.text.format.Formatter
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

// Drop a local detail sheet when its target changes or a system/approval
// prompt takes over. No detail text belongs in saved instance state.
@Composable
internal fun HomeActivity.rememberTvInfo(vararg targets: Any?): (String) -> Unit {
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val approval by DeviceHost.gate.approval.collectAsStateWithLifecycle()
    val available = resumed && approval == null && state.notice == null
    var message by remember(available, *targets) { mutableStateOf<String?>(null) }
    message?.let { TvConfirm(it, null) { message = null } }
    return { if (available) message = it }
}

internal fun Context.tvProfileInfo(profile: ProfileInfo, reason: String?): String {
    val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, resources.configuration.locales[0])
    fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)
    return buildList {
        add(profile.name)
        if (profile.active) add(getString(R.string.p_selected))
        add(if (profile.composited) getString(R.string.compose_profile) else profile.host ?: getString(R.string.p_local))
        add("${dates.format(Date(profile.updated))} · ${size(profile.bytes)}")
        if (profile.minutes > 0 && !profile.encrypted) add(getString(R.string.p_interval, profile.minutes))
        if (profile.edited) add(getString(R.string.p_paused))
        profile.subscriptionUsage?.let { usage ->
            if (usage.usedBytes > 0 || usage.total > 0)
                add("↑ ${size(usage.upload)}  ↓ ${size(usage.download)}" +
                    if (usage.total > 0) " / ${size(usage.total)}" else "")
            if (usage.expires > 0) add(getString(R.string.p_expiry, dates.format(Date(usage.expires))))
        }
        if (reason != null) add(reason)
    }.joinToString("\n")
}

// A long press explicitly asks for the current member instead of the
// last row visited. Never use a missing selection's fallback route.
internal fun TvNavigation.locateTvMember(group: Group) {
    val member = group.selectedMember?.takeIf { it.isNotBlank() } ?: return
    open(TvSection.Groups, group)
    rememberRow("node:$member", 0)
}

// Automatic groups can be tested without enabling manual selection.
// A failed refresh leaves the old membership available for reading only.
internal fun Dashboard.canProbeTvNode(
    session: Long, owner: OverviewWidgetCache, group: Group, open: Group?,
    page: TvNodePage, snapshot: TvNodeSnapshot,
) = running && sessionId == session && overviewCache === owner && groupsLoaded && !groupsFailed &&
    open != null && open.title == group.title && open.type == group.type && page.canSelect(snapshot) &&
    groups.any { it.title == group.title && it.type == group.type }

internal fun tvProbeDelay(reply: JSONObject): Int? {
    if (reply.has("error")) return null
    val delays = reply.optJSONArray("delays") ?: return null
    return (delays.opt(0) as? Int)?.takeIf { delays.length() == 1 && it >= 0 }
}

@Composable
internal fun HomeActivity.TvNodeProbe(group: Group, node: String, current: () -> Boolean, close: () -> Unit) {
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    if (!resumed || !current() || state.notice != null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val title = getString(R.string.inspect_test, tvReadableTitle(node))
    var result by remember(node) { mutableStateOf<String?>(null) }
    // Closing the sheet or losing the page cancels the Binder request. A
    // resumed page must not automatically replay a user-initiated network test.
    LaunchedEffect(node) {
        fun valid() = lifecycle.currentState == Lifecycle.State.RESUMED && current() && state.notice == null
        if (!valid()) return@LaunchedEffect
        val settings = applicationContext.readProbeSettings()
        ensureActive()
        if (!valid()) return@LaunchedEffect
        if (settings == null) {
            result = getString(R.string.probe_error)
            return@LaunchedEffect
        }
        val args = JSONObject().put("kind", "Group").put("name", group.title).put("nodes", JSONArray().put(node))
        val ms = try {
            tvProbeDelay(proxy.inspect("inspectDelay", settings.applyTo(args)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        ensureActive()
        if (!valid()) return@LaunchedEffect
        result = when (ms) {
            null -> getString(R.string.inspect_failed)
            0 -> getString(R.string.inspect_unreachable)
            else -> "$ms ms"
        }
        if (ms != null) proxy.reloadGroups()
    }
    TvConfirm("$title\n${result ?: getString(R.string.checking)}", null) { close() }
}
