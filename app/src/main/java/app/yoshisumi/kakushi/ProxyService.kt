package app.yoshisumi.kakushi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.*
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal object ProfileBridge {
    init { System.loadLibrary("profile") }
    private external fun call(request: ByteArray): ByteArray
    fun query(action: String, args: JSONObject = JSONObject()): JSONObject {
        val request = args.put("action", action).toString().encodeToByteArray()
        return JSONObject(call(request).decodeToString())
    }
}

internal const val CLIENT = "app.yoshisumi.kakushi.CLIENT"
internal const val STATUS = 1
internal const val SELECT = 3
internal const val MODE = 4
internal const val INSPECT = 5
internal const val CANCEL_PROBE = 6
internal const val RESTART_STOP = 7
internal const val RESUME_CAPTURE = 8

class ProxyService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val session = SessionWorker { reason -> main.post { disconnect(reason) } }
    private val worker = session.active
    private val tools = session.tools
    private val probes = ManualProbes<Pair<IBinder, Int>>(tools) { key, job -> key.first.watchProbe(job) }
    private lateinit var backend: ConcordBackend
    private lateinit var selections: CoreSelections
    @Volatile private var startingStore: ProfileStore? = null
    private val providerCheck = AtomicBoolean()
    private val recorder by lazy { UsageRecorder(noBackupFilesDir, fresh = { backend.recordingBaseline() }) }
    private val usage by lazy { UsageCollector(backend, ::coreLost) }
    private var finishing = false
    private var statusPending = false
    // This service process owns exactly one core lifetime. This id survives
    // Activity rebinds but changes even on an immediate restart of the core.
    private val sessionId = SystemClock.elapsedRealtimeNanos()
    private var phase = "idle"
        set(value) {
            if (field == value) return
            field = value
            updateAutomation(value, sessionId)
        }
    private var ownTun = false
    private var applied = ""
    private var speedsEnabled = false
    private var transparent: RootCapture? = null
    private var vpnWifi: VpnWifiObserver? = null
    private var locationForeground = false
    private var vpnSwitch: VpnWifiSwitch? = null
    private var vpnLogging = false
    @Volatile private var pauseId = 0L
    private val bypassed get() = pauseId != 0L
    private val links: SessionUplink = SessionUplink { uplink.read(ownTun, rootCapture = transparent != null) }
    private val networkRefresh = UplinkRefresh(worker, links) { link, changed ->
        try {
            backend.network(link, changed)
            refreshPolicy()
        }
        catch (error: CoreFailure) { session.interrupt(error.reason) }
        catch (_: Exception) { coreLost() }
    }
    private val uplink by lazy {
        UplinkObserver(getSystemService(ConnectivityManager::class.java)!!, main) {
            vpnWifi?.refresh()
            when (phase) {
                "starting" -> tools.launch { links.notifyStartup() }
                "running" -> networkRefresh.changed()
            }
        }
    }
    private var language = ""
    private var client: Messenger? = null
    private var restartReply: Messenger? = null
    private var cleanedForRestart = false
    private val channel = Messenger(Handler(Looper.getMainLooper()) { message ->
        val target = message.replyTo ?: return@Handler true
        val id = message.arg1
        val what = message.what
        if (what == CANCEL_PROBE) {
            probes.cancel(target.binder to id)
            return@Handler true
        }
        val args = message.data
        if (what == RESTART_STOP) {
            if (phase == "running" && args.getLong("session") == sessionId) {
                restartReply = target
                disconnect()
            } else restartResult(target, false)
            return@Handler true
        }
        client = target
        if (what == RESUME_CAPTURE) {
            // Private, one-way intent for this pause only. Never resolve it
            // as a toggle or a START, even after a service restart.
            val pause = args.getLong("pause")
            if (phase == "running" && args.getLong("session") == sessionId && pause != 0L && pause == pauseId) {
                worker.launch { refreshPolicy(pause) }
            } else report()
        } else if (what == INSPECT) {
            val operation = args.getString("operation").orEmpty()
            if (phase != "running") {
                report(what, JSONObject().put("error", "offline"), id, target)
                return@Handler true
            }
            val inspect: suspend () -> Unit = {
                val result = try {
                    val params = JSONObject(args.getString("args") ?: "{}")
                    when (operation) {
                        SESSION_USAGE -> usage.query(params)
                        "inspectDelay" -> backend.probe(params)
                        else -> backend.inspect(operation, params)
                    }
                } catch (_: Exception) { JSONObject().put("error", "failed") }
                currentCoroutineContext().ensureActive()
                // Large inspection pages are already built off the main
                // dispatcher. Keep their JSON encoding there as well.
                val payload = result.put("phase", "running").toString()
                main.post { deliver(what, payload, id, target) }
            }
            when (operation) {
                "inspectDelay" -> probes.submit(target.binder to id, inspect)
                SESSION_USAGE -> worker.launch { inspect() }
                else -> tools.launch { inspect() }
            }
        } else if (phase != "running") {
            report()
        } else if (what != STATUS || !statusPending) {
            if (what == STATUS) statusPending = true
            worker.launch {
                val result = try {
                    when (what) {
                        SELECT -> {
                            val group = args.getString("group").orEmpty()
                            val node = args.getString("node").orEmpty()
                            val close = session.select({ backend.select(group, node) }) { selections.select(group, node) }
                            if (close && isActive) backend.inspect("inspectCloseAll", JSONObject()).checkedCoreResult()
                        }
                        MODE -> backend.mode(args.getString("mode").orEmpty())
                    }
                    ensureActive()
                    val status = backend.status()
                    if (what == STATUS && id != 0) {
                        status.put("todayAt", SystemClock.elapsedRealtime()).withToday(recorder::previewToday)
                    } else status
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CoreFailure) {
                    if (e.reason == "core_lost") {
                        coreLost()
                        return@launch
                    }
                    JSONObject().put("error", e.reason)
                } catch (_: Exception) {
                    JSONObject().put("error", "failed")
                }
                main.post {
                    if (what == STATUS) statusPending = false
                    if (phase == "running") report(what, result, id, target)
                }
            }
        }
        true
    })

    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == CLIENT) channel.binder else super.onBind(intent)

    private fun report(what: Int = STATUS, result: JSONObject = JSONObject(), id: Int = 0, target: Messenger? = client) {
        if (phase == "running") result.put("applied", applied).put("pause", pauseId)
        deliver(what, result.put("phase", phase).put("session", sessionId).toString(), id, target)
    }

    private fun deliver(what: Int, payload: String, id: Int, target: Messenger?) {
        val msg = Message.obtain(null, what, id, 0)
        msg.data = Bundle().apply {
            putString("data", if (payload.length < 180_000) payload
                else """{"phase":"running","error":"large"}""")
        }
        try { target?.send(msg) } catch (_: RemoteException) { if (client == target) client = null }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // An explicit STOP also wins during the teardown of a restart.
        if (intent?.action == STOP) {
            if (intent.getLongExtra(EXTRA_PAIRED_STOP, sessionId) != sessionId) {
                if (phase == "idle") stopSelf(startId)
                return START_NOT_STICKY
            }
            restartReply?.let { restartResult(it, false) }
            restartReply = null
        }
        // A launcher action or tile can race a phase file write. Resolve the
        // request against the live service, never against a cached UI value.
        when (serviceCommand(intent?.action, phase)) {
            AutomationCommand.Stop -> disconnect()
            AutomationCommand.Start -> startSession(intent)
            else -> if (phase == "idle") stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startSession(intent: Intent?) {
        phase = "starting"
        session.prepareReports {
            runCatching { ServiceFailure(noBackupFilesDir).prepareStart() }
            runCatching { getSystemService(NotificationManager::class.java)?.cancel(11) }
        }
        language = intent?.getStringExtra("language").orEmpty()
        val pairedStart = if (intent?.hasExtra(EXTRA_PAIRED_START) == true)
            intent.getStringExtra(EXTRA_PAIRED_START).orEmpty() else null
        val localStart = if (intent?.hasExtra(EXTRA_LOCAL_START) == true)
            intent.getStringExtra(EXTRA_LOCAL_START).orEmpty() else null
        if (!session.promote { foreground(R.string.loading) }) return
        uplink.start()
        report()
        worker.launch {
            val error = try {
                connect(pairedStart, localStart)
            } catch (_: LinkageError) {
                "library"
            } catch (_: EmptyAccessListException) {
                "empty_access"
            } catch (e: CancellationException) {
                throw e
            } catch (e: CoreFailure) {
                e.serviceReason
            } catch (_: Exception) {
                "tun"
            }
            main.post {
                if (phase != "starting" || !worker.isActive) return@post
                if (error != null) finishSession(error)
                else {
                    phase = "running"
                    if (!session.promote { foreground(activeText) }) return@post
                    observeSession()
                    report()
                    if (!bypassed) GeoUpdates.onConnected(this@ProxyService)
                }
            }
        }
    }

    private val activeText get() = if (bypassed) R.string.net_paused else R.string.active

    private fun refreshPolicy(resume: Long = 0L) {
        try {
            val root = transparent
            val next = if (root != null) {
                root.checkAlive()
                if (!root.refresh(backend::recordPolicy, resume)) return
                root.pauseId
            } else {
                val vpn = vpnSwitch ?: return
                if (!vpn.apply(resume)) return
                vpn.pauseId
            }
            val updateNotification = bypassed != (next != 0L)
            pauseId = next
            if (vpnLogging && updateNotification) backend.recordPolicy(!bypassed)
            main.post {
                if (phase == "running" && worker.isActive) {
                    if (updateNotification && !session.promote { foreground(activeText) }) return@post
                    if (updateNotification && !bypassed) GeoUpdates.onConnected(this)
                    report()
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (error: CoreFailure) { session.interrupt(error.serviceReason) }
        catch (_: EmptyAccessListException) { session.interrupt("empty_access") }
        catch (_: Exception) { if (vpnSwitch != null) session.interrupt("tun") else coreLost() }
    }

    private fun observeSession() {
        networkRefresh.changed()
        if (transparent != null) worker.launch {
            while (isActive) {
                // BSSID roaming need not replace the default network.
                delay(if (transparent?.monitor == true) 8_000 else 2_000)
                refreshPolicy()
            }
        }
        worker.launch {
            val requested = speedsEnabled
            var notify = requested && canNotify("proxy")
            var lastSample = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(if (notify) 2_000 else 60_000)
                val speeds = try { backend.status() } catch (_: Exception) { coreLost(); break }
                val now = SystemClock.elapsedRealtime()
                if (now - lastSample >= 60_000) {
                    recorder.sample(speeds)
                    runCatching { usage.sample() }
                    lastSample = now
                    notify = requested && canNotify("proxy")
                }
                if (notify) main.post { if (phase == "running" && !bypassed) foreground(activeText, speeds) }
            }
        }
        worker.launch {
            while (isActive) {
                delay(15_000)
                session.checkHealth(backend::checkHealth)
            }
        }
    }

    private fun providersChanged() {
        // RPC events arrive on the single reply reader. Re-enter the serial
        // service worker instead of blocking the reader on its own response.
        if (providerCheck.compareAndSet(false, true)) worker.launch {
            providerCheck.set(false)
            try { backend.checkProviders() }
            catch (e: CoreFailure) { session.interrupt(e.serviceReason) }
            catch (_: Exception) { coreLost() }
        }
    }

    private fun coreLost() = session.interrupt("core_lost")

    private fun connect(pairedStart: String?, localStart: String?): String? {
        val store = profileStore()
        store.beginSession()
        store.clearConcordStaging()
        lateinit var settings: ConnectionSettings
        recorder.sample(0, 0)
        val ports = store.snapshot {
            settings = connectionSettings()
            val routing = settings.routing
            // Routing may have changed since the paired controller's preflight.
            // Reject the actual snapshot before any Root helper can invoke su.
            if (pairedStart != null && routing.useRoot) throw CoreFailure("permission")
            ownTun = routing.useVpn
            speedsEnabled = settings.speeds
            if (routing.useVpn && settings.wifi?.enabled == true) {
                val policy = requireNotNull(settings.wifi)
                vpnLogging = policy.logging
                vpnSwitch = VpnWifiSwitch { capture ->
                    worker.ensureActive()
                    backend.capture(capture)
                }
                // Request the optional foreground type while the initiating
                // activity is still visible, before potentially slow downloads.
                if (policy.needsVpnIdentity && Build.VERSION.SDK_INT >= 29) main.post {
                    if (worker.isActive && hasWifiPrecision() && wifiLocationEnabled()) ensureWifiLocation()
                }
            }
            val overrides = settings.overrides
            val profile = try {
                val current = store.list().singleOrNull { it.active } ?: throw CoreFailure("read")
                if (pairedStart != null && pairedStart != current.pairedStartKey(sessionId)) throw CoreFailure("profile")
                if (localStart != null && localStart != current.localStartKey(routing, sessionId)) throw CoreFailure("profile")
                val dir = store.resolve(current, "")
                if (store.resolve(current, CONFIG).isEncryptedProfile()) throw CoreFailure("concord_encrypted")
                // A regenerated YAML can advance the profile's revision.
                val rules = store.extraRules(current)
                val sources = refreshCompositeBeforeSession(store, current, overrides)
                applied = settings.stamp(store.launchInputs(), Build.VERSION.SDK_INT)
                selections = CoreSelections(noBackupFilesDir, dir, sources, settings.core.kernel)
                JSONObject().put("directory", dir.path)
                    .put("geoSource", readGeoSource(noBackupFilesDir)?.id ?: "manual")
                    .put("resourceDirectory", store.globalGeoStore().directory.path)
                    .put("rules", JSONArray(rules)).put("args", overrides)
            } catch (e: CoreFailure) { throw e }
            catch (_: EncryptedProfile) { throw CoreFailure("concord_encrypted") }
            catch (_: Exception) { throw CoreFailure("profile") }
            selections.open()
            // Concord keeps a reference to the same source-aware choices that
            // subsequent provider events and manual selections will validate.
            if (routing.useRoot) {
                transparent = RootCapture(this, settings) { worker.ensureActive() }
                transparent?.prepare(profile)
            }
            backend = ConcordBackend(this, settings.core, routing, selections, ::providersChanged, ::coreLost)
            startingStore = store
            worker.ensureActive()
            try { backend.start(profile.put("selections", selections.current()), links) }
            finally { links.finishStartup() }
        }
        startingStore = null
        worker.ensureActive()
        // Drain updates received during the end of native startup before the
        // first TUN packet can reach Concord.
        links.refresh(publish = backend::network)
        worker.ensureActive()
        val routing = settings.routing
        if (!routing.routeSystemTraffic) return if (ports.any) null else "local"
        transparent?.let {
            it.configure(backend.fakeIpRoutes)
            worker.ensureActive()
            it.refresh(backend::recordPolicy)
            pauseId = it.pauseId
            return null
        }
        attachVpn(settings, ports.mixed)
        vpnSwitch?.let { vpn ->
            if (vpnLogging) backend.recordPolicy(true)
            main.post { monitorWifi(requireNotNull(settings.wifi), vpn) }
        }
        return null
    }

    private fun ensureWifiLocation(): Boolean {
        if (Build.VERSION.SDK_INT < 29 || locationForeground) return true
        if (!worker.isActive) return false
        locationForeground = true
        return session.promote { foreground(if (phase == "running") activeText else R.string.loading) } &&
            locationForeground
    }

    private fun monitorWifi(policy: WifiPolicy, switch: VpnWifiSwitch) {
        if (!worker.isActive) return
        vpnWifi = VpnWifiObserver(this, policy, uplink, ::ensureWifiLocation, backend::recordObservation) { capture ->
            switch.publish(capture)
            worker.launch { refreshPolicy() }
        }.also { it.start() }
    }

    private fun attachVpn(settings: ConnectionSettings, port: Int) {
        val routing = settings.routing
        // Exclude the entire app UID to keep provider downloads, DNS and outbound
        // sockets off our own TUN, including sockets opened before attach().
        val builder = networkBuilder(port, routing, settings.core.mtu, backend.fakeIpRoutes)
        session.attach(builder::establish) { device ->
            // Establishing a TUN can itself change the active network. Re-read
            // even if Android's callback has not arrived. While still owned
            // by the framework, the descriptor is closed on failure or stop.
            links.refreshActive(worker, backend::network)
            backend.attach(device.detachFd(), routing)
        }
    }

    private fun stopWifi() {
        vpnWifi?.close()
        vpnWifi = null
    }

    override fun onRevoke() = session.interrupt()

    private fun disconnect(error: String? = null) {
        if (phase == "stopping") return
        val running = phase == "running"
        session.stop()
        stopWifi()
        phase = "stopping"
        report()
        if (!running) {
            val store = startingStore ?: return finishSession(error)
            // Fence temp creation and rename before sweeping. The serial
            // worker may be in a provider fetch or a long config.apply.
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { ProfileBridge.query("cancelStaging") }
                runCatching { store.clearConcordStaging() }
                main.post { finishSession(error) }
            }
            main.postDelayed({ finishSession(error) }, 750)
            return
        }
        session.finish {
            val failure = try { transparent?.close(); null }
                catch (e: CoreFailure) { e.reason }
                catch (_: Exception) { "core_lost" }
            closeBackend()
            main.post {
                if (!finishing) cleanedForRestart = failure == null
                finishSession(error ?: failure)
            }
        }
        main.postDelayed({ finishSession(error ?: if (transparent != null) "core_lost" else null) },
            if (transparent != null) 12_000L else 3000L)
    }

    private fun closeBackend() {
        runCatching {
            recorder.sample(backend.status(final = true))
        }
        recorder.flush()
        runCatching { usage.stop() }
        runCatching { backend.close() }
    }

    private fun finishSession(cause: String? = null) {
        if (finishing) return
        finishing = true
        session.stop()
        stopWifi()
        // Check at the real deadline, not when a stop was first requested.
        val error = session.finalReason(cause)
        // UI pages unbind in the background. Retain this redacted report
        // independently of selection warnings, even without notifications.
        phase = "stopping"
        val at = if (error == null) 0L else System.currentTimeMillis()
        session.afterReportPreparation {
            if (error != null) {
                runCatching { ServiceFailure(noBackupFilesDir).record(error, at) }
                runCatching { failureNotification(error) }
            }
            main.post { terminate(error, at) }
        }
        main.postDelayed({ terminate(error, at) }, 1_500)
    }

    private fun restartResult(target: Messenger, ok: Boolean) {
        try {
            target.send(Message.obtain(null, RESTART_STOP).apply {
                data = Bundle().apply { putLong("session", sessionId); putBoolean("clean", ok) }
            })
        } catch (_: RemoteException) { /* the UI no longer needs the handoff */ }
    }

    private fun terminate(error: String?, at: Long = 0L) {
        phase = "idle"
        report(result = JSONObject().put("error", error).put("failureAt", at))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        restartReply?.let { restartResult(it, cleanedForRestart && error == null) }
        // Both native runtimes and their providers have process-wide lifetime.
        // This service is the only component in :concord, never the UI process.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onDestroy() {
        stopWifi()
        uplink.close()
        session.close()
        super.onDestroy()
    }

    private fun canNotify(channel: String): Boolean = runCatching {
        val manager = getSystemService(NotificationManager::class.java) ?: return false
        manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 26 ||
            manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE)
    }.getOrDefault(false)

    private fun failureNotification(reason: String) {
        if (!canNotify("failures")) return
        val strings = localizedContext(this, language)
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel("failures", strings.getString(R.string.core_failures), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, HomeActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(11, NotificationCompat.Builder(this, "failures")
            .setSmallIcon(R.drawable.mark).setContentTitle("Kakushi")
            .setContentText(strings.getString(serviceError(reason)))
            .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open).build())
    }

    private fun foreground(text: Int, speeds: JSONObject? = null) {
        val strings = localizedContext(this, language)
        if (Build.VERSION.SDK_INT >= 26 && speeds == null) {
            getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
                NotificationChannel("proxy", strings.getString(R.string.service), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, HomeActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(this, 1,
            Intent(this, NotificationStopReceiver::class.java).setAction(notificationStopAction(sessionId)),
            PendingIntent.FLAG_IMMUTABLE)
        val detail = if (speeds == null) strings.getString(text) else
            "${strings.getString(R.string.upload)} ${speedText(speeds.optLong("up"))}  " +
            "${strings.getString(R.string.download)} ${speedText(speeds.optLong("down"))}"
        val notification = NotificationCompat.Builder(this, "proxy")
            .setSmallIcon(R.drawable.mark).setContentTitle("Kakushi").setContentText(detail)
            .setOnlyAlertOnce(true).setShowWhen(false)
            .setOngoing(true).setContentIntent(open).addAction(0, strings.getString(R.string.stop), stop).build()
        if (speeds != null) runCatching { getSystemService(NotificationManager::class.java)?.notify(10, notification) }
        else if (Build.VERSION.SDK_INT < 29) startForeground(10, notification)
        else {
            // Never use the manifest default: it would require location even
            // for an ordinary proxy session. Background launches can be denied
            // the optional type despite an existing while-in-use grant.
            val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            if (locationForeground) {
                try {
                    startForeground(10, notification, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                    return
                } catch (_: SecurityException) { locationForeground = false }
            }
            startForeground(10, notification, base)
        }
    }
}
