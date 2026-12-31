package app.yoshisumi.kakushi

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CompletableDeferred

internal const val EXTRA_LOCAL_START = "localStart"

// An explicit, unscoped STOP also cancels starts waiting for Android consent.
// No service has to be running for this to matter. Issue/stop/take run on Main;
// verification may read a previously issued permit from a worker thread.
internal class LocalStarts {
    class Permit {
        @Volatile var cancelled = false
            private set
        fun cancel() { cancelled = true }
    }

    var permit = Permit()
        private set
    private var next = System.nanoTime()
    private var handoff: Pair<String, LocalStart>? = null

    fun stop() {
        permit.cancel()
        permit = Permit()
        handoff = null
    }

    // A shortcut or tile passes only a unique action to the private Activity.
    // A late PendingIntent cannot consume a newer request or restore a profile.
    fun offer(start: LocalStart): String {
        start.checkSelection()
        val action = "app.yoshisumi.kakushi.action.CONSENT.${++next}"
        handoff = action to start
        return action
    }

    fun take(action: String?): LocalStart? {
        val (expected, start) = handoff ?: return null
        if (action != expected) return null
        handoff = null
        return start
    }
}

// The UI epoch covers the short span from drawing Start through the first
// read. A rebind while waiting for the system dialog can advance it without
// changing the selected profile; from then on use the exact identity below.
internal fun ProfileStore.localStart(version: Long?, lastLive: Long, permit: LocalStarts.Permit): LocalStart = snapshot {
    val selected = list().singleOrNull { it.active } ?: throw ProfileConflict()
    if (version != ProfileStore.changes.value || permit.cancelled) throw ProfileConflict()
    LocalStart(selected, ProfileStore.selectionGeneration, lastLive, permit)
}

// Only the UI process owns selectionGeneration. The service checks the
// durable identity and the capture method actually cleared by preflight.
internal class LocalStart(
    profile: ProfileInfo, private val generation: Long, private val lastLive: Long, private val permit: LocalStarts.Permit,
) {
    private val id = profile.id
    private val revision = profile.revision

    fun checkSelection() {
        if (permit.cancelled || generation != ProfileStore.selectionGeneration) throw ProfileConflict()
    }

    fun verify(store: ProfileStore, lastStarted: Long) {
        if (lastStarted != lastLive || !store.revision(id, revision).active) throw ProfileConflict()
        checkSelection()
    }

    fun key(routing: NetworkSettings, service: Long) = localStartKey(id, revision, routing, service)

    fun vpnKey(routing: NetworkSettings, service: Long): String {
        checkSelection()
        if (service == 0L || !routing.useVpn) throw ProfileConflict()
        return key(routing, service)
    }
}

// Bind to the receiving service *after* any permission UI. A read-only idle
// rebind may replace the service, but it never advances lastStartedSession.
private fun localStartKey(id: String, revision: String, routing: NetworkSettings, service: Long) =
    "$service:$id:$revision:${routing.routeSystemTraffic}:${routing.captureMode.name}"

internal fun ProfileInfo.localStartKey(routing: NetworkSettings, service: Long) =
    localStartKey(id, revision, routing, service)

internal class RestartConsent(
    val session: Long, private val routing: NetworkSettings, private val permit: LocalStarts.Permit,
) {
    fun matches(current: Long, actual: NetworkSettings) =
        !permit.cancelled && session == current && routing.useVpn && routing == actual
}

internal class LocalConsent : ViewModel() {
    // Permission-only pages do not retain an action to run after a grant.
    enum class LanRequest { Idle, Pending, Denied }
    var lanRequest by mutableStateOf(LanRequest.Idle)

    class GeoPrompt {
        val choice = GeoChoice()
        val result = CompletableDeferred<Boolean>()
        // A first-run choice has no Start. Only retain the exact request
        // captured before the document provider took over the foreground.
        var start: LocalStart? = null
    }
    var geoPrompt by mutableStateOf<GeoPrompt?>(null)
    fun finishGeo(prompt: GeoPrompt, ready: Boolean) {
        if (geoPrompt !== prompt || !prompt.result.complete(ready)) return
        if (prompt.start == null || !ready) geoPrompt = null
    }

    var pending: LocalStart? = null
    fun take() = pending.also { pending = null }
    var restart: RestartConsent? = null
    fun takeRestart() = restart.also { restart = null }
}
