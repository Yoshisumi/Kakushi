package app.yoshisumi.kakushi

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*

// Keep the exact inputs approved by the user in memory across a permission prompt.
internal sealed interface PairAction {
    class Host(val port: Int, val published: String?, val invite: Boolean) : PairAction
    class Join(val target: PairTarget) : PairAction
}

internal class PairDraft : ViewModel() {
    var geo by mutableStateOf<PairTarget?>(null)
    var hosting by mutableStateOf<Boolean?>(null)
    var port by mutableStateOf("")
    var published by mutableStateOf("")
    var reverse by mutableStateOf(false)
    var afterPermission by mutableStateOf<PairAction?>(null)
    var link by mutableStateOf("")
    var address by mutableStateOf("")
    var code by mutableStateOf("")
    var pin by mutableStateOf("")
    var manual by mutableStateOf(false)
    var waiting by mutableStateOf(false)
    var fingerprint by mutableStateOf("")
    var failed by mutableStateOf(false)
    var receiptMissing by mutableStateOf(false)
    var done by mutableStateOf(false)

    fun acceptScan(raw: String): Boolean {
        val text = raw.trim()
        val target = parseGeoLink(text)
        if (target != null) {
            geo = target
            return true
        }
        if (PairTarget.parse(text) == null) return false
        manual = false
        link = text
        failed = false
        return true
    }

    fun submit(app: Context, target: PairTarget) {
        if (waiting || done) return
        failed = false
        receiptMissing = false
        waiting = true
        viewModelScope.launch {
            try {
                fingerprint = withContext(Dispatchers.IO) { deviceIdentity.pin.displayPin() }
                app.pairDevice(target)
                link = ""
                code = ""
                done = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: PairReceiptMissing) {
                receiptMissing = true
                failed = true
            } catch (_: Exception) {
                failed = true
            } finally { waiting = false }
        }
    }
}

class PairLinkActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Drop the original URI and all extras before any Compose state is
        // created. A link can offer a connection, never start a listener.
        val link = if (intent.action == Intent.ACTION_VIEW && intent.type == null)
            intent.dataString?.takeIf { PairTarget.parse(it) != null } else null
        intent = Intent()
        super.onCreate(savedInstanceState)
        if (television) return finish()
        val draft = ViewModelProvider(this)[PairDraft::class.java]
        if (savedInstanceState == null && link != null) draft.link = link
        if (draft.link.isEmpty() && !draft.done) {
            automationMessage(R.string.pair_invalid)
            return finish()
        }
        showPairScreen(draft, external = true)
    }
}

class PairingActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The private notification target resolves the current mode at tap
        // time, even if the listener predates a change of interface.
        if (television) {
            startActivity(Intent(this, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("tvPair", true))
            return finish()
        }
        val draft = ViewModelProvider(this)[PairDraft::class.java]
        if (draft.hosting == null) {
            draft.hosting = intent.getBooleanExtra("host", false) || DeviceHost.gate.invite.value != null
            draft.port = DeviceStore.port(this).toString()
            draft.published = DeviceStore.published(this)
            draft.reverse = draft.published.isNotBlank()
        }
        showPairScreen(draft, external = false)
    }
}

