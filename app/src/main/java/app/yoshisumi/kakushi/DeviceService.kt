package app.yoshisumi.kakushi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

// The command mutex is NOT an authorization lock. Local revocation closes the
// affected sockets and cancels their child jobs without waiting for a download,
// the command deadline, or another device. Do not hold the monitor during I/O.
internal class DeviceOperations {
    private val active = mutableMapOf<DevicePeer, MutableSet<Job>>()
    private val revoking = mutableSetOf<DevicePeer>()

    fun replaced(peer: DevicePeer) {
        // Publication has already changed the current() identity check.
        // No new job can register against this superseded object.
        val jobs = synchronized(this) { active[peer].orEmpty().toList() }
        jobs.forEach { it.cancel() }
    }

    suspend fun <T> run(peer: DevicePeer, current: () -> Boolean, work: suspend () -> T): T {
        val job = currentCoroutineContext().job
        synchronized(this) {
            controlCheck(peer !in revoking && current(), "denied")
            active.getOrPut(peer) { mutableSetOf() }.add(job)
        }
        return try {
            job.ensureActive()
            work()
        } finally {
            synchronized(this) {
                val jobs = active[peer]
                jobs?.remove(job)
                if (jobs.isNullOrEmpty()) active.remove(peer)
            }
        }
    }

    suspend fun revoke(peer: DevicePeer, commit: () -> Unit) {
        val jobs = synchronized(this) {
            check(revoking.add(peer))
            active[peer].orEmpty().toList()
        }
        try {
            jobs.forEach { it.cancel() }
            withContext(NonCancellable + Dispatchers.IO) { commit() }
        } finally {
            synchronized(this) { revoking.remove(peer) }
        }
    }
}

internal object DeviceHost {
    val gate = PairGate(SystemClock::elapsedRealtime)
    class Binding(val local: PairAddress, val published: PairAddress, val pin: String, enabled: Boolean) {
        val controlling = MutableStateFlow(enabled)
    }
    val endpoint = MutableStateFlow<Binding?>(null)
    val error = MutableStateFlow(false)
    val commands = Mutex()
    val transfers = Mutex()
    val operations = DeviceOperations()

    fun invite(binding: Binding) {
        if (endpoint.value === binding) gate.issue(PairTarget.issue(binding.published, binding.pin))
    }
}

internal suspend fun DeviceHost.revoke(app: Context, peer: DevicePeer) =
    operations.revoke(peer) { DeviceStore.change(app, peer.id, null, peer) }

