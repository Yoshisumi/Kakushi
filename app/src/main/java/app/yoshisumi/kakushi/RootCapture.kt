package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Telephony
import android.system.Os
import java.io.*
import java.net.BindException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

// Check every listener Concord is about to open, not only IPv4 TCP. These
// probes cannot reserve a port across config.apply; the actual listener
// faults are checked again before any traffic is redirected.
internal fun chooseRootPort(ipv6: Boolean, excluded: Set<Int>, candidate: () -> Int = { 0 }): Int {
    val v4 = InetAddress.getByName("127.0.0.1")
    val v6 = if (ipv6) InetAddress.getByName("::1") else null
    repeat(8) {
        try {
            ServerSocket(candidate(), 1, v4).use { tcp ->
                val port = tcp.localPort
                if (port !in 1024..65535 || port in excluded) return@repeat
                DatagramSocket(port, v4).use {
                    if (v6 != null) ServerSocket(port, 1, v6).use {
                        DatagramSocket(port, v6).close()
                    }
                    return port
                }
            }
        } catch (_: BindException) {
            // Try a different port on collision; other socket failures are fatal.
        }
    }
    throw BindException()
}

// One immutable policy per service lifetime. Only a session-local sequence
// number leaves this worker; never put network handles or names in a report.
internal class WifiCapture(private val policy: WifiPolicy, private val checkActive: () -> Unit = {}) {
    private data class Network(val handle: Long?, val wifi: Boolean?, val ssid: String?, val bssid: String?) {
        override fun toString() = "Network"

        // A Wi-Fi status read can temporarily hide either identifier. Learn
        // missing values during an override, and detect a later real roam.
        fun matches(previous: Network) = handle == previous.handle && wifi == previous.wifi &&
            (ssid == null || previous.ssid == null || ssid == previous.ssid) &&
            (bssid == null || previous.bssid == null || bssid == previous.bssid)
    }

    private var last: Network? = null
    private var resumed = false
    private var sequence = 0L
    var pauseId = 0L
        private set
    val configured get() = last != null

    fun needsIdentity(wifi: Boolean?) = wifi == true && policy.enabled && policy.connected && policy.match &&
        (policy.ssids.isNotEmpty() || policy.bssids.isNotEmpty())

    fun refresh(
        handle: Long?, wifi: Boolean?, resume: Long, names: Pair<String, String>?,
        switchedDuringRead: Boolean = false, apply: (Boolean) -> Unit,
    ): Boolean {
        val current = Network(handle, wifi, names?.first?.takeIf(::validWifiSsid),
            names?.second?.takeIf(::validWifiBssid)?.lowercase())
        val previous = last
        val requested = resume != 0L && resume == pauseId
        val continuing = !switchedDuringRead && previous != null && (resumed || requested) &&
            current.matches(previous)
        val observed = if (continuing) current.copy(ssid = current.ssid ?: previous.ssid,
            bssid = current.bssid ?: previous.bssid) else current
        // Repeated polls, DNS changes and validation callbacks must preserve
        // a manual resume. A delayed tap cannot override a different pause.
        val manual = continuing && requested
        if (continuing && resumed) {
            last = observed
            return false
        }
        if (!switchedDuringRead && current == previous && !manual) return false
        val capture = manual || if (wifi == null) policy.shouldCaptureWithoutIdentity()
            else policy.shouldCapture(wifi, current.ssid, current.bssid)
        val changed = !configured || capture != (pauseId == 0L)
        if (changed) {
            checkActive() // STOP or revoke may have arrived during the identity read.
            apply(capture) // Commit only after the routing helper acknowledges.
        }
        last = observed
        resumed = manual
        pauseId = if (capture) 0L else ++sequence
        return changed || !capture // Also publish a pause-to-pause network switch.
    }
}

