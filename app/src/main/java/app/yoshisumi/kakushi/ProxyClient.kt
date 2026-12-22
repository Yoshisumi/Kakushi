package app.yoshisumi.kakushi

import android.content.*
import android.os.*
import android.view.ViewConfiguration
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import org.json.JSONObject

internal data class Group(
    val title: String, val selected: String,
    val type: String = "Selector", val selectable: Boolean = true,
    val selectionMissing: Boolean = false,
) {
    constructor(row: JSONObject) : this(
        row.getString("name"), row.optString("now"), row.getString("type"),
        row.getBoolean("selectable"), row.optBoolean("selectionMissing", false),
    )

    // A missing selection reports the guard's effective name, not a checked member.
    val selectedMember: String? get() = if (selectionMissing) null else selected
}

// Compare taps to the most recent intent, not an older rendered check mark.
// A successful reply still precedes the subsequent group snapshot.
internal class GroupIntents {
    private class Choice(val node: String, val request: Int, var accepted: Boolean = false)
    private val choices = mutableMapOf<String, Choice>()

    fun request(group: Group, node: String, id: Int): Boolean {
        if (!group.selectable || node == (choices[group.title]?.node ?: group.selectedMember)) return false
        choices[group.title] = Choice(node, id)
        return true
    }

    fun reply(id: Int, success: Boolean) {
        val entry = choices.entries.firstOrNull { it.value.request == id } ?: return
        if (success) entry.value.accepted = true else choices.remove(entry.key)
    }

    fun refreshed() {
        choices.values.removeAll { it.accepted }
    }

    fun clear() = choices.clear()
}

internal sealed interface GroupDestination {
    data object Waiting : GroupDestination
    data object Close : GroupDestination
    data class Ready(val group: Group) : GroupDestination
}

internal fun groupDestination(
    title: String, phase: String, groupsLoaded: Boolean, groups: List<Group>,
): GroupDestination = when {
    phase == "idle" -> GroupDestination.Close
    phase != "running" || !groupsLoaded -> GroupDestination.Waiting
    else -> groups.firstOrNull { it.title == title }?.let { GroupDestination.Ready(it) }
        ?: GroupDestination.Close
}

// Each distinct pending error owns one feedback event, even if the Activity
// rotates or two resumed windows briefly share the same service report.
internal class ServiceNotice(val message: Int, val report: FailureReport? = null) {
    private var notified = false

    fun claimFeedback(): Boolean {
        if (notified) return false
        notified = true
        return true
    }
}

// A report can arrive over Messenger and again from disk, in either order.
private class PendingReport {
    var notice by mutableStateOf<ServiceNotice?>(null)
        private set
    private var dismissed: FailureReport? = null

    fun offer(report: FailureReport) {
        if (report != dismissed && report != notice?.report) notice = ServiceNotice(report.message, report)
    }

    fun clear(acknowledged: Boolean = false) {
        if (acknowledged) dismissed = notice?.report
        notice = null
    }
}

// Bind the action to what was drawn. A status change during a press must
// never turn a resume into a disconnect or a fresh start.
internal data class HomeControl(
    val session: Long, val phase: String, val pause: Long, val add: Boolean, val profileVersion: Long? = null,
) {
    val resume get() = phase == "running" && pause != 0L
    val stop get() = phase == "starting" || phase == "running" && !resume
    val description get() = when {
        resume -> R.string.wifi_resume
        stop -> R.string.stop
        add -> R.string.import_profile
        else -> R.string.start
    }
}

internal class Dashboard(private val acknowledge: (FailureReport) -> Unit = {}) {
    var sessionId by mutableLongStateOf(0L)
        private set
    var appliedSettings by mutableStateOf("")
    val reminder = RestartReminder()
    private var pauseId by mutableLongStateOf(0L)
    val homeControl get() = homeControlAt(ProfileStore.changes.value)
    // An edit or a same-name selection during a held press invalidates Start.
    // An append must not invalidate Stop or Resume on a running session.
    fun homeControlAt(version: Long) = HomeControl(sessionId, phase, pauseId, idle && profile == null,
        version.takeIf { idle && profile != null })
    fun canPress(control: HomeControl) = control == homeControl && !importing && !preparing &&
        (running || phase == "starting" || idle && !readingProfile && !stopRebind)
    fun reserveResume(control: HomeControl): Boolean {
        if (!control.resume || !canPress(control)) return false
        preparing = true
        return true
    }