private fun KakushiActivity.showPairScreen(draft: PairDraft, external: Boolean) {
    fun perform(action: PairAction) {
        if (television || isFinishing || isDestroyed) return
        when (action) {
            is PairAction.Join -> draft.submit(applicationContext, action.target)
            is PairAction.Host -> try {
                ContextCompat.startForegroundService(this, Intent(this, DeviceService::class.java)
                    .setAction(DeviceService.START).putExtra("port", action.port)
                    .putExtra("public", action.published).putExtra("invite", action.invite))
            } catch (_: Exception) { DeviceHost.error.value = true }
        }
    }
    // Register from onCreate: Compose cannot restore a launcher key inside the
    // unsaved form. After process death there is no pending action to replay.
    val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = draft.afterPermission ?: return@registerForActivityResult
        draft.afterPermission = null
        if (television || isFinishing || isDestroyed) return@registerForActivityResult
        if (granted && hasLanPermission()) perform(action) else automationMessage(R.string.local_access_summary)
    }
    fun dispatch(action: PairAction) {
        if (draft.afterPermission != null) return
        if (Build.VERSION.SDK_INT < 37 || action is PairAction.Join && action.target.endpoint.proxy != null ||
            hasLanPermission()) {
            perform(action)
        } else {
            draft.afterPermission = action
            try {
                request.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            } catch (_: Exception) {
                draft.afterPermission = null
                automationMessage(R.string.local_access_summary)
            }
        }
    }
    setContent {
        KakushiTheme {
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                PairScreen(draft, external, ::dispatch, ::finish)
            }
        }
    }
}

@Composable
internal fun PairField(label: Int, text: String, limit: Int, numeric: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(text, {
        if (it.length <= limit && (!numeric || it.all { c -> c in '0'..'9' })) change(it)
    }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
            keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Ascii))
}

