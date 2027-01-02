package app.yoshisumi.kakushi

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import org.json.JSONArray
import org.json.JSONObject

// One request, one service lifetime. Neither idle nor Binder death proves
// that a previous Root routing lease was successfully removed.
internal class RestartTicket(private val session: Long) {
    private val result = CompletableDeferred<Boolean>()
    var cancelled = false
        private set
    fun complete(id: Long, clean: Boolean) {
        if (id == session) result.complete(clean)
    }
    fun cancel(target: Long? = null) {
        if (target != null && target != session) return
        cancelled = true
        result.complete(false)
    }
    suspend fun confirmed() = result.await() && !cancelled
}

// Compare the actual launch snapshot with committed settings, including edits
// made while the UI was unbound. Only the digest goes over the private Binder.
internal class ConnectionSettings(
    val routing: NetworkSettings,
    val core: CoreOptions,
    val overrides: JSONObject,
    val wifi: WifiPolicy?,
    val speeds: Boolean,
) {
    fun stamp(revision: String, sdk: Int): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun field(value: Any) {
            val bytes = value.toString().encodeToByteArray()
            hash.update(bytes.size.toString().encodeToByteArray())
            hash.update(':'.code.toByte())
            hash.update(bytes)
        }
        field(revision)
        field(speeds)
        // Top-level fields are independent. Preserve the order of nested DNS
        // policy maps where the first match is significant.
        overrides.keys().asSequence().sorted().forEach { key ->
            field(key)
            field(JSONArray().put(overrides.get(key)))
        }
        field(core.kernel.id)
        field(core.closeOnSwitch)
        with(routing) {
            field(routeSystemTraffic)
            if (routeSystemTraffic) {
                field(captureMode)
                field(ipv6)
                field(bypassLan)
                field(dnsHijacking)
                field(mode)
                packages.sorted().forEach(::field)
                if (useRoot) field(proxyRcsVoWifi)
                if (useVpn) {
                    field(core.mtu)
                    field(core.congestion)
                    field(allowBypass)
                    if (sdk >= 29) {
                        field(metered)
                        field(proxyPort(overrides.optInt("mixed-port", 0)) ?: 0)
                    }
                }
                if (wifi?.enabled == true) {
                    field("wifi")
                    field(wifi.connected)
                    field(wifi.disconnected)
                    field(wifi.logging)
                    if (wifi.connected && wifi.match) {
                        field(wifi.allowList)
                        wifi.ssids.toSortedSet().forEach { field("s:$it") }
                        wifi.bssids.map { it.lowercase() }.toSortedSet().forEach { field("b:$it") }
                    }
                }
            }
        }
        return hash.digest().toHexString()
    }

    fun checkBeforeStop(own: Int, installed: (String) -> Int?) {
        if (!routing.routeSystemTraffic) {
            if (listOf("mixed-port", "port", "socks-port").none { overrides.optInt(it) in 1024..65535 })
                throw CoreFailure("local")
        } else if (routing.mode == AccessMode.ALLOW && routing.packages.none { name ->
                val id = installed(name)
                id != null && id >= 0 && id != own
            }) throw CoreFailure("empty_access")
    }
}

// A refresh can advance a revision while only changing a quota or a label.
// Cache the content digest by immutable revision, not the profile itself.
private val yamlDigests = object : LinkedHashMap<String, String>(32, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 32
}

internal fun ProfileStore.launchInputs(): String = snapshot {
    val profiles = list()
    val active = profiles.single { it.active }
    fun content(p: ProfileInfo): String {
        val key = "${p.id}:${p.revision}"
        return yamlDigests.getOrPut(key) {
            val hash = MessageDigest.getInstance("SHA-256")
            resolve(p, CONFIG).inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            hash.digest().toHexString()
        }
    }
    buildString {
        append(content(active))
        composite(active)?.let { encoded ->
            for (source in ComposeProfilePlan.decode(encoded).sources)
                append(profiles.singleOrNull { it.id == source }?.let(::content) ?: "missing")
        }
        append(JSONArray(extraRules(active)))
        val manual = resolve(active, "").geoDatabases()
        append(manual)
        // Only global files not shadowed by this profile affect a restart.
        if (manual.size < geoFiles.size) {
            val global = globalGeoStore().installed()
            for (name in geoFiles) if (name !in manual) global[name]?.let { append(it) }
        }
    }
}

internal fun Context.preflightRestart(): NetworkSettings {
    val settings = connectionSettings()
    settings.checkBeforeStop(android.os.Process.myUid()) {
        try { packageManager.getPackageUid(it, 0) } catch (_: PackageManager.NameNotFoundException) { null }
    }
    return settings.routing
}

internal fun Context.connectionSettings(): ConnectionSettings {
    val routing = try { networkSettings() } catch (_: Exception) { throw CoreFailure("network_settings") }
    val core = try { coreFile().read() } catch (_: Exception) { throw CoreFailure("core_settings") }
    val overrides = try { readOverrides() } catch (_: Exception) { throw CoreFailure("overrides") }
    val wifi = try { if (routing.routeSystemTraffic) readWifiPolicy(routing.useVpn) else null }
        catch (_: Exception) { throw CoreFailure("network_settings") }
    return ConnectionSettings(routing, core, overrides, wifi, File(noBackupFilesDir, "traffic-notification").isFile)
}

