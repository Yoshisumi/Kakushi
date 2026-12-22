package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

// HomeActivity owns the draft and any confirmed revocation, even while this
// tab is absent or the Activity is recreated during a remote command.
internal class PeerEditor : ViewModel() {
    enum class Load { Pending, Loading, Ready, Failed }
    var load by mutableStateOf(Load.Pending)
        private set
    var editing by mutableStateOf<DevicePeer?>(null)
        private set
    var name by mutableStateOf("")
    var address by mutableStateOf("")
    var removing by mutableStateOf(false)
    var saving by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set

    fun resume(app: Context) {
        // A save may have finished without a dialog to run its exit animation.
        val peer = editing
        if (peer != null && !saving && (saved || DeviceStore.peers.value.none { it === peer })) open(null)

        // DeviceStore publishes subsequent changes. Only retry a failed read.
        if (load == Load.Ready || load == Load.Loading) return
        load = Load.Loading
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { DeviceStore.load(app) }
                load = Load.Ready
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                load = Load.Failed
            }
        }
    }

    fun open(peer: DevicePeer?) {
        if (saving) return
        editing = peer
        name = peer?.name.orEmpty()
        address = peer?.endpoint?.text.orEmpty()
        removing = false
        saved = false
    }

    fun save(app: Context, endpoint: PairAddress?) {
        val peer = editing ?: return
        if (saving || saved || !removing && peer.endpoint != null && endpoint == null) return
        val updated = if (removing) null else DevicePeer(peer.pin, deviceName(name),
            if (peer.endpoint == null) null else endpoint, peer.fullAccess)
        saving = true
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (updated == null) DeviceHost.revoke(app, peer)
                else withContext(Dispatchers.IO) {
                    DeviceStore.change(app, peer.id, updated, peer)
                }
                saved = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                app.automationMessage(R.string.pair_failure)
            } finally {
                saving = false
            }
        }
    }
}

@Composable
internal fun HomeActivity.DevicesPage() {
    val editor = remember(this) { ViewModelProvider(this)[PeerEditor::class.java] }
    val peers = DeviceStore.peers.collectAsStateWithLifecycle().value
    val host by DeviceHost.endpoint.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    var opening by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        opening = false
        editor.resume(applicationContext)
    }
    fun open(intent: Intent) {
        if (opening || isFinishing || lifecycle.currentState != Lifecycle.State.RESUMED) return
        opening = true
        haptics.step()
        startActivity(intent)
    }
    fun pair(share: Boolean = false) {
        open(Intent(this, PairingActivity::class.java).putExtra("host", share))
    }
    // Keep the scroll position, but never save the LazyColumn's peer keys (pins).
    val outgoing = peers.filter { it.endpoint != null }
    val incoming = peers.filter { it.endpoint == null }
    val hasHost = incoming.isNotEmpty() || host != null
    val twoSections = hasHost && outgoing.isNotEmpty()
    val panes = rememberTabPanes(if (twoSections) outgoing.size + 1 else 0, peers.isNotEmpty())
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        // A short placeholder would clamp the restored index before the first
        // non-empty snapshot reaches the UI, even if the read already finished.
        val visibleList = if (peers.isEmpty()) rememberLazyListState() else panes.first
        val controlled: LazyListScope.() -> Unit = {
            item { Section(stringResource(R.string.pair_local)) }
            item {
                SettingRow(Icons.Rounded.Settings, stringResource(R.string.pair_control),
                    host?.published?.text ?: stringResource(R.string.idle), last = incoming.isEmpty()) { pair(true) }
            }
            itemsIndexed(incoming, key = { _, p -> p.id }) { index, peer ->
                val access = stringResource(if (peer.fullAccess) R.string.remote_complete else R.string.remote_basic)
                Box(Modifier.animateItem()) {
                    SettingRow(Icons.Rounded.Lock, peer.name, "$access · ${peer.pin.displayPin()}",
                        first = false, last = index == incoming.lastIndex) { editor.open(peer) }
                }
            }
        }
        TabBody(visibleList, panes.second, second = controlled.takeIf { twoSections }) {
            if (peers.isEmpty()) item {
                when (editor.load) {
                    PeerEditor.Load.Failed -> Text(stringResource(R.string.read_failed), color = MaterialTheme.colorScheme.error)
                    PeerEditor.Load.Ready -> Column(Modifier.animateItem().fillMaxWidth().padding(top = 64.dp, bottom = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Icon(ImageVector.vectorResource(R.drawable.tab_devices), null, Modifier.size(76.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button({ pair() }) {
                            Icon(Icons.Rounded.Add, null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.pair_devices))
                        }
                    }
                    else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            if (outgoing.isNotEmpty()) {
                item { Section(stringResource(R.string.pair_remote)) }
                itemsIndexed(outgoing, key = { _, p -> p.id }) { index, peer ->
                    Row(Modifier.animateItem().fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            SettingRow(Icons.Rounded.PlayArrow, peer.name, peer.endpoint?.text,
                                first = index == 0, last = index == outgoing.lastIndex) {
                                open(Intent(this@DevicesPage, DeviceControlActivity::class.java)
                                    .putExtra("device", peer.id))
                            }
                        }
                        Action(stringResource(R.string.pair_edit), Icons.Rounded.Edit) { editor.open(peer) }
                    }
                }
            }
            if (hasHost && outgoing.isEmpty()) controlled()
        }
        editor.editing?.let { peer -> key(peer) { EditPeer(editor, peer) } }
    }
}

@Composable
private fun HomeActivity.EditPeer(editor: PeerEditor, peer: DevicePeer) {
    val name = editor.name
    val address = editor.address
    val endpoint = remember(address) { runCatching { PairAddress.parse(address.trim()) }.getOrNull() }
    val removing = editor.removing
    val motion = rememberDialogMotion { editor.open(null) }
    val saving = editor.saving || editor.saved || motion.closing
    LaunchedEffect(editor.saved) { if (editor.saved) motion.close() }
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { if (!saving) motion.close() },
        title = { Text(stringResource(if (removing) R.string.pair_forget else R.string.pair_edit)) },
        text = {
            motion.BackPreview { !editor.saving }
            Column(Modifier.contentEntrance(removing).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (removing) Text(stringResource(if (peer.endpoint == null) R.string.pair_revoke_note
                    else R.string.pair_forget_note, peer.name))
                else {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        PairField(R.string.p_name, name, 48) { if (!saving) editor.name = it }
                        if (peer.endpoint != null) PairField(R.string.pair_address, address, 400) { if (!saving) editor.address = it }
                    }
                    Text(peer.pin.displayPin(), style = MaterialTheme.typography.bodyMedium)
                    TextButton({ editor.removing = true }, enabled = !saving) {
                        Text(stringResource(R.string.pair_forget), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            Button({ editor.save(applicationContext, endpoint) }, enabled = !saving && (removing ||
                name.isNotBlank() && (peer.endpoint == null || endpoint != null))) {
                Text(stringResource(if (removing) R.string.pair_forget else R.string.p_save))
            }
        },
        dismissButton = {
            TextButton({ motion.close() }, enabled = !saving) { Text(stringResource(android.R.string.cancel)) }
        })
}
