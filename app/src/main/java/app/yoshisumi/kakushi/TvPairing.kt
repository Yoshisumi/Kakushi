package app.yoshisumi.kakushi

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*

// The registry can restore a permission result after process death, but only
// the original in-memory TvWindowState can supply the user's exact host action.
internal class TvPermissionDraft {
    var pending by mutableStateOf<PairAction.Host?>(null)
        private set
    var answer by mutableStateOf<Boolean?>(null)
        private set
    fun begin(action: PairAction.Host): Boolean {
        if (pending != null) return false
        pending = action
        return true
    }

    fun delivered(allowed: Boolean) {
        if (pending != null && answer == null) answer = allowed
    }

    fun consume(): Pair<PairAction.Host, Boolean>? {
        val action = pending ?: return null
        val result = answer ?: return null
        clearAction()
        return action to result
    }

    fun clearAction() {
        pending = null
        answer = null
    }
}

internal fun tvWarnExistingAccess(controlling: Boolean, requested: DevicePeer, peers: List<DevicePeer>) =
    !controlling && peers.any { it.endpoint == null && it.pin != requested.pin }

@Composable
internal fun HomeActivity.TvPairing(nav: TvNavigation, layout: TvLayout, draft: TvPermissionDraft) {
    val active by DeviceHost.endpoint.collectAsStateWithLifecycle()
    val invite by DeviceHost.gate.invite.collectAsStateWithLifecycle()
    val approval by DeviceHost.gate.approval.collectAsStateWithLifecycle()
    val peers by DeviceStore.peers.collectAsStateWithLifecycle()
    val hostError by DeviceHost.error.collectAsStateWithLifecycle()
    val pairFailed by DeviceHost.gate.pairFailed.collectAsStateWithLifecycle()
    val incoming = peers.filter { it.endpoint == null }
    var remove by remember { mutableStateOf<DevicePeer?>(null) }
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    var lan by remember { mutableStateOf<ActivityResultLauncher<String>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val binding = active
    val controlling = binding?.controlling?.collectAsStateWithLifecycle()?.value == true
    val offer = invite
    var port by remember { mutableIntStateOf(0) }
    var published by remember { mutableStateOf<String?>(null) }

    DisposableEffect(this, draft) {
        val local = activityResultRegistry.register("tv.host.lan", ActivityResultContracts.RequestPermission(),
            draft::delivered)
        lan = local
        onDispose {
            local.unregister()
            if (!isChangingConfigurations) draft.clearAction()
        }
    }

    LaunchedEffect(retry) {
        loadFailed = false
        try {
            val settings = withContext(Dispatchers.IO) {
                DeviceStore.load(applicationContext)
                DeviceStore.port(applicationContext) to DeviceStore.published(applicationContext).ifBlank { null }
            }
            port = settings.first
            published = settings.second
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { loadFailed = true }
    }
    LaunchedEffect(starting, binding, hostError) {
        if (starting) {
            if (binding == null && !hostError) delay(10_000)
            starting = false
        }
    }
    fun listen(action: PairAction.Host) {
        if (DeviceHost.endpoint.value != null || starting || isFinishing || !television ||
            lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!action.invite && DeviceStore.peers.value.none { it.endpoint == null }) return
        starting = true
        DeviceHost.error.value = false
        try {
            ContextCompat.startForegroundService(this, Intent(this, DeviceService::class.java)
                .setAction(DeviceService.START).putExtra("port", action.port)
                .putExtra("public", action.published).putExtra("invite", action.invite))
        } catch (_: RuntimeException) {
            starting = false
            DeviceHost.error.value = true
        }
    }
    LaunchedEffect(resumed, draft.answer) {
        if (!resumed || !television || lifecycle.currentState != Lifecycle.State.RESUMED) return@LaunchedEffect
        val (action, granted) = draft.consume() ?: return@LaunchedEffect
        if (granted && hasLanPermission()) listen(action) else state.error = R.string.local_access_denied
    }
    fun start(generate: Boolean) {
        if (draft.pending != null || starting || !loaded || lifecycle.currentState != Lifecycle.State.RESUMED) return
        val action = PairAction.Host(port, published, generate)
        if (Build.VERSION.SDK_INT < 37 || hasLanPermission()) listen(action)
        else {
            val permission = lan ?: return
            if (!draft.begin(action)) return
            try { permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
            catch (_: RuntimeException) {
                draft.clearAction()
                state.error = R.string.local_access_denied
            }
        }
    }

    val info = rememberTvInfo(binding, offer, controlling, peers, loaded, remove)
    fun invitationInfo() = info(getString(R.string.tv_scan) + "\n\n" + getString(R.string.tv_scope))
    fun listenerInfo() {
        val details = buildList {
            if (binding == null) {
                add(getString(R.string.pair_control))
                if (loaded) add("${getString(R.string.pair_port)} · $port")
                published?.let { add("${getString(R.string.pair_public)} · $it") }
            } else {
                add(getString(if (controlling) R.string.pair_listening else R.string.pair_temporary))
                add(binding.local?.text ?: getString(R.string.pair_waiting_endpoint))
                if (binding.published?.proxy != null)
                    add("${getString(R.string.pair_public)} · ${binding.published.text}")
                add("${getString(R.string.pair_pin)} · ${binding.pin.displayPin()}")
            }
            add("${getString(R.string.paired_devices)} · ${incoming.size}")
        }
        info(details.joinToString("\n"))
    }
    val rows = mutableListOf<TvItem>()
    if (binding == null) {
        val ready = loaded && draft.pending == null && !starting && lan != null
        rows += TvItem("invite", stringResource(if (starting) R.string.starting else R.string.pair_invite),
            published, available = ready, longClick = ::invitationInfo) { start(true) }
        if (incoming.isNotEmpty()) {
            rows += TvItem("listen", stringResource(R.string.pair_control), published, available = ready,
                longClick = ::listenerInfo) { start(false) }
        }
    } else {
        if (offer != null) {
            val code = stringResource(R.string.pair_code) + " · " + offer.target.code
            val address = offer.target.endpoint.text + "\n" + stringResource(R.string.pair_pin) + " · " +
                offer.target.pin.displayPin()
            fun manualInfo() {
                if (DeviceHost.endpoint.value === binding && DeviceHost.gate.invite.value === offer &&
                    DeviceHost.gate.active())
                    info(getString(R.string.pair_manual) + "\n$code\n$address\n\n" + getString(R.string.pair_keep_open))
            }
            // Keep TV Material's disabled alpha off the QR modules.
            rows += TvItem("qr", stringResource(R.string.pair_invite), longClick = ::manualInfo, click = ::manualInfo)
            rows += TvItem("cancel", stringResource(android.R.string.cancel), longClick = ::listenerInfo) {
                if (DeviceHost.gate.invite.value === offer) DeviceHost.gate.cancel()
            }
            rows += TvItem("again", stringResource(R.string.pair_regenerate), longClick = ::manualInfo) {
                if (DeviceHost.gate.invite.value === offer && DeviceHost.gate.active()) DeviceHost.invite(binding)
            }
            rows += TvItem("manual", code, address, locked = true, fullText = true, longClick = ::manualInfo)
        } else if (controlling && binding.local != null) {
            rows += TvItem("invite", stringResource(R.string.pair_invite), longClick = ::invitationInfo) {
                DeviceHost.invite(binding)
            }
        }
        rows += TvItem("stop", stringResource(R.string.pair_disable),
            binding.published?.text ?: stringResource(R.string.pair_waiting_endpoint), longClick = ::listenerInfo) {
            if (DeviceHost.endpoint.value?.controlling === binding.controlling) {
                try { stopService(Intent(this, DeviceService::class.java)) }
                catch (_: RuntimeException) { state.error = R.string.pair_failure }
            }
        }
    }
    if (loadFailed) rows += TvItem("retry", stringResource(R.string.net_retry),
        stringResource(R.string.read_failed)) { retry++ }
    val revoke = stringResource(R.string.pair_forget)
    for (peer in incoming) {
        val access = stringResource(if (peer.fullAccess) R.string.remote_complete else R.string.remote_basic)
        rows += TvItem(peer.id, peer.name, "$access · ${peer.pin.displayPin()} · $revoke", longClick = {
            if (DeviceStore.peers.value.any { it === peer }) {
                val scope = getString(if (peer.fullAccess) R.string.tv_scope else R.string.remote_reapprove)
                info("${peer.name} · $access\n${getString(R.string.pair_pin)} · ${peer.pin.displayPin()}\n\n$scope")
            }
        }) { remove = peer }
    }
    if (binding != null && offer != null) {
        // A fresh offer gets its own list and a real D-pad stop before Cancel.
        // Keep the QR inside the viewport even with a restart banner visible.
        key(offer) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val height = (maxHeight - LocalTvEnd.current - 16.dp).coerceAtLeast(1.dp)
                TvList(nav, rows, offer = offer) { TvQr(offer, layout, height) }
            }
        }
    } else {
        TvList(nav, rows) {
            if (hostError) Text(stringResource(R.string.pair_server_error), Modifier.padding(bottom = 12.dp),
                color = MaterialTheme.colorScheme.error)
            else if (pairFailed) Text(stringResource(R.string.pair_incomplete), Modifier.padding(bottom = 12.dp),
                color = MaterialTheme.colorScheme.error)
            if (controlling) Text(stringResource(R.string.pair_listening), Modifier.padding(bottom = 8.dp),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.tv_scope), Modifier.padding(bottom = 14.dp),
                style = MaterialTheme.typography.bodyLarge)
        }
    }
    val peer = remove
    if (peer != null) {
        if (approval != null || state.notice != null || incoming.none { it === peer }) {
            LaunchedEffect(peer) { remove = null }
        } else TvConfirm(stringResource(R.string.pair_revoke_note, peer.name) + "\n" + peer.pin.displayPin(),
            revoke) { confirmed ->
            remove = null
            if (confirmed) lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    DeviceHost.revoke(applicationContext, peer)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { state.error = R.string.pair_failure }
            }
        }
    }
}

