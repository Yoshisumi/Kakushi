package app.yoshisumi.kakushi

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File

private const val PHASE_CHANGED = "app.yoshisumi.kakushi.action.PHASE_CHANGED"
internal const val EXTRA_PAIRED_START = "app.yoshisumi.kakushi.extra.PAIRED_START"
internal const val EXTRA_PAIRED_STOP = "app.yoshisumi.kakushi.extra.PAIRED_STOP"
internal const val BOOT = "boot"
internal const val RESTORE_ONLY = "restore_only"
internal const val BOOT_FAILURE = "boot_failure"
internal val Context.automationPreferences get() = getSharedPreferences("automation", Context.MODE_PRIVATE)
internal val Context.controlComponent get() = ComponentName(this, AutomationControlActivity::class.java)
internal val Context.externalAllowed get() =
    packageManager.getComponentEnabledSetting(controlComponent) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

// A single writer in :concord. The process may exit immediately after publishing "idle".
// SharedPreferences caches would go stale across processes; rename publishes a complete record.
private val Context.phaseFile get() = File(noBackupFilesDir, "automation-phase")

internal fun Context.updateAutomation(phase: String, session: Long) {
    runCatching {
        val next = File(noBackupFilesDir, "automation-phase.tmp")
        next.writeText("${Process.myPid()}:$session:$phase")
        if (next.renameTo(phaseFile)) sendBroadcast(Intent(PHASE_CHANGED).setPackage(packageName))
    }
}

private fun Context.savedPhase(): String = runCatching { phaseFile.readText() }.getOrDefault("")
internal fun Context.lastStartedSession(): Long = automationPhase(savedPhase())?.session ?: 0L

private fun Context.livePhase(): String {
    val record = savedPhase()
    val processes = runCatching { getSystemService(ActivityManager::class.java)?.runningAppProcesses }.getOrNull()
    val pid = processes?.let { list ->
        list.firstOrNull { it.uid == Process.myUid() && it.processName == "$packageName:concord" }?.pid ?: 0
    }
    return tilePhase(record, pid)
}

internal fun Context.automationMessage(message: Int) {
    Toast.makeText(this, localizedContext(this).getString(message), Toast.LENGTH_LONG).show()
}

internal fun Context.stopConnection(targetSession: Long? = null): ComponentName? {
    val app = applicationContext as KakushiApp
    if (targetSession == null) app.starts.stop()
    app.proxy.cancelRestart(targetSession)
    val intent = Intent(this, ProxyService::class.java).setAction(STOP)
    if (targetSession != null) intent.putExtra(EXTRA_PAIRED_STOP, targetSession)
    return startService(intent)?.also { app.proxy.stopSent(targetSession) }
}

// Deliver the notification action in the UI process so STOP also cancels
// a queued start when the old service has already left the foreground.
class NotificationStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = notificationStopTarget(intent.action) ?: return
        if (runCatching { context.stopConnection(session) }.getOrNull() == null)
            context.automationMessage(R.string.no_service)
    }
}

// Only a tile or launcher tap may request a system prompt. Boot and external commands require
// existing consent, never launch an activity in the background, and never retry.
internal suspend fun Context.performCommand(
    command: AutomationCommand, external: Boolean = false,
    pairedStart: ((NetworkSettings) -> String?)? = null, pairedStop: Long? = null,
    approved: LocalStart? = null, requestConsent: ((Intent) -> Unit)? = null,
): Int? = try {
    val app = applicationContext as KakushiApp
    val permit = app.starts.permit
    val target = Intent(this, ProxyService::class.java)
    val phase = if (command == AutomationCommand.Toggle) withContext(Dispatchers.IO) { livePhase() } else null
    // A failed settings edit must not block a disconnect. Use STOP rather
    // than TOGGLE here so racing shutdown can never bypass startup checks.
    if (command.stopOnly(phase)) {
        when {
            external && !externalAllowed -> null
            stopConnection(pairedStop) == null -> R.string.no_service
            else -> null
        }
    } else {
        val stamp = routingWrites.automationStamp()
        val version = ProfileStore.changes.value
        val state = app.proxy.state
        val receiver = state.sessionId
        val (routing, lastLive) = withContext(Dispatchers.IO) {
            val store = profileStore()
            approved?.verify(store, lastStartedSession())
            if (!store.hasActiveConfig()) null to 0L else {
                target.putExtra("language", currentLanguage(this@performCommand))
                networkSettings() to if (requestConsent != null) lastStartedSession() else 0L
            }
        }
        val ticket = if (routing != null) pairedStart?.invoke(routing) else null
        when {
            external && !externalAllowed -> null
            permit.cancelled -> R.string.canceled
            state.importing || state.preparing -> R.string.import_busy
            stamp == null || stamp != routingWrites.automationStamp() -> R.string.net_io_error
            routing == null -> R.string.automation_no_profile
            pairedStart != null && ticket == null -> R.string.denied
            approved != null && (command != AutomationCommand.Start || !state.idle ||
                state.sessionId != receiver || !routing.useVpn) -> R.string.start_retry
            routing.useVpn && VpnService.prepare(this) != null -> {
                if (requestConsent == null) R.string.automation_permission else {
                    val start = withContext(Dispatchers.IO) { profileStore().localStart(version, lastLive, permit) }
                    val action = app.starts.offer(start)
                    try { requestConsent(Intent(this, AutomationVpnActivity::class.java).setAction(action)) }
                    catch (e: Exception) {
                        app.starts.take(action)
                        throw e
                    }
                    null
                }
            }
            else -> {
                if (command == AutomationCommand.Toggle) target.action = TOGGLE
                if (ticket != null) target.putExtra(EXTRA_PAIRED_START, ticket)
                if (approved != null) target.putExtra(EXTRA_LOCAL_START, approved.vpnKey(routing, receiver))
                val service = if (Build.VERSION.SDK_INT >= 26) startForegroundService(target) else startService(target)
                if (service == null) R.string.no_service else null
            }
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (_: ProfileConflict) {
    R.string.start_retry
} catch (_: java.io.IOException) {
    R.string.net_io_error
} catch (_: IllegalArgumentException) {
    R.string.net_io_error
} catch (_: Exception) {
    R.string.denied
}

class AutomationBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val update = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!update && intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = app.automationPreferences
                if (!prefs.getBoolean(BOOT, false)) return@launch
                if ((update || prefs.getBoolean(RESTORE_ONLY, true)) &&
                    automationPhase(app.savedPhase())?.phase != "running") return@launch
                val error = withContext(Dispatchers.Main) { app.performCommand(AutomationCommand.Start) }
                // Already on IO. Complete the write before the receiver releases the process.
                prefs.edit(commit = true) { putBoolean(BOOT_FAILURE, error != null) }
            } finally { pending.finish() }
        }
    }
}