    private var stopSessionId by mutableLongStateOf(-1L)
    // One immediate rebind for an expected service exit. The Binder can
    // die before the stopping reply, or after the final idle reply.
    private var stopRebind by mutableStateOf(false)
    fun stopSent(target: Long?) {
        if (sessionId != 0L && (target == null || target == sessionId) && (running || phase == "starting"))
            stopRebind = true
    }

    fun takeStopRebind(): Boolean = stopRebind.also { stopRebind = false }

    private var lastStatusError: Int? = null
    private val stopped = PendingReport()
    private val selection = PendingReport()
    private var transient by mutableStateOf<ServiceNotice?>(null)
    var overviewCache by mutableStateOf(OverviewWidgetCache())
        private set
    private var currentPhase by mutableStateOf("checking")
    var phase: String
        get() = currentPhase
        set(value) {
            if (value != "running") clearCounters()
            if (value != "running" && value != "checking") {
                lastStatusError = null
                reminder.clear()
            }
            currentPhase = value
        }
    fun clearGroups() {
        groupsLoaded = false
        groupsFailed = false
        groups = emptyList()
    }

    private fun clearCounters() {
        clearGroups()
        mode = ""
        up = 0L
        down = 0L
        upTotal = 0L
        downTotal = 0L
    }

    // "checking" also occurs on rotation or after a short background trip.
    // Keep the hidden overview and its sampling budget until the service
    // confirms whether this is still the same session.
    fun servicePhase(next: String, id: Long, pause: Long = 0L): Boolean {
        val changed = id != sessionId
        if (changed) stopRebind = false
        if (next == "stopping" && id != 0L) stopRebind = true
        pauseId = if (next == "running") pause else 0L
        if (next == "starting" || next == "running") stopped.clear()
        if (changed) {
            sessionId = id
            reminder.clear()
            appliedSettings = ""
            overviewCache = OverviewWidgetCache()
            lastStatusError = null
            clearCounters()
        }
        phase = next
        return changed
    }

    fun statusError(message: Int?) {
        if (message != null && message != lastStatusError) error = message
        lastStatusError = message
    }

    fun reportFailure(report: FailureReport) {
        // A selection warning still matters after a tile or shortcut has
        // started a new session. Other stop reasons belong to the old one.
        if (report.selection) selection.offer(report)
        else if (idle) {
            stopped.offer(report)
            // A complete start/stop can happen while no page is bound. Keep
            // the feedback token, but require confirmation from IPC or disk.
            if (stopped.notice?.report == report) stopSessionId = sessionId
        }
    }
    var up by mutableLongStateOf(0L)
    var down by mutableLongStateOf(0L)
    var upTotal by mutableLongStateOf(0L)
    var downTotal by mutableLongStateOf(0L)
    var mode by mutableStateOf("")
    var groups by mutableStateOf<List<Group>>(emptyList())
    var groupsLoaded by mutableStateOf(false)
    var groupsFailed by mutableStateOf(false)
    var profile by mutableStateOf<String?>(null)
    val notice get() = transient ?: (if (idle && stopSessionId == sessionId) stopped.notice else null)
        ?: selection.notice
    var error: Int?
        get() = notice?.message
        set(value) {
            if (transient?.message != value) transient = value?.let(::ServiceNotice)
        }
    fun dismiss(current: ServiceNotice) {
        if (notice !== current) return
        val report = current.report
        if (report == null) {
            transient = null
        } else {
            (if (report.selection) selection else stopped).clear(acknowledged = true)
            acknowledge(report)
        }
    }
    var importing by mutableStateOf(false)
    // An ADD_ONLY transfer does not own the running session. A TV must
    // still be able to stop that exact session during a slow download.
    var appendSession by mutableStateOf<Long?>(null)
    var preparing by mutableStateOf(false)
    var readingProfile by mutableStateOf(false)
    val running get() = phase == "running"
    val idle get() = phase == "idle"
    val canEditSettings get() = (idle || running) && !importing && !preparing
    val readyForProfileWrite get() = idle && !importing && !preparing
    val importMode get() = when {
        running -> ImportMode.ADD_ONLY
        idle -> ImportMode.SELECT
        else -> null
    }
    val readyForImport get() = importMode != null && !importing && !preparing