@Composable
private fun TvQr(offer: PairInvite, layout: TvLayout, height: Dp) {
    val matrix by produceState<Result<BitMatrix>?>(null, offer) {
        value = withContext(Dispatchers.Default) {
            runCatching { QRCodeWriter().encode(offer.target.link(), BarcodeFormat.QR_CODE, 0, 0) }
        }
    }
    fun remaining() = tvSecondsLeft(offer.deadline, SystemClock.elapsedRealtime())
    var seconds by remember(offer) { mutableIntStateOf(remaining()) }
    LaunchedEffect(offer) {
        while (DeviceHost.gate.invite.value === offer && DeviceHost.gate.active()) {
            seconds = remaining()
            delay(500)
        }
    }
    val label = stringResource(R.string.pair_invite)
    val code: @Composable (Modifier) -> Unit = { modifier ->
        val limit = minOf(layout.qr.dp, height)
        BoxWithConstraints(modifier.sizeIn(maxWidth = limit, maxHeight = limit).aspectRatio(1f),
            contentAlignment = Alignment.Center) {
            val modules = matrix?.getOrNull()
            when {
                seconds <= 0 || matrix == null -> Unit
                modules == null || minOf(constraints.maxWidth, constraints.maxHeight) < modules.width ->
                    Text(stringResource(R.string.pair_manual))
                else -> Canvas(Modifier.fillMaxSize().semantics { contentDescription = label }) { drawModules(modules) }
            }
        }
    }
    val time = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    if (layout.inlineQr) Row(Modifier.fillMaxWidth().heightIn(max = height),
        horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
        code(Modifier)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(time, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.tv_scan), overflow = TextOverflow.Ellipsis)
        }
    } else Column(Modifier.fillMaxWidth().heightIn(max = height),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(time, maxLines = 1, style = MaterialTheme.typography.titleMedium)
        code(Modifier.weight(1f, fill = false))
    }
}

