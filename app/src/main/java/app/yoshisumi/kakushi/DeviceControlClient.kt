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

// A screen owns one serial stream of actions. No queued taps, retries of
// mutations, or durable screen state. The lifecycle cancels even dialog loads.
internal class DeviceControlClient(private val send: suspend (JSONObject) -> JSONObject) {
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

    // collectLatest joins the old observer and its action jobs before a
    // fresh status read. A route event never replays an in-flight mutation.
    suspend fun observeRoutes(routes: Flow<*>) = routes.distinctUntilChanged().collectLatest { observe() }

    suspend fun observe(pause: suspend (Long) -> Unit = { delay(it) }) = coroutineScope {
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
        if (reply.opt("ok") != true) throw DeviceControlFailure(reply.optString("error"))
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
                message = explanation(e)
                picker = null
                groups = null
                status = null
            } finally {
                pending = false
            }
        }
    }

    private fun explanation(e: Exception) = when ((e as? DeviceControlFailure)?.code) {
        "local" -> R.string.device_control_local
        "busy" -> R.string.device_control_busy
        "stale" -> R.string.device_control_changed
        "timeout" -> R.string.device_control_timeout
        "profile" -> R.string.device_control_profile
        "failed", "offline", "invalid" -> R.string.device_control_failed
        else -> R.string.device_control_offline
    }

    private suspend fun update(includeGroups: Boolean, expectStart: Boolean = false) {
        val current = DeviceControlStatus(exchange(DeviceControlRequest("status")))
        if (expectStart && current.idle) message = R.string.device_control_failed
        if (status?.view != current.view) groups = null
        status = current
        if (!current.running || current.busy || groups != null && !includeGroups) return
        val shown = groups
        try {
            groups = load(shown?.request ?: DeviceControlRequest("groups", current.view), shown?.previous.orEmpty())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // A slow group inspection must leave the stop control available.
            groups = null
            message = explanation(e)
        }
    }

    fun refresh(includeGroups: Boolean = true): Job? {
        if (picker != null) return null
        return execute {
            message = null
            // Only a passive refresh inherits the previous startup expectation.
            update(includeGroups, expectStart = status?.phase == "starting")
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
        if (!actionsEnabled || current.view != request.view) return
        execute {
            dismissPicker()
            message = null
            try {
                exchange(request)
            } catch (e: DeviceControlFailure) {
                message = explanation(e)
                update(includeGroups = true)
                return@execute
            }
            update(includeGroups = true, expectStart = request.op == "start")
        }
    }
}
