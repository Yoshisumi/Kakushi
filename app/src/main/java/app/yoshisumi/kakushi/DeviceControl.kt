package app.yoshisumi.kakushi

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject

private fun controlError(code: String) = JSONObject().put("ok", false).put("error", code)
private fun accepted() = JSONObject().put("ok", true)

// Private Intent only: unlike controlId(), this must match across processes.
internal fun ProfileInfo.pairedStartKey(service: Long) = "$service:$id:$revision"

// A service-only process may have no Compose window driving snapshot apply
// notifications. Check local state only, under the enclosing command deadline.
internal suspend fun awaitDeviceControlState(ready: () -> Boolean) {
    while (!ready()) delay(50)
    currentCoroutineContext().ensureActive()
}

// Only the authenticated, serialized device endpoint calls this in the UI process.
// The listening service itself is never a Dashboard visibility owner.
internal suspend fun Context.handleDeviceCommand(request: JSONObject): JSONObject {
    val command = DeviceControlRequest.parse(request) ?: return controlError("invalid")
    val app = applicationContext as KakushiApp
    return try {
        withTimeoutOrNull(6_000) {
            withContext(Dispatchers.Main.immediate) {
                val proxy = app.proxy
                val previous = proxy.state.sessionId
                try {
                    proxy.startPage(command.needsGroups)
                    val state = proxy.state
                    val cachedGroups = state.groupsLoaded
                    awaitDeviceControlState { state.phase != "checking" }
                    // A failed bind can present as idle with an old session ID.
                    controlCheck(state.sessionId != 0L &&
                        !(state.idle && state.sessionId == previous && state.error == R.string.no_service), "offline")
                    app.dispatchControl(proxy, command, cachedGroups)
                } finally {
                    proxy.stopPage(command.needsGroups)
                }
            }
        } ?: controlError("timeout")
    } catch (e: CancellationException) {
        throw e
    } catch (e: DeviceControlFailure) {
        controlError(e.code)
    } catch (_: ProfileConflict) {
        controlError("stale")
    } catch (_: ProfileBusy) {
        controlError("busy")
    } catch (_: Exception) {
        controlError("failed")
    }
}

// An idle BIND_AUTO_CREATE service can be recreated between every pair of
// requests. Pin idle actions to the local selection and revision instead.
internal fun HomeControl.controlView(active: ProfileInfo?, generation: Long, lastLive: Long = 0L): String =
    if (phase == "idle") controlRef("idle", generation.toString(), active?.controlId().orEmpty(), lastLive.toString())
    else controlRef(phase, session.toString(), pause.toString())

internal fun HomeControl.acceptsDeviceAction(op: String) = when (op) {
    "status" -> true
    "start", "profiles", "profile" -> phase == "idle"
    "stop" -> phase == "running" || phase == "starting"
    "resume" -> resume
    "mode", "groups", "nodes", "select" -> phase == "running"
    else -> false
}

private fun Dashboard.matches(before: HomeControl) = before.session == sessionId &&
    before.phase == phase && before.pause == homeControl.pause

