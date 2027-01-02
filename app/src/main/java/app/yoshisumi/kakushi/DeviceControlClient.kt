package app.yoshisumi.kakushi

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONObject

// A legacy peer may already have replaced the original name. Use the absolute
// position from its unfiltered page for the list, picker and local search.
internal inline fun groupDisplayName(name: String, index: Int, numbered: (Int) -> String) =
    if (name == "[…]" || name.isBlank()) numbered(index + 1) else name

internal class DeviceControlStatus(reply: JSONObject) {
    val view = reply.getString("view")
    val phase = reply.getString("phase")
    val running get() = phase == "running"
    val idle get() = phase == "idle"
    val paused = running && reply.getBoolean("paused")
    val busy = reply.getBoolean("busy")
    val management = reply.opt("management") == true
    val hasPlatform = reply.has("platform")
    val openWrt = if (management && reply.opt("platform") == "openwrt")
        OpenWrtCapabilities.advertised(reply) else null
    val router = if (openWrt != null) reply.optJSONObject("router")?.let { OpenWrtStatus(it, running) } else null
    val canStart = idle && reply.getBoolean("canStart")
    val mode = deviceControlModes.indexOf((reply.opt("mode") as? String).orEmpty())
    val profile = (reply.opt("profile") as? String)?.let(::controlLabel)
    val up = reply.getLong("up").coerceAtLeast(0)
    val down = reply.getLong("down").coerceAtLeast(0)

    init {
        controlCheck(phase in listOf("idle", "running", "starting", "stopping") &&
            view.length == 64 && view.all { it in '0'..'9' || it in 'a'..'f' }, "failed")
    }
}

internal class DeviceControlList(
    val request: DeviceControlRequest, val page: DeviceControlPage, val previous: List<Int> = emptyList(),
) {
    fun adjacent(forward: Boolean): DeviceControlRequest? {
        val offset = if (forward) page.next.takeIf { it < page.total } else previous.lastOrNull()
        return offset?.let { request.copy(offset = it, membership = page.membership) }
    }

    fun choice(row: DeviceControlRow): DeviceControlRequest? {
        if (row.checked || !row.enabled || row !in page.rows) return null
        return when (request.op) {
            "profiles" -> DeviceControlRequest("profile", request.view, target = row.id)
            "nodes" -> request.copy(op = "select", target = row.id, membership = page.membership)
            else -> null
        }
    }
}

internal fun controlExplanation(e: Exception) = when ((e as? DeviceControlFailure)?.code) {
    "denied" -> R.string.remote_reapprove
    "openwrt" -> R.string.openwrt_local
    "local" -> R.string.device_control_local
    "busy" -> R.string.device_control_busy
    "stale" -> R.string.device_control_changed
    "timeout" -> R.string.device_control_timeout
    "profile" -> R.string.device_control_profile
    "failed", "offline", "invalid" -> R.string.device_control_failed
    else -> R.string.device_control_offline
}

internal class ControlStartup {
    private enum class State { None, AwaitingStart, StopRequested }
    private var state = State.None
    val expectingStart get() = state == State.AwaitingStart

    fun stopRequested() { state = State.StopRequested }
    fun startAccepted() { state = State.AwaitingStart }

    fun observe(status: DeviceControlStatus): Boolean {
        val failed = expectingStart && status.idle
        // A stop may take several reads to displace the old starting phase.
        // A failed read supplies no evidence that the transition has ended.
        state = when {
            status.phase != "starting" -> State.None
            state == State.StopRequested -> State.StopRequested
            else -> State.AwaitingStart
        }
        return failed
    }
}

internal interface ControlWrites {
    val startup: ControlStartup
    suspend fun awaitWrite()
    suspend fun control(write: suspend () -> Unit): Boolean
}