@Composable
private fun PairScreen(draft: PairDraft, external: Boolean, dispatch: (PairAction) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val hosting = !external && draft.hosting == true
    val waiting = draft.waiting
    val ready = draft.afterPermission == null && !waiting
    val binding by DeviceHost.endpoint.collectAsState()
    val invite by DeviceHost.gate.invite.collectAsState()
    val approval by DeviceHost.gate.approval.collectAsState()
    val pairFailed by DeviceHost.gate.pairFailed.collectAsState()
    val peers by DeviceStore.peers.collectAsState()
    val hostError by DeviceHost.error.collectAsState()
    fun start(generate: Boolean) {
        val number = draft.port.toIntOrNull()
        val endpoint = if (draft.reverse) runCatching { PairAddress.parse(draft.published.trim()) }.getOrNull() else null
        if (number == null || number !in 1024..65535 || draft.reverse && endpoint?.proxy == null) {
            context.automationMessage(R.string.pair_server_invalid)
            return
        }
        dispatch(PairAction.Host(number, endpoint?.text, generate))
    }
    LaunchedEffect(Unit) {
        try {
            withContext(Dispatchers.IO) { DeviceStore.load(context) }
        } catch (_: Exception) { context.automationMessage(R.string.read_failed) }
    }
    LaunchedEffect(draft.done) {
        if (draft.done) {
            context.automationMessage(R.string.pair_success)
            back()
        }
    }
    val active = binding
    val offer = invite
    val controlling = key(active) { active?.controlling?.collectAsState()?.value == true }
    val hasControllers = peers.any { it.endpoint == null }
    fun stopListening() {
        if (active != null && DeviceHost.endpoint.value?.controlling === active.controlling) {
            context.stopService(Intent(context, DeviceService::class.java))
        }
    }
    val manual = draft.manual
    draft.geo?.let { target ->
        GeoSendDialog(target) { draft.geo = null }
    }
    // Scope the scanner to the current form, independently of list recycling.
    val scan = if (!external && !hosting && !waiting) key(manual) {
        rememberQrScan { raw ->
            if (draft.hosting == true || draft.waiting || draft.manual != manual) return@rememberQrScan
            if (!draft.acceptScan(raw)) context.automationMessage(R.string.pair_invalid)
        }
    } else null
    // Keep the animation outside the lazy items. An invitation replacement
    // changes its opaque key without passing the invitation to the transition.
    val destination = if (hosting) remember(active, offer, controlling) { Any() } else waiting
    val entrance = Modifier.fillMaxWidth().contentEntrance(destination)
    Page(stringResource(R.string.pair_devices), back = back) {
        if (!external) item {
            Choices(listOf(stringResource(R.string.pair_remote), stringResource(R.string.pair_local)),
                if (hosting) 1 else 0, enabled = ready) { draft.hosting = it == 1 }
            Spacer(Modifier.height(14.dp))
        }
        item {
            Column(entrance) {
                if (hosting && active == null) {
                    PairField(R.string.pair_port, draft.port, 5, numeric = true) { draft.port = it }
                    Spacer(Modifier.height(12.dp))
                    SettingRow(Icons.Rounded.Share, stringResource(R.string.pair_reverse), checked = draft.reverse) {
                        draft.reverse = !draft.reverse
                    }
                    VerticalOptions(draft.reverse) {
                        Column(Modifier.padding(vertical = 8.dp)) {
                            PairField(R.string.pair_public, draft.published, 400) { draft.published = it }
                        }
                    }
                    PairNote(R.string.pair_scope)
                    if (hostError) PairNote(R.string.pair_server_error, true)
                    else if (pairFailed) PairNote(R.string.pair_incomplete, true)
                    Button({ start(true) }, Modifier.fillMaxWidth(), enabled = ready) { Text(stringResource(R.string.pair_invite)) }
                    if (hasControllers) {
                        OutlinedButton({ start(false) }, Modifier.fillMaxWidth(), enabled = ready) {
                            Text(stringResource(R.string.pair_control))
                        }
                    }
                } else if (hosting && active != null) {
                    SettingRow(Icons.Rounded.Lock, stringResource(R.string.pair_control),
                        active.local?.text ?: stringResource(R.string.pair_waiting_endpoint),
                        checked = controlling, enabled = controlling || hasControllers && offer != null) {
                        if (controlling) stopListening()
                        else if (DeviceHost.endpoint.value === active && DeviceHost.gate.invite.value === offer &&
                            DeviceHost.gate.active()) {
                            active.controlling.value = true
                        }
                    }
                    if (active.published?.proxy != null) Text(active.published.text, Modifier.padding(12.dp))
                    if (!controlling && offer != null) PairNote(R.string.pair_temporary)
                    if (offer == null && pairFailed && !hostError) PairNote(R.string.pair_incomplete, true)
                    if (active.local == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else if (offer != null) {
                        // Restart the entire QR state, including the matrix held by produceState.
                        key(offer) { InviteCode(active, offer) }
                    } else if (controlling) {
                        Button({ DeviceHost.invite(active) }, Modifier.fillMaxWidth().padding(top = 12.dp)) {
                            Text(stringResource(R.string.pair_invite))
                        }
                    } else {
                        TextButton(::stopListening, Modifier.fillMaxWidth()) { Text(stringResource(R.string.pair_disable)) }
                    }
                } else if (waiting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    PairNote(R.string.pair_wait)
                    Text(draft.fingerprint, style = MaterialTheme.typography.titleLarge)
                } else {
                    if (scan != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (photo in listOf(false, true)) OutlinedButton({ scan(photo) }, Modifier.weight(1f)) {
                                Icon(painterResource(if (photo) R.drawable.photo else R.drawable.scan), null, Modifier.size(20.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(if (photo) R.string.photo else R.string.scan))
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Column(Modifier.fillMaxWidth().contentEntrance(manual)) {
                        key(manual) { JoinForm(draft, manual, external, ready, dispatch) }
                    }
                }
            }
        }
    }
    if (!external) approval?.let { attempt ->
        key(attempt) {
            // Consume the invitation at the decision, including a committed back gesture.
            val motion = rememberDialogMotion {}
            fun reject() = DeviceHost.gate.decide(attempt, false)
            fun dismiss() { if (reject()) motion.close() }
            KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = ::dismiss,
                title = { Text(stringResource(R.string.pair_pending)) },
                text = {
                    motion.BackPreview(::reject)
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(attempt.peer.name, style = MaterialTheme.typography.titleMedium)
                        Text(attempt.peer.pin.displayPin(), style = MaterialTheme.typography.titleLarge)
                        PairNote(R.string.pair_approve)
                        if (!controlling && peers.any { it.endpoint == null && it.id != attempt.peer.id })
                            PairNote(R.string.pair_approve_access)
                    }
                },
                confirmButton = {
                    Button({ DeviceHost.gate.decide(attempt, true) }, enabled = !motion.closing) {
                        Text(stringResource(R.string.automation_allow))
                    }
                },
                dismissButton = {
                    TextButton(::dismiss, enabled = !motion.closing) { Text(stringResource(android.R.string.cancel)) }
                })
        }
    }
}

@Composable
private fun JoinForm(draft: PairDraft, manual: Boolean, external: Boolean, ready: Boolean, dispatch: (PairAction) -> Unit) {
    if (!external) {
        if (manual) {
            PairField(R.string.pair_address, draft.address, 400) { draft.address = it }
            PairField(R.string.pair_pin, draft.pin, 19) { draft.pin = it }
            PairField(R.string.pair_code, draft.code, 8, numeric = true) { draft.code = it }
        } else PairField(R.string.pair_link, draft.link, 540) { draft.link = it }
        TextButton({ draft.manual = !manual; draft.failed = false }) {
            Text(stringResource(if (manual) R.string.pair_link else R.string.pair_manual))
        }
    }
    val target = if (manual) runCatching {
        PairTarget.manual(draft.address, draft.pin, draft.code)
    }.getOrNull() else PairTarget.parse(draft.link.trim())
    if (target != null) {
        SettingRow(Icons.Rounded.Lock, target.endpoint.text, target.pin.displayPin())
        PairNote(R.string.pair_check)
    } else if (!manual && draft.link.isNotBlank()) PairNote(R.string.pair_invalid, true)
    else PairNote(R.string.pair_hint)
    if (draft.failed) PairNote(if (draft.receiptMissing) R.string.pair_unconfirmed else R.string.pair_failure, true)
    Button({ if (target != null) dispatch(PairAction.Join(target)) },
        Modifier.fillMaxWidth(), enabled = target != null && ready) {
        Text(stringResource(R.string.pair_join))
    }
}

@Composable
private fun PairNote(id: Int, error: Boolean = false) {
    Text(stringResource(id), Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun InviteCode(active: DeviceHost.Binding, offer: PairInvite) {
    val context = LocalContext.current
    val link = remember(offer) { offer.target.link() }
    val matrix by produceState<com.google.zxing.common.BitMatrix?>(null, offer) {
        value = withContext(Dispatchers.Default) { QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0) }
    }
    fun remaining() = ((offer.deadline - SystemClock.elapsedRealtime() + 999) / 1000).toInt().coerceIn(0, 300)
    var seconds by remember(offer) { mutableIntStateOf(remaining()) }
    LaunchedEffect(offer) {
        while (DeviceHost.gate.active() && DeviceHost.gate.invite.value === offer) {
            seconds = remaining()
            delay(500)
        }
    }
    val label = stringResource(R.string.pair_invite)
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.pair_keep_open), style = MaterialTheme.typography.bodyMedium)
        Canvas(Modifier.size(244.dp).semantics { contentDescription = label }) {
            matrix?.let { drawModules(it) }
        }
        Text(stringResource(R.string.pair_countdown, seconds / 60, (seconds % 60).toString().padStart(2, '0')))
        Text(stringResource(R.string.pair_code) + " · " + offer.target.code, style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.pair_pin) + " · " + offer.target.pin.displayPin())
        Button({
            if (DeviceHost.gate.active() && DeviceHost.gate.invite.value === offer) {
                val clip = ClipData.newPlainText(label, link)
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                try {
                    checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                    if (Build.VERSION.SDK_INT < 33) context.automationMessage(R.string.pair_copied)
                } catch (_: Exception) { context.automationMessage(R.string.pair_failure) }
            }
        }) { Text(stringResource(R.string.pair_copy)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            OutlinedButton({
                if (DeviceHost.gate.active() && DeviceHost.gate.invite.value === offer) DeviceHost.invite(active)
            }) { Text(stringResource(R.string.pair_regenerate)) }
            TextButton({ if (DeviceHost.gate.invite.value === offer) DeviceHost.gate.cancel() }) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    }
}