private suspend fun Context.dispatchControl(
    proxy: ProxyClient, request: DeviceControlRequest, cachedGroups: Boolean,
): JSONObject {
    val state = proxy.state
    val before = state.homeControl
    val op = request.op
    controlCheck(before.acceptsDeviceAction(op))
    val generation = ProfileStore.selectionGeneration
    val version = ProfileStore.changes.value
    val (lastLiveSession, profiles) = if (state.idle) runInterruptible(Dispatchers.IO) {
        val store = profileStore()
        lastStartedSession() to (if (op == "profiles" || op == "profile") store.displayOrder.load().rows else store.list())
    } else 0L to emptyList()
    val active = profiles.singleOrNull { it.active }
    val view = before.controlView(active, generation, lastLiveSession)
    fun current() = state.matches(before) && (!state.idle || generation == ProfileStore.selectionGeneration)
    fun ready() = current() && !state.preparing && !state.importing
    controlCheck(current())
    if (op == "status") {
        val label = when {
            state.idle -> active?.name
            state.running -> runInterruptible(Dispatchers.IO) { profileName() }
            else -> null // Don't wait on the service's startup snapshot.
        }
        controlCheck(current())
        return accepted().put("platform", "android").put("view", view).put("phase", before.phase).put("paused", before.resume)
            .put("busy", state.importing || state.preparing).put("profile", label?.let(::controlLabel))
            .put("canStart", state.idle && active != null && !active.encrypted)
            .put("mode", state.mode.takeIf { it in deviceControlModes })
            .put("up", state.up.coerceAtLeast(0)).put("down", state.down.coerceAtLeast(0))
    }
    controlCheck(request.view == view)
    controlCheck(ready(), "busy")
    currentCoroutineContext().ensureActive()
    when (op) {
        "profiles" -> return withContext(Dispatchers.Default) { request.profiles(profiles).json() }
        "profile" -> {
            val chosen = withContext(Dispatchers.Default) {
                profiles.singleOrNull { it.controlId() == request.target && !it.encrypted }
            } ?: throw DeviceControlFailure("stale")
            controlCheck(ready())
            if (chosen.active) return accepted()
            state.preparing = true
            try {
                withContext(Dispatchers.IO) {
                    val job = coroutineContext.job
                    val store = profileStore()
                    ensureActive()
                    controlCheck(generation == ProfileStore.selectionGeneration)
                    // The normal session lease and revision check are authoritative
                    // even if another window or a shortcut just started a session.
                    store.select(chosen, generation) {
                        controlCheck(lastStartedSession() == lastLiveSession)
                        job.ensureActive()
                    }
                }
            } finally {
                state.preparing = false
                proxy.refreshProfile()
            }
        }
        "start" -> {
            controlCheck(active != null && !active.encrypted, "profile")
            // A su probe can itself display a prompt. Only a local user may
            // start Root capture. Never pass a consent callback or a Toggle.
            val error = performCommand(AutomationCommand.Start, pairedStart = { routing ->
                if (!routing.useRoot && ready() && version == ProfileStore.changes.value)
                    active?.pairedStartKey(before.session) else null
            })
            if (error != null) controlCheck(current() && version == ProfileStore.changes.value)
            when (error) {
                null -> Unit
                R.string.automation_permission, R.string.denied -> throw DeviceControlFailure("local")
                R.string.import_busy -> throw DeviceControlFailure("busy")
                else -> throw DeviceControlFailure("failed")
            }
            // Wait for actual delivery rather than fabricating a running state.
            state.preparing = true
            try {
                awaitDeviceControlState { !state.idle || state.sessionId != before.session }
                controlCheck(state.sessionId == before.session && (state.running || state.phase == "starting"), "failed")
            } finally {
                state.preparing = false
            }
        }
        "stop" -> {
            controlCheck(performCommand(AutomationCommand.Stop, pairedStop = before.session) == null, "failed")
            awaitDeviceControlState {
                state.sessionId != before.session || state.idle || state.phase == "checking" || state.phase == "stopping"
            }
            controlCheck(!state.running && state.phase != "starting")
        }
        "resume" -> {
            proxy.resumeCapture(before)
            awaitDeviceControlState { !state.matches(before) }
            controlCheck(state.sessionId == before.session && state.running && !state.homeControl.resume)
        }
        "mode" -> {
            val mode = checkNotNull(request.mode)
            if (state.mode != mode) {
                proxy.setMode(mode)
                awaitDeviceControlState { state.mode == mode || !state.matches(before) }
                controlCheck(current() && state.mode == mode)
            }
        }
        "groups", "nodes", "select" -> return proxy.controlGroups(before, request, cachedGroups)
        else -> throw DeviceControlFailure("invalid")
    }
    return accepted()
}

private suspend fun ProxyClient.controlGroups(
    before: HomeControl, request: DeviceControlRequest, cachedGroups: Boolean,
): JSONObject {
    awaitDeviceControlState { state.groupsLoaded || state.groupsFailed || !state.matches(before) }
    controlCheck(state.matches(before))
    controlCheck(state.groupsLoaded, "failed")
    // An overlapping group page can already have a snapshot. Verify it
    // against the core; a new subscription has just loaded its own snapshot.
    val groups = if (cachedGroups) withContext(Dispatchers.Default) {
        inspectAll("inspectGroups")?.map { Group(it) } ?: throw DeviceControlFailure("failed")
    } else state.groups
    controlCheck(state.matches(before))
    if (request.op == "groups") {
        val page = withContext(Dispatchers.Default) { request.groups(groups).json() }
        controlCheck(state.matches(before))
        return page
    }
    val group = withContext(Dispatchers.Default) {
        groups.singleOrNull { it.selectable && it.controlId() == request.group }
    } ?: throw DeviceControlFailure("stale")
    fun live(): Group? = state.groups.firstOrNull { it.title == group.title && it.type == group.type && it.selectable }
    controlCheck(state.matches(before))
    val result = inspect("inspectNodes", JSONObject().put("kind", "Group").put("name", group.title)
        .put("offset", request.offset).put("refresh", true))
    val page = withContext(Dispatchers.Default) { request.nodes(group, result) }
    controlCheck(state.matches(before) && state.groupsLoaded)
    if (request.op == "nodes") return withContext(Dispatchers.Default) { page.json() }
    val latest = live() ?: throw DeviceControlFailure("stale")
    controlCheck(latest.selectedMember == group.selectedMember)
    val chosen = page.rows.singleOrNull { it.id == request.target } ?: throw DeviceControlFailure("stale")
    controlCheck(!state.importing && !state.preparing, "busy")
    currentCoroutineContext().ensureActive()
    if (latest.selectedMember != chosen.name) {
        select(latest, chosen.name)
        // select() is one-way. A reply is followed by the refreshed group
        // snapshot; do not report the tap itself as a confirmed selection.
        awaitDeviceControlState { !state.matches(before) || live()?.selectedMember == chosen.name }
        controlCheck(state.matches(before) && live()?.selectedMember == chosen.name)
    }
    return accepted()
}
