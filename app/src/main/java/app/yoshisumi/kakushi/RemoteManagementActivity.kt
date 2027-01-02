package app.yoshisumi.kakushi

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import org.json.JSONObject

internal suspend fun KakushiApp.handleManagement(
    op: String, args: JSONObject, input: File?, output: File, authorized: () -> Boolean,
    confirmCommit: () -> Unit,
): JSONObject = withContext(Dispatchers.Main.immediate) {
    val client = proxy
    val state = client.state
    val previous = state.sessionId
    try {
        client.startPage(false)
        withTimeoutOrNull(6000L) { awaitDeviceControlState { state.phase != "checking" } }
            ?: throw DeviceControlFailure("timeout")
        controlCheck(authorized(), "denied")
        controlCheck(state.sessionId != 0L &&
            !(state.idle && state.sessionId == previous && state.error == R.string.no_service), "offline")
        when {
            op.startsWith("profiles.") -> manageProfiles(op, args, input, output, confirmCommit)
            op.startsWith("settings.") -> manageSettings(op, args, input, confirmCommit)
            op.startsWith("tools.") -> manageTools(op, args)
            else -> throw DeviceControlFailure("invalid")
        }
    } finally {
        client.stopPage(false)
    }
}

// Hold the approved outbound record, not just its display name or its mutable
// route. A stale screen cannot accidentally send an upload to a re-paired peer.
internal class RemoteDevice private constructor(
    private val app: KakushiApp, private val peer: DevicePeer, val openWrt: OpenWrtCapabilities?,
) {
    val name = peer.name
    val id = peer.id
    val router get() = openWrt != null

    companion object {
        suspend fun connect(app: KakushiApp, peer: DevicePeer): RemoteDevice {
            val reply = app.sendDeviceCommand(peer, DeviceControlRequest("status").json())
            if (reply.opt("ok") != true) throw DeviceControlFailure(reply.optString("error", "failed"))
            val device = RemoteDevice(app, peer, null)
            val features = negotiateOpenWrt(DeviceControlStatus(reply)) { op, args ->
                withTimeoutOrNull(12_000L) { device.call(op, args) } ?: throw DeviceControlFailure("timeout")
            }
            controlCheck(DeviceStore.peers.value.any { it === peer }, "denied")
            return if (features == null) device else RemoteDevice(app, peer, features)
        }
    }

    fun routes() = app.deviceRoutes(checkNotNull(peer.endpoint))
    suspend fun control(command: JSONObject) = app.sendDeviceCommand(peer, command).also {
        if (command.opt("op") == "status" && it.opt("ok") == true) {
            controlCheck(it.opt("management") == true, "denied")
            controlCheck(if (openWrt === OpenWrtCapabilities.legacy) !it.has("platform")
                else it.opt("platform") == "openwrt", "stale")
        }
    }

    // Use the same grant for the command owner and for the transport. An ID
    // alone may refer to a replacement record after a route edit.
    fun bind(writes: RemoteWrites) = writes.bind(peer)

    suspend fun call(
        op: String, args: JSONObject = JSONObject(), input: File? = null, output: File? = null,
    ): JSONObject {
        fun current() = DeviceStore.peers.value.any { it === peer }
        controlCheck(current(), "denied")
        controlCheck(openWrt?.allows(op) != false, "openwrt")
        return app.contact(checkNotNull(peer.endpoint), peer.pin, joining = false, managing = true) { channel ->
            DeviceHost.operations.run(peer, ::current) {
                try {
                    channel.requestRemote(op, args, input, output, ::current)
                } catch (e: DeviceControlFailure) {
                    if (router && e.code == "local") throw DeviceControlFailure("openwrt")
                    throw e
                }
            }
        }
    }
}