    // A window with its own completion UI must not read or overwrite another
    // window's transient error. Only the import reservation is shared.
    fun loadProfile(
        scope: CoroutineScope, completed: ((Boolean) -> Unit)?, addOnly: Boolean = false,
        read: (ImportMode) -> String,
    ) {
        // OpenDocument can return after another window has started an import
        // or a connection, but also before the first service reply on rebind.
        val rejection = when {
            importing || preparing -> R.string.import_busy
            importMode == null && phase != "checking" -> R.string.p_disconnect
            else -> null
        }
        if (rejection != null) {
            if (completed == null) error = rejection else completed(false)
            return
        }
        // Reserve synchronously. Even an already-cancelled owner must enter
        // finally and report failure instead of leaving the client busy.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            importing = true
            var success = false
            try {
                ensureActive()
                if (completed == null) error = null
                // Resolve a returning picker after rebind. Once confirmed
                // online, even a disconnect during IO must not select the import.
                awaitProfilePhase()
                if (preparing) throw ProfileBusy()
                val current = importMode ?: throw ProfileBusy()
                val mode = if (addOnly) ImportMode.ADD_ONLY else current
                val label = withContext(Dispatchers.IO) { read(mode) }
                if (mode == ImportMode.SELECT) profile = label
                success = true
            } catch (_: TimeoutCancellationException) {
                if (completed == null) error = R.string.no_service
            } catch (e: CancellationException) {
                throw e
            } catch (_: ProfileBusy) {
                if (completed == null) error = R.string.p_disconnect
            } catch (_: EncryptedProfile) {
                if (completed == null) error = R.string.concord_encrypted
            } catch (_: Exception) {
                if (completed == null) error = R.string.import_failed
            } finally {
                importing = false
                completed?.invoke(success)
            }
        }
    }
}

// Started activities can overlap during a back gesture or a window transition.
// Keep the shared service binding, but only fetch groups for actual consumers.
internal class PageVisibility(private val onGroupsHidden: () -> Unit = {}) {
    private var pages = 0
    private var groupPages = 0
    val visible get() = pages > 0
    val needsGroups get() = groupPages > 0

    fun start(groups: Boolean) {
        pages++
        if (groups) groupPages++
    }

    fun stop(groups: Boolean) {
        pages--
        if (groups && --groupPages == 0) onGroupsHidden()
    }
}

internal fun inspectionTimeout(action: String, args: JSONObject): Long =
    if (action == "inspectOverview" && args.optBoolean("summary")) OVERVIEW_TTL_MS else 65_000L

// The service replies to a single Messenger. Share one binding during the
// overlap between outgoing/incoming activities, including cancelled gestures.
internal class ProxyClient(private val context: Context) : ServiceConnection {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val state = Dashboard { report ->
        scope.launch(Dispatchers.IO) { runCatching { ServiceFailure(context.noBackupFilesDir).acknowledge(report) } }
    }
    private var settingsWatch: Job? = null
    private var remote: Messenger? = null
    private var bound = false
    private var refresh: Job? = null
    private var resumeRequest: Job? = null
    private var failureRequest: Job? = null
    private var profileRequest: Job? = null
    private var groupRequest: Job? = null
    private val pages = PageVisibility {
        groupRequest?.cancel()
        groupRequest = null
        state.clearGroups()
    }
    private var sequence = 0
    private var observedSession = 0L
    private var observedRunning = false
    private val pending = mutableMapOf<Int, CompletableDeferred<JSONObject>>()
    private val activeProbes = mutableSetOf<Int>()
    private val selections = GroupIntents()
    private var replies: Messenger? = null