// Only accepted mutations outlive the observer. Reads and picker loads
// remain children of the current route and visible window.
internal class DeviceControlClient(
    private val writes: ControlWrites? = null,
    private val send: suspend (JSONObject) -> JSONObject,
) {
    private val startup = writes?.startup ?: ControlStartup()
    var status by mutableStateOf<DeviceControlStatus?>(null)
        private set
    var groups by mutableStateOf<DeviceControlList?>(null)
        private set
    var picker by mutableStateOf<DeviceControlList?>(null)
        private set
    var pending by mutableStateOf(false)
        private set
    val actionsEnabled get() = !pending && status?.busy == false
    var message by mutableStateOf<Int?>(null)
        private set
    private var owner: CoroutineScope? = null
    private var pickerMove: Job? = null
    private var readGroups = true

    // collectLatest joins the old observer and its action jobs before a
    // fresh status read. A route event never replays an in-flight mutation.
    suspend fun observeRoutes(routes: Flow<*>, groups: Boolean = true) = routes.distinctUntilChanged().collectLatest {
        readGroups = groups
        observe()
    }

    suspend fun observe(pause: suspend (Long) -> Unit = { delay(it) }) = coroutineScope {
        writes?.awaitWrite()
        owner = this
        try {
            var tick = 0
            var retry = 2_000L
            while (isActive) {
                // Always begin a new read, even if a mutation lost its reply.
                // Never retain that request for the next connection.
                if (picker == null && !pending) {
                    refresh(includeGroups = tick++ % 3 == 0)?.join()
                }
                val current = status
                if (current == null) {
                    pause(retry)
                    // A remote-only outage has no local network event.
                    retry = (retry * 2).coerceAtMost(8_000L)
                } else {
                    retry = 2_000L
                    pause(if (current.busy || !current.idle && !current.running) 1_800L else 8_000L)
                }
            }
        } finally {
            owner = null
            dismissPicker()
            groups = null
            status = null
            message = null
        }
    }

    private suspend fun exchange(request: DeviceControlRequest): JSONObject {
        val reply = withTimeoutOrNull(12_000) { send(request.json()) } ?: throw DeviceControlFailure("timeout")
        currentCoroutineContext().ensureActive()
        if (reply.opt("ok") != true) {
            val code = (reply.opt("error") as? String)?.takeIf { it.isNotBlank() }
            throw DeviceControlFailure(code ?: "unconfirmed")
        }
        return reply
    }

    private suspend fun load(request: DeviceControlRequest, previous: List<Int> = emptyList()): DeviceControlList {
        val reply = exchange(request)
        val page = withContext(Dispatchers.Default) { DeviceControlPage.read(reply, request) }
        return DeviceControlList(request, page, previous)
    }

    private fun execute(block: suspend () -> Unit): Job? {
        val scope = owner ?: return null
        if (pending || !scope.isActive) return null
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pending = true
            try {
                block()
            } catch (e: Exception) {
                ensureActive()
                message = controlExplanation(e)
                picker = null
                groups = null
                status = null
            } finally {
                pending = false
            }
        }
    }

    private suspend fun update(includeGroups: Boolean) {
        val current = DeviceControlStatus(exchange(DeviceControlRequest("status")))
        if (startup.observe(current)) message = R.string.device_control_failed
        if (status?.view != current.view) groups = null
        status = current
        if (!readGroups || !current.running || current.busy || groups != null && !includeGroups) return
        val shown = groups
        try {
            groups = load(shown?.request ?: DeviceControlRequest("groups", current.view), shown?.previous.orEmpty())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // A slow group inspection must leave the stop control available.
            groups = null
            message = controlExplanation(e)
        }
    }

    fun refresh(includeGroups: Boolean = true): Job? {
        if (picker != null) return null
        return execute {
            message = null
            update(includeGroups)
        }
    }

    fun dismissMessage() { message = null }
    fun dismissPicker() {
        picker = null
        pickerMove?.cancel()
        pickerMove = null
    }

    fun open(rendered: DeviceControlStatus, group: DeviceControlRow? = null) {
        if (status !== rendered || !actionsEnabled || picker != null) return
        if (group == null && !rendered.idle || group != null &&
            (!group.enabled || groups?.page?.rows?.contains(group) != true)) return
        execute {
            message = null
            picker = load(DeviceControlRequest(if (group == null) "profiles" else "nodes", rendered.view, group?.id))
        }
    }

    fun move(list: DeviceControlList, forward: Boolean) {
        if (!actionsEnabled || list !== (picker ?: groups)) return
        val request = list.adjacent(forward) ?: return
        val job = execute {
            val previous = if (forward) list.previous + list.page.offset else list.previous.dropLast(1)
            val updated = load(request, previous)
            if (list === groups) groups = updated else if (list === picker) picker = updated
        } ?: return
        if (list === picker) pickerMove = job
    }

    fun apply(request: DeviceControlRequest) {
        val current = status ?: return
        if (current.view != request.view) return
        perform(current) {
            if (request.op == "stop") startup.stopRequested()
            exchange(request)
            if (request.op == "start") startup.startAccepted()
        }
    }

    fun perform(rendered: DeviceControlStatus, write: suspend () -> Unit) {
        if (!actionsEnabled || status !== rendered) return
        execute {
            dismissPicker()
            message = null
            if (writes != null) writes.control(write) else try {
                write()
            } catch (e: DeviceControlFailure) {
                message = controlExplanation(e)
            }
            update(includeGroups = true)
        }
    }
}