// Disabled in the manifest; the user enables this component explicitly. Check
// again at dispatch so a queued Intent cannot outlive a settings change.
class AutomationControlActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val action = intent.action
        val hasData = intent.data != null || intent.type != null
        intent = Intent()
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            try {
                if (savedInstanceState == null) externalCommand(externalAllowed, action, hasData)?.let {
                    performCommand(it, external = true)?.let { message -> automationMessage(message) }
                }
            } finally {
                finish()
            }
        }
    }
}

class LauncherActionActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val command = shortcutCommand(intent.action, intent.data != null || intent.type != null)
        lifecycleScope.launch {
            try {
                if (savedInstanceState == null && command != null)
                    performCommand(command) { startActivity(it) }?.let { automationMessage(it) }
            } finally { finish() }
        }
    }
}

class AutomationTileService : TileService() {
    private var listening = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshing: Job? = null
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!listening) {
            ContextCompat.registerReceiver(this, changes, IntentFilter(PHASE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
        }
        refresh()
    }

    override fun onStopListening() {
        refreshing?.cancel()
        if (listening) unregisterReceiver(changes)
        listening = false
        super.onStopListening()
    }

    private fun refresh() {
        refreshing?.cancel()
        refreshing = scope.launch {
            val phase = withContext(Dispatchers.IO) { livePhase() }
            if (listening) show(phase)
        }
    }

    private fun show(phase: String) {
        val tile = qsTile ?: return
        val status = localizedContext(this).getString(when (phase) {
            "running" -> R.string.running
            "starting" -> R.string.starting
            "stopping" -> R.string.stopping
            "checking" -> R.string.checking
            else -> R.string.idle
        })
        tile.state = when (phase) {
            "running", "starting" -> Tile.STATE_ACTIVE
            "stopping" -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = "Kakushi"
        tile.contentDescription = "Kakushi · $status"
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = status
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = status
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // TileService acquired the PendingIntent overload in API 34. Only the
    // Intent overload exists on the supported Android 7–13 devices.
    @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
    private fun toggle() = scope.launch {
        performCommand(AutomationCommand.Toggle) { activity ->
            activity.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this@AutomationTileService, 0, activity, PendingIntent.FLAG_IMMUTABLE))
            } else startActivityAndCollapse(activity)
        }?.let { automationMessage(it) }
    }
}

// Private tile/shortcut entry. Do not accept a permission Intent from the caller.
class AutomationVpnActivity : ComponentActivity() {
    private val draft by lazy { ViewModelProvider(this)[LocalConsent::class.java] }
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) startPrepared() else {
            draft.take()
            automationMessage(R.string.canceled)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            if (draft.pending == null) finish()
            return
        }
        val start = (application as KakushiApp).starts.take(intent.action) ?: return finish()
        try {
            start.checkSelection()
            draft.pending = start
            val request = VpnService.prepare(this)
            if (request == null) startPrepared() else consent.launch(request)
        } catch (_: ProfileConflict) {
            automationMessage(R.string.start_retry)
            finish()
        } catch (_: RuntimeException) {
            draft.take()
            automationMessage(R.string.no_tun)
            finish()
        }
    }

    private fun startPrepared() {
        val start = draft.take() ?: return finish()
        lifecycleScope.launch {
            // The shortcut may be the only UI. Bind just long enough to
            // validate the receiving service after the system prompt.
            val proxy = (application as KakushiApp).proxy
            try {
                proxy.startPage(false)
                withTimeout(5_000) { awaitDeviceControlState { proxy.state.phase != "checking" } }
                performCommand(AutomationCommand.Start, approved = start)?.let { automationMessage(it) }
            } catch (_: TimeoutCancellationException) {
                automationMessage(R.string.no_service)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                automationMessage(R.string.no_service)
            } finally {
                proxy.stopPage(false)
                finish()
            }
        }
    }
}