    // New binding, new reply channel. The underlying IBinder may still be
    // the same after rotation, but an old STATUS must not revive a session.
    private fun repliesFor(owner: Messenger) = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (!bound || remote !== owner) return@Handler true
        if (message.what == INSPECT) {
            // A cancelled back preview can leave a large Binder page in flight.
            // Do not even unpack its Bundle if the consumer has already gone.
            val waiter = pending.remove(message.arg1) ?: return@Handler true
            activeProbes.remove(message.arg1)
            val data = message.data.getString("data") ?: "{}"
            scope.launch(Dispatchers.Default) {
                if (waiter.isActive) {
                    val result = try { JSONObject(data) } catch (_: Exception) { JSONObject().put("error", "failed") }
                    waiter.complete(result)
                }
            }
            return@Handler true
        }
        val result = JSONObject(message.data.getString("data") ?: "{}")
        val wasRunning = state.running
        val session = result.optLong("session")
        val changed = state.servicePhase(result.optString("phase", "idle"), session, result.optLong("pause"))
        if (state.running && result.has("applied")) {
            state.appliedSettings = result.getString("applied")
        }
        if (changed || !state.running) selections.clear()
        if (state.running || state.idle) {
            // The other process may have refreshed a combined YAML and
            // advanced its revision. Do not rebase any open drafts.
            if (observedSession != 0L && (observedSession != session || observedRunning != state.running))
                ProfileStore.changes.update { it + 1 }
            observedSession = session
            observedRunning = state.running
        }
        val failure = if (result.has("error")) serviceError(result.getString("error")) else null
        if (message.what == SELECT) {
            selections.reply(message.arg1, failure == null)
            // Even an error can follow a successful selection (e.g. closing
            // old connections failed). Always reconcile with the live core.
            if (state.running && failure != null) reloadGroups()
        }
        if (message.what == STATUS && state.running) {
            state.overviewCache.today.received(message.arg1, result, SystemClock.elapsedRealtime())
            state.statusError(failure)
        }
        else if (failure != null) {
            if (state.idle && result.has("failureAt")) state.reportFailure(FailureReport(result.getLong("failureAt"), failure))
            else state.error = failure
        }
        if (state.running && failure == null) {
            val missing = pages.needsGroups && !state.groupsLoaded && !state.groupsFailed && groupRequest?.isActive != true
            if (!wasRunning || changed || missing || message.what == SELECT) reloadGroups()
            if (result.has("mode")) {
                state.mode = result.getString("mode")
                state.up = result.getLong("up")
                state.down = result.getLong("down")
                result.usageTotals()?.let {
                    state.upTotal = it.up
                    state.downTotal = it.down
                }
            }
        }
        if (state.idle || state.running && (!wasRunning || changed)) {
            failureRequest?.cancel()
            failureRequest = scope.launch {
                val reports = withContext(Dispatchers.IO) {
                    runCatching { ServiceFailure(context.noBackupFilesDir).reports() }.getOrDefault(emptyList())
                }
                reports.forEach(state::reportFailure)
            }
        }
        if (!state.running) groupRequest?.cancel()
        true
    })

    fun refreshProfile() {
        profileRequest?.cancel()
        profileRequest = scope.launch {
            state.readingProfile = true
            try {
                val previous = state.profile
                val label = withContext(Dispatchers.IO) { context.profileName() }
                if (!state.importing && previous == state.profile) state.profile = label
            } finally {
                if (isActive) state.readingProfile = false
            }
        }
    }

    fun load(
        completed: ((Boolean) -> Unit)? = null, addOnly: Boolean = false, block: ProfileImporter.() -> String,
    ) = state.loadProfile(scope, completed, addOnly) { mode -> ProfileImporter(context, mode).block() }

    fun startPage(needsGroups: Boolean) {
        val wasVisible = pages.visible
        val hadGroups = pages.needsGroups
        pages.start(needsGroups)
        if (!wasVisible) {
            bind()
            settingsWatch = scope.watchRestartSettings(context, state)
        }
        else if (!hadGroups && pages.needsGroups) reloadGroups()
    }

    // Hold a binding independently of the Activity. A final "idle" reply
    // from the dying process is *not* permission to send a new START.
    private var restartTicket: RestartTicket? = null
    fun cancelRestart(target: Long?) { restartTicket?.cancel(target) }
    fun stopSent(target: Long?) {
        if (bound && remote != null && pages.visible) state.stopSent(target)
    }

    fun restart(id: Long, routing: NetworkSettings) = scope.launch {
        val ticket = RestartTicket(id)
        restartTicket = ticket
        startPage(false)
        try {
            val (latest, active) = routingWrites.readForStart {
                context.preflightRestart() to (context.profileStore().list().singleOrNull { it.active }
                    ?: throw CoreFailure("profile"))
            }
            if (ticket.cancelled || latest != routing || !state.running || state.sessionId != id) return@launch
            val service = checkNotNull(remote)
            // A separate, single-use reply survives onServiceDisconnected
            // being delivered before the last message on the old binding.
            val completion = Messenger(Handler(Looper.getMainLooper()) { result ->
                if (result.what == RESTART_STOP)
                    ticket.complete(result.data.getLong("session"), result.data.getBoolean("clean"))
                true
            })
            service.send(Message.obtain(null, RESTART_STOP).apply {
                replyTo = completion
                data = Bundle().apply { putLong("session", id) }
            })
            state.stopSent(id)
            val ready = withTimeout(22_000) {
                if (!ticket.confirmed()) return@withTimeout false
                snapshotFlow { state.sessionId to state.phase }.first { (next, phase) ->
                    next != id && next != 0L && phase != "checking"
                }
                true
            }
            if (!ready || !state.idle || state.importing || remote == null || remote?.binder == service.binder) return@launch
            val target = state.sessionId
            val unchanged = routingWrites.readForStart {
                context.lastStartedSession() == id && context.networkSettings() == routing
            }
            if (ticket.cancelled || !state.idle || state.sessionId != target ||
                remote == null || remote?.binder == service.binder) return@launch
            if (!unchanged) {
                context.automationMessage(R.string.canceled)
                return@launch
            }
            val intent = Intent(context, ProxyService::class.java).putExtra("language", currentLanguage(context))
                .putExtra(EXTRA_LOCAL_START, active.localStartKey(routing, target))
            checkNotNull(androidx.core.content.ContextCompat.startForegroundService(context, intent))
            state.phase = "starting"
        } catch (e: CoreFailure) {
            context.automationMessage(serviceError(e.reason))
        } catch (_: Exception) {
            context.automationMessage(R.string.no_service)
        } finally {
            if (restartTicket === ticket) restartTicket = null
            state.preparing = false
            stopPage(false)
        }
    }

    private fun bind(afterStop: Boolean = false) {
        state.phase = "checking"
        bound = context.bindService(Intent(context, ProxyService::class.java).setAction(CLIENT),
            this, Context.BIND_AUTO_CREATE)
        if (!bound) {
            // After a stop the old session's final idle reply cannot be
            // used as a start target if the replacement binding failed.
            if (!afterStop) state.phase = "idle"
            state.error = R.string.no_service
        }
    }

    fun stopPage(needsGroups: Boolean) {
        pages.stop(needsGroups)
        if (!pages.visible) {
            settingsWatch?.cancel()
            settingsWatch = null
            unbind()
        }
    }

    private fun unbind() {
        state.takeStopRebind()
        refresh?.cancel()
        failPending()
        remote = null
        replies = null
        if (bound) context.unbindService(this)
        bound = false
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!bound) return
        val service = Messenger(binder)
        remote = service
        replies = repliesFor(service)
        refresh?.cancel()
        refresh = scope.launch {
            send(STATUS)
            var ticks = 0
            while (isActive) {
                delay(OVERVIEW_INTERVAL_MS)
                if (!state.idle) send(STATUS, id = if (state.running) state.overviewCache.today.requestId else 0)
                if (state.running && pages.needsGroups && ++ticks % 15 == 0 && groupRequest?.isActive != true) reloadGroups()
            }
        }
    }

    override fun onBindingDied(name: ComponentName) {
        if (!bound) return
        unbind()
        if (pages.visible) bind()
    }

    override fun onServiceDisconnected(name: ComponentName) {
        if (!bound) return
        val stopped = state.takeStopRebind()
        if (pages.visible && stopped) {
            // AUTO_CREATE can back off after process death. Ask for a new
            // binding now, but still wait for its STATUS before allowing Start.
            unbind()
            bind(afterStop = true)
            return
        }
        refresh?.cancel()
        failPending()
        remote = null
        replies = null
        state.phase = "checking"
    }

    private fun failPending() {
        resumeRequest?.cancel()
        failureRequest?.cancel()
        groupRequest?.cancel()
        selections.clear()
        remote?.let { service -> activeProbes.forEach { cancelProbe(service, it) } }
        activeProbes.clear()
        val requests = pending.values.toList()
        pending.clear()
        requests.forEach { it.complete(JSONObject().put("error", "offline")) }
    }

    private fun cancelProbe(service: Messenger, id: Int) {
        try {
            service.send(Message.obtain(null, CANCEL_PROBE, id, 0).apply { replyTo = replies })
        } catch (_: RemoteException) { /* Service already gone. */ }
    }

    // Binder replies may arrive out of order or after a screen disappears.
    // Keep request IDs and waiters on the main dispatcher, never the Go worker.
    internal suspend fun inspect(action: String, args: JSONObject = JSONObject()): JSONObject =
        withContext(Dispatchers.Main.immediate) {
            val service = remote
            if (service == null || !state.running) return@withContext JSONObject().put("error", "offline")
            val id = ++sequence
            val waiter = CompletableDeferred<JSONObject>()
            pending[id] = waiter
            if (action == "inspectDelay") activeProbes.add(id)
            try {
                service.send(Message.obtain(null, INSPECT, id, 0).apply {
                    replyTo = replies
                    data = Bundle().apply {
                        putString("operation", action)
                        putString("args", args.toString())
                    }
                })
                withTimeoutOrNull(inspectionTimeout(action, args)) { waiter.await() }
                    ?: JSONObject().put("error", "timeout")
            } catch (_: RemoteException) {
                JSONObject().put("error", "offline")
            } finally {
                pending.remove(id)
                if (activeProbes.remove(id)) cancelProbe(service, id)
                waiter.cancel()
            }
        }

    fun reloadGroups() {
        if (!state.running || !pages.needsGroups) return
        groupRequest?.cancel()
        state.groupsFailed = false
        groupRequest = scope.launch {
            val rows = inspectAll("inspectGroups")
            if (!isActive || !state.running || !pages.needsGroups) return@launch
            if (rows == null) {
                // A failed page does not mean a group was removed. Only a
                // complete successful snapshot may close a restored activity.
                state.groupsFailed = !state.groupsLoaded
                return@launch
            }
            state.groups = rows.map { Group(it) }
            selections.refreshed()
            state.groupsLoaded = true
        }
    }

    private fun send(what: Int, args: Bundle = Bundle(), id: Int = 0) {
        val msg = Message.obtain(null, what, id, 0).apply { replyTo = replies; data = args }
        try { remote?.send(msg) } catch (_: RemoteException) { state.phase = "checking" }
    }

    fun resumeCapture(control: HomeControl) {
        val service = remote
        if (service == null) {
            state.error = R.string.no_service
            return
        }
        if (!state.reserveResume(control)) return
        resumeRequest = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                service.send(Message.obtain(null, RESUME_CAPTURE).apply {
                    replyTo = replies
                    data = Bundle().apply {
                        putLong("session", control.session)
                        putLong("pause", control.pause)
                    }
                })
                // Send immediately, but don't let the second tap of a double
                // tap hit Stop on a fast reply. An old STATUS is not an ack.
                delay(ViewConfiguration.getDoubleTapTimeout().toLong())
                withTimeout(45_000) { snapshotFlow { state.homeControl }.first { it != control } }
            } catch (_: RemoteException) {
                state.error = R.string.no_service
            } catch (_: TimeoutCancellationException) {
                state.error = R.string.no_service
            } finally {
                state.preparing = false
            }
        }
    }

    fun setMode(mode: String) {
        if (state.running) send(MODE, Bundle().apply { putString("mode", mode) })
    }

    fun select(group: Group, node: String) {
        if (remote == null || !state.running || !state.groupsLoaded) {
            state.error = R.string.no_service
            return
        }
        val id = ++sequence
        if (!selections.request(group, node, id)) return
        send(SELECT, Bundle().apply {
            putString("group", group.title)
            putString("node", node)
        }, id)
    }
}