// One reminder and one timeout for the service session, not for each window.
// Keep the last effective digest after timeout: opening another page or
// changing presentation settings must not replay the same reminder.
internal class RestartReminder {
    private var last: String? = null
    private var timeout: Job? = null
    var visible by mutableStateOf(false)
        private set

    fun update(scope: CoroutineScope, applied: String, actual: String, durationMs: Long) {
        if (actual == last) return
        last = actual
        timeout?.cancel()
        visible = actual != applied
        timeout = if (!visible || durationMs == Long.MAX_VALUE) null else scope.launch {
            delay(durationMs)
            visible = false
        }
    }

    fun clear() {
        timeout?.cancel()
        timeout = null
        last = null
        visible = false
    }
}

private fun Context.reminderDuration(): Long {
    val manager = getSystemService(AccessibilityManager::class.java) ?: return 10_000
    if (Build.VERSION.SDK_INT >= 29) return manager.getRecommendedTimeoutMillis(10_000,
        AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
    return if (manager.isTouchExplorationEnabled) Long.MAX_VALUE else 10_000
}

internal fun CoroutineScope.watchRestartSettings(app: Context, state: Dashboard) = launch {
    val sessions = snapshotFlow {
        if (state.running && state.appliedSettings.isNotEmpty()) state.sessionId to state.appliedSettings else null
    }
    combine(sessions, routingWrites.changes, ProfileStore.changes) { session, _, _ -> session }
        .collectLatest { session ->
            val (id, applied) = session ?: return@collectLatest
            val actual = withContext(Dispatchers.IO) {
                runCatching {
                    val store = app.profileStore()
                    store.snapshot {
                        app.connectionSettings().stamp(store.launchInputs(), Build.VERSION.SDK_INT)
                    }
                }.getOrNull()
            } ?: return@collectLatest
            if (state.running && id == state.sessionId && applied == state.appliedSettings)
                state.reminder.update(this@watchRestartSettings, applied, actual, app.reminderDuration())
        }
}

internal val Dashboard.showRestart get() = reminder.visible && (running || phase == "checking")

// Only presentation belongs to a window. A gesture owns its handoff until
// commit or cancellation even if the shared timeout expires mid-swipe.
internal class RestartOverlay {
    var heightPx by mutableIntStateOf(0)
    var back by mutableStateOf<(() -> Unit)?>(null)
    private class Gesture(val visible: Boolean)
    private var gesture by mutableStateOf<Gesture?>(null)
    val onScreen by derivedStateOf { heightPx > 0 }
    val swiping get() = gesture != null

    fun pinned(visible: Boolean) = visible || onScreen || swiping
    fun handlesBack(visible: Boolean, imeVisible: Boolean, toHome: Boolean = false) =
        swiping || (!imeVisible && (toHome || pinned(visible)) && back != null)

    fun displayed(visible: Boolean) = gesture?.visible ?: visible
    fun begin(visible: Boolean): Any = Gesture(displayed(visible)).also { gesture = it }
    fun owns(token: Any) = gesture === token
    fun cancel() { gesture = null }

    fun end(token: Any, commit: Boolean): Boolean {
        if (!owns(token)) return false
        try {
            // Consult the current page, including any newly dirty editor.
            // finish() must still see the gesture when choosing its transition.
            if (commit) back?.invoke()
        } finally {
            gesture = null
        }
        return true
    }
}

@Composable
private fun restartAction(activity: KakushiActivity): () -> Unit {
    val state = activity.state
    val id = state.sessionId
    val haptics = LocalHapticFeedback.current
    return {
        if (activity.lifecycle.currentState == Lifecycle.State.RESUMED && !activity.isFinishing &&
            !activity.restartOverlay.swiping && state.reminder.visible && state.sessionId == id &&
            state.running && state.canEditSettings) {
            haptics.step()
            activity.restartConnection(id)
        }
    }
}

@Composable
internal fun HeaderRestart() {
    if (!LocalPageLayout.current.restartInHeader) return
    val activity = LocalActivity.current as? KakushiActivity ?: return
    val state = activity.state
    if (activity.restartOverlay.displayed(state.showRestart)) {
        Action(stringResource(R.string.net_changed) + " · " + stringResource(R.string.net_restart),
            ImageVector.vectorResource(R.drawable.connection_restart),
            state.showRestart && state.running && state.canEditSettings, restartAction(activity))
    }
}

@Composable
internal fun RestartBar(activity: KakushiActivity) {
    val state = activity.state
    val restart = restartAction(activity)
    BottomBarMotion(activity.restartOverlay.displayed(state.showRestart)) {
        val message = stringResource(R.string.net_changed)
        val action = stringResource(R.string.net_restart)
        val measurer = rememberTextMeasurer()
        val body = MaterialTheme.typography.bodyMedium
        val label = MaterialTheme.typography.labelLarge
        val textWidth = remember(measurer, message, body, action, label) {
            measurer.measure(message, body, softWrap = false).size.width +
                measurer.measure(action, label, softWrap = false).size.width
        }
        BoxWithConstraints {
            val stack = textWidth + with(LocalDensity.current) { 64.dp.roundToPx() } > constraints.maxWidth
            Snackbar(Modifier.padding(vertical = 8.dp), actionOnNewLine = stack, action = {
                TextButton(onClick = restart, enabled = state.showRestart && state.running && state.canEditSettings,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.inversePrimary,
                        disabledContentColor = MaterialTheme.colorScheme.inversePrimary.copy(alpha = .6f),
                    )) {
                    Text(action)
                }
            }) { Text(message) }
        }
    }
}