internal fun remoteError(e: Exception): Int = when ((e as? DeviceControlFailure)?.code) {
    "denied" -> R.string.remote_reapprove
    "busy" -> R.string.device_control_busy
    "stale" -> R.string.device_control_changed
    "timeout" -> R.string.device_control_timeout
    "unconfirmed" -> R.string.remote_unconfirmed
    "local" -> R.string.remote_on_device
    "openwrt" -> R.string.openwrt_local
    "profile" -> R.string.device_control_profile
    "failed", "invalid" -> R.string.device_control_failed
    else -> if (e is SocketTimeoutException) R.string.device_control_timeout else R.string.device_control_offline
}

internal enum class RemoteArea { Profiles, Settings, Tools }

// Keep the original grant for as long as the Activity's drafts and pickers
// survive. Recreating a window must not silently switch them to a new grant.
internal class ManagementTarget : ViewModel() {
    var peer by mutableStateOf<DevicePeer?>(null)
        private set
    var remote by mutableStateOf<RemoteDevice?>(null)
        private set

    suspend fun connect(app: KakushiApp, target: DevicePeer) {
        if (remote == null) remote = RemoteDevice.connect(app, target)
    }

    suspend fun load(app: KakushiApp, id: String) {
        if (peer != null) return
        peer = withContext(Dispatchers.IO) {
            DeviceStore.load(app)
            DeviceStore.peers.value.single { it.id == id && it.endpoint != null }
        }
    }
}

// A normal private Activity per destination. Intent arguments are the public
// peer ID and an enum; never carry the transport, files, or configuration text.
class RemoteManagementActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (television) return finish()
        val id = intent.getStringExtra("device") ?: return finish()
        val area = RemoteArea.entries.firstOrNull { it.name == intent.getStringExtra("area") } ?: return finish()
        val app = application as KakushiApp
        val target = ViewModelProvider(this)[ManagementTarget::class.java]
        setContent {
            KakushiTheme {
                LaunchedEffect(id) {
                    try {
                        target.load(app, id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        automationMessage(R.string.device_control_offline)
                        finish()
                    }
                }
                val peer = target.peer
                if (peer == null) {
                    Page(getString(R.string.device_control_title), back = ::finish) {
                        item { CircularProgressIndicator() }
                    }
                    return@KakushiTheme
                }
                // Start collecting after the initial load: the empty state
                // before loading from disk is not a revocation.
                val peers by DeviceStore.peers.collectAsStateWithLifecycle()
                if (peers.none { it === peer }) {
                    LaunchedEffect(peer) { finish() }
                } else if (!showLanPermission(peer, peer.name)) {
                    // A restored Activity must authenticate and negotiate for its
                    // own grant. No capability or platform comes from the Intent.
                    val remote = target.remote
                    if (remote == null) {
                        var error by remember(peer) { mutableIntStateOf(0) }
                        InspectWhileVisible(peer, error) {
                            if (error == 0) try {
                                target.connect(app, peer)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = remoteError(e)
                            }
                        }
                        Page(peer.name, back = ::finish) {
                            item {
                                if (error == 0) CircularProgressIndicator()
                                else SettingRow(Icons.Rounded.Refresh, stringResource(R.string.net_retry),
                                    stringResource(error), multilineSummary = true) { error = 0 }
                            }
                        }
                        return@KakushiTheme
                    }
                    if (area == RemoteArea.Profiles && remote.openWrt?.profiles == false ||
                        area == RemoteArea.Tools && remote.openWrt?.tools?.isEmpty() == true) {
                        Page(peer.name, back = ::finish) { item { SectionNote(stringResource(R.string.openwrt_local)) } }
                        return@KakushiTheme
                    }
                    when (area) {
                        RemoteArea.Profiles -> RemoteProfilesPage(remote, ::finish)
                        RemoteArea.Settings -> if (remote.router) OpenWrtSettingsPage(remote, ::finish)
                            else RemoteSettingsPage(remote, ::finish)
                        RemoteArea.Tools -> RemoteToolsPage(remote, ::finish)
                    }
                }
            }
        }
    }
}