// A separate, visible foreground service survives intentional proxy stops.
// There is no boot receiver, wildcard bind, network discovery or cloud relay.
class DeviceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(6)
    private val joining = AtomicInteger()
    private var listener: ServerSocket? = null
    private var starting = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (starting) return START_NOT_STICKY
        starting = true
        DeviceHost.error.value = false
        try {
            val strings = localizedContext(this)
            val title = strings.getString(R.string.pair_listening)
            if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                    NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
            }
            val options = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(this, 0,
                Intent(this, PairingActivity::class.java).putExtra("host", true), options)
            val close = PendingIntent.getService(this, 0, Intent(this, DeviceService::class.java).setAction(STOP), options)
            val generate = intent.getBooleanExtra("invite", false)
            val notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.mark)
                .setContentTitle(title)
                .setContentIntent(open).addAction(0, strings.getString(R.string.pair_disable), close)
                .setOngoing(true).setSilent(true)
            fun showNotification(pending: Boolean, control: Boolean) {
                val heading = if (pending) R.string.pair_pending else if (control) R.string.pair_listening else R.string.pair_devices
                startForeground(38, notification.setContentTitle(strings.getString(heading))
                    .setContentText(strings.getString(if (control) R.string.pair_control else R.string.pair_local)).build())
            }
            showNotification(false, !generate)
            val port = intent.getIntExtra("port", PAIR_PORT)
            val published = intent.getStringExtra("public")?.let { PairAddress.parse(it).also { p -> require(p.proxy != null) } }
            scope.launch {
                try {
                    DeviceStore.load(this@DeviceService)
                    val lan = deviceLans().first()
                    val address = PairAddress.local(checkNotNull(lan.address.hostAddress), port)
                    val identity = deviceIdentity
                    val binding = DeviceHost.Binding(address, published ?: address, identity.pin, enabled = !generate)
                    ServerSocket().use { server ->
                        server.reuseAddress = true
                        server.bind(InetSocketAddress(lan.address, port), 8)
                        server.soTimeout = 1500
                        withContext(Dispatchers.Main) {
                            listener = server
                            DeviceStore.saveHost(this@DeviceService, port, published?.text)
                            DeviceHost.endpoint.value = binding
                            if (generate) DeviceHost.invite(binding)
                            scope.launch(Dispatchers.Main) {
                                kotlinx.coroutines.flow.combine(DeviceHost.gate.approval, binding.controlling) { pending, control ->
                                    (pending != null) to control
                                }.collect { (pending, control) ->
                                    if (DeviceHost.endpoint.value === binding)
                                        runCatching { showNotification(pending, control) }
                                }
                            }
                        }
                        fun unused() = !DeviceHost.gate.active() && joining.get() == 0 &&
                            (!binding.controlling.value || DeviceStore.peers.value.none { it.endpoint == null })
                        var nextCheck = 0L
                        while (isActive) {
                            // Check even under sustained traffic. Keep the listener
                            // alive between consuming an invitation and saving its grant.
                            val now = SystemClock.elapsedRealtime()
                            if (now >= nextCheck) {
                                nextCheck = now + 1500
                                check(lan in deviceLans())
                                if (unused()) {
                                    val stopped = withContext(Dispatchers.Main) {
                                        if (!unused()) false
                                        else {
                                            DeviceHost.endpoint.value = null
                                            stopSelf()
                                            true
                                        }
                                    }
                                    if (stopped) break
                                }
                            }
                            val client = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                            if (slots.tryAcquire()) {
                                scope.launch {
                                    try {
                                        serve(client, lan, binding, identity)
                                    } catch (_: Exception) {
                                        // No exception strings, device identity, address or request in logs.
                                    }
                                }.invokeOnCompletion {
                                    runCatching { client.close() }
                                    slots.release()
                                }
                            } else client.close()
                        }
                    }
                } catch (_: Exception) {
                    if (isActive) withContext(Dispatchers.Main) {
                        DeviceHost.error.value = true
                        stopSelf()
                    }
                }
            }
        } catch (_: Exception) {
            DeviceHost.error.value = true
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun serve(raw: Socket, lan: DeviceLan, binding: DeviceHost.Binding, identity: DeviceIdentity) {
        fun sameLan() = PairAddress.local(checkNotNull(raw.inetAddress.hostAddress), PAIR_PORT)
            .reachableFrom(lan.address, lan.prefix)
        if (binding.published.proxy == null && !sameLan()) return
        raw.bounded<Unit>(MANAGEMENT_TIMEOUT) {
            // SO_TIMEOUT alone does not bound a trickle of partial headers.
            val preface = scope.launch {
                delay(12000)
                runCatching { raw.close() }
            }
            try {
                raw.soTimeout = 6000
                val stream = BufferedInputStream(raw.inputStream)
                val tunnel = if (binding.published.webSocket) {
                    // Direct TLS is allowed only for manual, on-link LAN pairing.
                    stream.mark(1)
                    val direct = stream.read() == 0x16
                    stream.reset()
                    if (direct) {
                        if (!sameLan()) return@bounded
                        null
                    } else DeviceWebSocket.server(stream, raw.outputStream)
                } else null
                var grant: DevicePeer? = null
                val tls = identity.secure(tunnel?.input ?: stream, tunnel?.output ?: raw.outputStream, server = true) {
                    grant = if (binding.controlling.value) DeviceStore.inbound(it) else null
                    grant != null || DeviceHost.gate.active()
                }
                val original = grant
                if (DeviceHost.endpoint.value === binding) {
                    val type = DataInputStream(tls.input).readInt()
                    // A fresh approval does not belong to the previous grant.
                    if (original == null || type == JOIN_DEVICE) dispatch(raw, tls, lan, binding, preface, type, null)
                    else DeviceHost.operations.run(original, { DeviceStore.inbound(tls.peerPin) === original }) {
                        dispatch(raw, tls, lan, binding, preface, type, original)
                    }
                }
                runCatching { tunnel?.output?.close() }
            } finally { preface.cancel() }
        }
    }

    private suspend fun dispatch(
        raw: Socket, tls: DeviceChannel, lan: DeviceLan, binding: DeviceHost.Binding, preface: Job,
        type: Int, grant: DevicePeer?,
    ) {
        val gate = DeviceHost.gate
        val pin = tls.peerPin
        val input = DataInputStream(tls.input)
        fun authorized() = DeviceHost.endpoint.value === binding && binding.controlling.value &&
            grant != null && DeviceStore.inbound(pin) === grant
        when (type) {
            JOIN_DEVICE -> {
                if (!gate.active()) return
                val code = input.readUTF()
                val nonce = input.readUTF()
                // This proposal is not a grant until the local full-access
                // prompt and the controller's same-socket receipt both succeed.
                val peer = DevicePeer(pin, deviceName(input.readUTF()), null, fullAccess = true)
                preface.cancel()
                val previous = DeviceStore.beforePairing(peer.id)
                joining.incrementAndGet()
                var claimed: PairApproval? = null
                var granted = false
                try {
                    val attempt = gate.claim(peer, code, nonce)
                    claimed = attempt
                    val consent = if (attempt == null) false else try {
                        withTimeoutOrNull(APPROVAL_MS) { attempt.accepted.await() } == true
                    } finally {
                        gate.decide(attempt, false)
                    }
                    tls.confirmPairing(consent, localDeviceName) {
                        currentCoroutineContext().ensureActive()
                        check(DeviceHost.endpoint.value === binding && lan in deviceLans())
                        DeviceStore.grant(previous, peer)
                        granted = true
                        binding.controlling.value = true
                    }
                } finally {
                    claimed?.let { gate.finish(it, granted) }
                    joining.decrementAndGet()
                }
            }
            USE_DEVICE -> {
                if (!authorized()) return
                val request = input.deviceFrame()
                preface.cancel()
                // Do not enqueue a mutation behind another phone's slow command.
                val reply = if (DeviceHost.commands.tryLock()) try {
                    currentCoroutineContext().ensureActive()
                    check(authorized() && lan in deviceLans())
                    handleDeviceCommand(request).also { result ->
                        if (result.opt("ok") == true && request.opt("op") == "status")
                            result.put("management", grant?.fullAccess == true)
                    }
                } finally { DeviceHost.commands.unlock() }
                else JSONObject().put("ok", false).put("error", "busy")
                if (authorized()) DataOutputStream(tls.output).deviceFrame(reply)
            }
            MANAGE_DEVICE -> {
                fun permitted() = DeviceHost.endpoint.value === binding && binding.controlling.value &&
                    canManage(grant, DeviceStore.inbound(pin))
                val out = DataOutputStream(tls.output)
                if (!permitted()) return out.remoteFailure("denied")
                // An immediately following read may arrive while the previous
                // response's lease is still being cleaned. Allow a short handoff
                // before reading or acting on ANY request; never replay it.
                var acquired = DeviceHost.transfers.tryLock()
                try {
                    if (!acquired) withTimeoutOrNull(350L) {
                        DeviceHost.transfers.lock()
                        acquired = true
                    }
                    if (!acquired) return out.remoteFailure("busy")
                    tls.serveRemote(noBackupFilesDir, ::permitted, abort = raw::close, ready = {
                        check(lan in deviceLans())
                        raw.soTimeout = 20_000
                        preface.cancel()
                    }) { op, args, upload, download, confirmCommit ->
                        if (!DeviceHost.commands.tryLock()) throw DeviceControlFailure("busy")
                        try {
                            currentCoroutineContext().ensureActive()
                            controlCheck(permitted() && lan in deviceLans(), "denied")
                            val app = application as KakushiApp
                            app.handleManagement(op, args, upload, download, ::permitted, confirmCommit)
                        } finally {
                            DeviceHost.commands.unlock()
                        }
                    }
                } finally {
                    if (acquired) DeviceHost.transfers.unlock()
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { listener?.close() }
        DeviceHost.gate.cancel()
        DeviceHost.endpoint.value = null
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "paired_devices"
        const val START = "app.yoshisumi.kakushi.devices.START"
        private const val STOP = "app.yoshisumi.kakushi.devices.STOP"
    }
}