internal fun tvSecondsLeft(deadline: Long, now: Long) =
    ((deadline - now).coerceIn(0L, 300_000L) + 999L).toInt() / 1000

@Composable
internal fun HomeActivity.TvApproval(attempt: PairApproval) {
    val peers by DeviceStore.peers.collectAsStateWithLifecycle()
    val controlling = DeviceHost.endpoint.collectAsStateWithLifecycle().value
        ?.controlling?.collectAsStateWithLifecycle()?.value == true
    val message = buildString {
        appendLine(attempt.peer.name)
        appendLine(attempt.peer.pin.displayPin())
        append(stringResource(R.string.pair_approve))
        if (tvWarnExistingAccess(controlling, attempt.peer, peers))
            append("\n" + stringResource(R.string.pair_approve_access))
    }
    TvConfirm(message, stringResource(R.string.automation_allow), approval = true) { allowed ->
        if (!allowed || lifecycle.currentState == Lifecycle.State.RESUMED && !isFinishing)
            DeviceHost.gate.decide(attempt, allowed)
    }
}

@Composable
internal fun TvConfirm(message: String, positive: String?, approval: Boolean = false, decide: (Boolean) -> Unit) {
    val motion = rememberDialogMotion { decide(false) }
    // A pairing decision belongs to a live, expiring attempt. Report it
    // immediately. Never defer a positive action past a change of state.
    fun cancelDialog() { if (approval) decide(false) else motion.close() }
    Dialog(onDismissRequest = ::cancelDialog, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        if (!approval) motion.BackPreview()
        val cancel = remember { FocusRequester() }
        val top = remember { FocusRequester() }
        BoxWithConstraints(Modifier.tvDebugInput { decide(false) }.fillMaxSize().windowInsetsPadding(tvWindowInsets()),
            contentAlignment = Alignment.Center) {
            val compact = maxHeight < 260.dp * LocalDensity.current.fontScale.coerceAtLeast(1f) || maxWidth < 340.dp
            val scroll = key(compact, message) { rememberScrollState() }
            val reader = remember(scroll) { TvReader() }
            DisposableEffect(reader) { onDispose { reader.cancel() } }
            val scope = rememberCoroutineScope()
            var reading by remember { mutableStateOf(false) }
            var rowHeight by remember { mutableIntStateOf(0) }
            val bottomPadding = with(LocalDensity.current) { 10.dp.roundToPx() }
            val buttons = @Composable {
                Row(Modifier.onSizeChanged { rowHeight = it.height }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    fun ready() = scroll.viewportSize > 0 && !scroll.canScrollForward &&
                        !scroll.isScrollInProgress && !reader.moving
                    TvButton(TvItem("cancel", stringResource(if (positive == null) android.R.string.ok
                        else android.R.string.cancel)) { cancelDialog() }, Modifier.weight(1f).focusRequester(cancel),
                        allowHold = false, inView = { height ->
                            // Cancel can be fully visible while a taller approval
                            // button or the bottom padding still needs scrolling.
                            !compact || !scroll.isScrollInProgress && !reader.moving && rowHeight > 0 &&
                                tvActionInView(scroll.viewportSize + (scroll.maxValue - scroll.value) -
                                    bottomPadding - rowHeight + height, height, scroll.viewportSize)
                        })
                    if (positive != null) TvButton(TvItem("approve", positive,
                        available = ready(), locked = scroll.viewportSize > 0 && scroll.canScrollForward) {
                        if (motion.entered && ready()) decide(true)
                    },
                        Modifier.weight(1f), allowHold = false, inView = { motion.entered && ready() })
                }
            }
            val limit = maxHeight * if (compact) .96f else .86f
            Surface(motion.modifier.widthIn(max = 640.dp).fillMaxWidth(if (compact) .96f else .88f)
                .heightIn(max = limit), shape = RoundedCornerShape(if (compact) 14.dp else 24.dp)) {
                val keys = Modifier.onPreviewKeyEvent {
                    val direction = when (it.key) {
                        Key.DirectionUp -> -1
                        Key.DirectionDown -> 1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (it.type == KeyEventType.KeyDown) {
                        if (compact && direction < 0 && !reading && scroll.canScrollBackward) top.requestFocus()
                        val moving = reader.move(scope, scroll, scroll.value) { position ->
                            (direction * maxOf(1f, scroll.viewportSize * .7f))
                                .coerceIn(-position.toFloat(), (scroll.maxValue - position).toFloat())
                        }
                        if (!moving && compact && direction > 0 && !scroll.canScrollForward && reading)
                            cancel.requestFocus()
                    }
                    true
                }
                if (compact) {
                    // In a short split window the buttons themselves may wrap.
                    // Scroll the whole dialog, starting at the message instead
                    // of focusing a button and jumping past the consent text.
                    val ring = if (reading) Modifier.border(2.dp, MaterialTheme.colorScheme.primary,
                        RoundedCornerShape(14.dp)) else Modifier
                    Column(keys.focusRequester(top).onFocusChanged { reading = it.isFocused }.focusable()
                        .then(ring).verticalScroll(scroll).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(message, style = MaterialTheme.typography.bodyLarge)
                        buttons()
                    }
                } else {
                    Column(keys.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(message, Modifier.weight(1f, fill = false).verticalScroll(scroll),
                            style = MaterialTheme.typography.titleMedium)
                        if (scroll.canScrollForward) Text(stringResource(R.string.tv_more),
                            color = MaterialTheme.colorScheme.primary)
                        buttons()
                    }
                }
            }
            LaunchedEffect(compact, message) { (if (compact) top else cancel).requestFocus() }
        }
    }
}