// All methods run on the serial service worker. The privileged child does
// not load a profile, run Concord, or receive the user's list of Wi-Fi names.
internal class RootCapture(
    private val context: Context, private val settings: ConnectionSettings, checkActive: () -> Unit,
) : Closeable {
    private val routing = settings.routing
    private val policy = checkNotNull(settings.wifi)
    private val ebpf = routing.captureMode == CaptureMode.EBPF
    private val socket = "kakushi-" + UUID.randomUUID().toString().replace("-", "")
    private val uid = android.os.Process.myUid()
    private lateinit var process: Process
    private lateinit var input: DataInputStream
    private lateinit var output: DataOutputStream
    private val apps = mutableSetOf<Int>()
    private var port = 0
    private var dns = 0
    private val capture = WifiCapture(policy, checkActive)
    val monitor get() = policy.enabled
    val pauseId get() = capture.pauseId
    private val failure get() = if (ebpf) "ebpf" else "tproxy"

    // Resolve the current user's SMS role at each launch. Neither SMS access
    // nor a vendor package list is required. Tablets may have no SMS role.
    private fun smsUid(): Int {
        if (!routing.proxyRcsVoWifi) return 0
        return runCatching {
            val name = Telephony.Sms.getDefaultSmsPackage(context) ?: return 0
            context.packageManager.getPackageUid(name, 0)
        }.getOrNull()?.takeIf { it >= 10000 && it != uid && it != 65534 } ?: 0
    }

    // The sign-in UI is commonly a separate Mainline package with an
    // install-specific UID. Never trust an intent handler on its own.
    private fun portalUid(): Int = runCatching {
        val pm = context.packageManager
        val intent = Intent(ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN)
        val permissions = listOf("android.permission.MAINLINE_NETWORK_STACK",
            "android.permission.NETWORK_STACK", "android.permission.CONNECTIVITY_INTERNAL")
        pm.queryIntentActivities(intent, PackageManager.MATCH_SYSTEM_ONLY)
            .mapNotNull { it.activityInfo?.applicationInfo }
            .firstOrNull { app ->
                app.uid >= 10000 && app.uid != uid && permissions.any {
                    pm.checkPermission(it, app.packageName) == PackageManager.PERMISSION_GRANTED
                }
            }?.uid ?: 0
    }.getOrDefault(0)

    private fun <T> exchange(seconds: Long = 12, action: () -> T): T {
        val response = FutureTask {
            val result = action()
            output.flush()
            check(input.read() == HOST_READY)
            result
        }
        thread(isDaemon = true, name = "Kakushi routing") { response.run() }
        return try { response.get(seconds, TimeUnit.SECONDS) } catch (_: Exception) {
            response.cancel(true)
            throw CoreFailure(failure)
        }
    }

    fun prepare(profile: JSONObject) {
        check(routing.useRoot)
        for (name in routing.packages) {
            if (name == context.packageName) continue
            val app = try { context.packageManager.getPackageUid(name, 0) }
                catch (_: PackageManager.NameNotFoundException) { continue }
            if (app >= 0 && app != uid) apps.add(app)
        }
        if (routing.mode == AccessMode.ALLOW && apps.isEmpty()) throw EmptyAccessListException()
        try {
            val local = setOf("mixed-port", "port", "socks-port").mapTo(mutableSetOf()) {
                settings.overrides.optInt(it)
            }
            port = chooseRootPort(routing.ipv6, local)
            if (routing.dnsHijacking) dns = chooseRootPort(routing.ipv6, local + port)
            val portal = portalUid()
            val apk = context.applicationInfo.sourceDir
            check(RouteHost.validApk(apk))
            val command = "export CLASSPATH='$apk'; exec /system/bin/app_process /system/bin app.yoshisumi.kakushi.RouteHost"
            process = ProcessBuilder("su", "-c", command).start()
            thread(isDaemon = true, name = "Kakushi routing diagnostics") {
                runCatching {
                    process.errorStream.use { src ->
                        val scratch = ByteArray(4096)
                        while (src.read(scratch) >= 0) { /* never retain or log su output */ }
                    }
                }
            }
            output = DataOutputStream(BufferedOutputStream(process.outputStream))
            input = DataInputStream(BufferedInputStream(process.inputStream))
            exchange(32) {
                output.writeInt(uid)
                output.writeUTF(socket)
                output.writeBoolean(ebpf)
                output.writeInt(portal)
                output.writeInt(dns)
            }
            // Must precede the first config.apply. Environment is local to
            // this single-use :concord process, not the UI or other sessions.
            Os.setenv("KAKUSHI_TRANSPARENT_SOCKET", socket, true)
            Os.setenv("KAKUSHI_TRANSPARENT_V6", if (routing.ipv6) "1" else "0", true)
            profile.put("transparentPort", port).put("resolverPort", dns)
        } catch (_: Exception) { throw CoreFailure(failure) }
    }

    fun configure(pools: List<String>) {
        routing.validateFakeIpRoutes(pools)
        val plan = RoutePlan(uid, socket, ebpf, routing.ipv6, routing.bypassLan, port, dns, routing.mode, apps, pools,
            routing.proxyRcsVoWifi, smsUid())
        exchange { plan.write(output) }
    }

    private fun currentLink() = runCatching {
        val cm = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val network = cm.activeNetwork
        network?.networkHandle to cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrNull()

    private fun identity(wifi: Boolean?) = if (capture.needsIdentity(wifi)) exchange {
        output.writeByte(IDENTITY)
        output.flush()
        input.readUTF() to input.readUTF()
    } else null

    fun refresh(log: (Boolean) -> Unit, resume: Long = 0L): Boolean {
        val first = if (monitor) currentLink() else null
        val names = identity(first?.second)
        // If the default switched during the blocking helper call, discard
        // the tap and evaluate the new network under its automatic policy.
        val link = if (resume != 0L && names != null) currentLink() else first
        val switched = link != first
        return capture.refresh(link?.first, link?.second, resume,
            if (switched) identity(link?.second) else names, switched) { enabled ->
            exchange(25) { output.writeByte(if (enabled) CAPTURE else BYPASS) }
            if (policy.enabled && policy.logging) log(enabled)
        }
    }

    fun checkAlive() {
        try { process.exitValue() } catch (_: IllegalThreadStateException) { return }
        throw CoreFailure(failure)
    }

    override fun close() {
        if (!::output.isInitialized) return
        try {
            if (capture.configured) exchange(10) { output.writeByte(FINISH) }
        } finally {
            // Let the child finish undoing its exact rules even on a timeout.
            // Process.destroy() could strand an installed policy route.
            output.close()
        }
    }
}
