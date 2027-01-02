package app.yoshisumi.kakushi

import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal data class Ports(val http: Int, val socks: Int, val mixed: Int, val authPolicy: String = "", val transparent: Int = 0) {
    val any get() = http != 0 || socks != 0 || mixed != 0
}

internal fun JSONObject.checkedCoreResult(): JSONObject {
    if (has("error")) throw CoreFailure(safeServiceReason(opt("error") as? String ?: "failed"))
    return this
}

private inline fun <T> checkedConcordReply(action: () -> T): T = try {
    action()
} catch (_: JSONException) {
    throw CoreFailure(StartupIssue.STATE.code)
}

internal fun JSONObject.ports() = Ports(optInt("port"), optInt("socks"), optInt("mixed"), optString("authPolicy"))

// Mirror the username and access lists in profile/concord.go. Never put
// config.general or its usernames into an exception, log or service report.
private fun JSONObject.localAuthPolicy(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (key in listOf("authentication", "skipAuthPrefixes", "lanAllowedIps", "lanDisallowedIps")) {
        val entries = optJSONArray(key) ?: throw CoreFailure("local_auth")
        if (key != "authentication") digest.update(0)
        for (i in 0 until entries.length()) {
            val value = entries.opt(i) as? String ?: throw CoreFailure("local_auth")
            if (value.isEmpty() || '\u0000' in value) throw CoreFailure("local_auth")
            digest.update(value.encodeToByteArray())
            digest.update(0)
        }
    }
    return digest.digest().toHexString()
}

internal fun JSONObject.fakeIpRoutes(): List<String> {
    val routes = getJSONArray("fakeIpRoutes")
    require(routes.length() <= 2)
    return List(routes.length()) { routes.getString(it) }
}

// Never send port-53 servers alongside a platform handle. A missing uplink
// must be explicit too, so the core cannot infer a public fallback resolver.
internal fun Uplink.dnsRequest(field: String): JSONObject = JSONObject()
    .put("dnsNetwork", dnsNetwork)
    .put(field, if (network != null && platform == null) JSONArray(dns) else JSONArray())

internal class PlatformCallbacks(private val service: VpnService) : PlatformHost {
    private val network = service.getSystemService(ConnectivityManager::class.java)
    private val packages = ConcurrentHashMap<Int, String>()

    override fun protect(fd: Int) = runCatching { service.protect(fd) }.getOrDefault(false)

    override fun resolveUid(protocol: Int, source: String, target: String): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return runCatching {
            network?.getConnectionOwnerUid(protocol, socketAddress(source), socketAddress(target)) ?: -1
        }.getOrDefault(-1)
    }

    override fun resolvePackage(uid: Int): String = runCatching {
        if (uid < 0) return ""
        packages[uid] ?: service.packageManager.getPackagesForUid(uid)?.firstOrNull()
            ?.also { if (packages.size < 4096) packages.putIfAbsent(uid, it) }.orEmpty()
    }.getOrDefault("")
}

internal fun socketAddress(text: String): InetSocketAddress {
    val host = text.substringBeforeLast(':').removeSurrounding("[", "]")
    // Rust passes numeric SocketAddr values. Never resolve hostnames on a
    // synchronous JNI callback from the core's network threads.
    require(host.isNotEmpty() && host.all { it in "0123456789.:abcdefABCDEF" } &&
        (':' in host || host.count { it == '.' } == 3 && host.none { it.isLetter() }))
    return InetSocketAddress(InetAddress.getByName(host), text.substringAfterLast(':').toInt())
}

internal fun inheritedParameters(handle: Long, options: CoreOptions, network: NetworkSettings): JSONObject {
    val addresses = JSONArray().put("172.19.0.1/30")
    if (network.ipv6) addresses.put("fdfe:dcba:9876::1/126")
    val dns = JSONArray().put(if (network.dnsHijacking) "0.0.0.0" else DNS4)
    if (!network.dnsHijacking && network.ipv6) dns.put(DNS6)
    return JSONObject()
        .put("source", JSONObject().put("kind", "inherited").put("handle", handle))
        .put("mtu", options.mtu).put("address", addresses).put("dns", dns)
        .put("congestionController", options.congestion)
}

private val unsafeWarnings = setOf(
    "proxy_quarantined", "provider_emptied", "group_members_dropped", "group_refused",
    "group_default_ignored", "rule_unknown_script", "rule_never_matches", "not_applied", "listener_skipped", "out_of_range",
)

internal fun checkConcordWarnings(result: JSONObject) {
    if (result.optBoolean("fellBack")) throw CoreFailure("concord_rejected")
    val warnings = result.optJSONArray("warnings") ?: throw CoreFailure("concord_rejected")
    for (index in 0 until warnings.length()) {
        val warning = warnings.optJSONObject(index) ?: throw CoreFailure("concord_rejected")
        if (warning.optString("level") == "error" || warning.optString("code") in unsafeWarnings)
            throw CoreFailure("concord_incompatible", warningIssue(warning))
    }
}

internal fun startConcord(
    rpc: ConcordRpc, expected: Ports, selections: JSONObject = JSONObject(),
    providers: ConcordProviders = ConcordProviders(0),
    refreshNetwork: () -> Unit = {},
    afterRead: () -> Unit = {},
): String {
    val applied = try {
        rpc.call("config.apply", JSONObject().put("selection", selections), timeoutMs = 90_000)
    } finally {
        // Provider startup can take almost a minute. No subsequent operation
        // needs the generated profile, including a retry or a user cancel.
        afterRead()
    }
    checkConcordWarnings(applied)
    refreshNetwork()
    val config = rpc.call("config.general")
    if (config.optBoolean("fellBack")) throw CoreFailure("concord_rejected")
    if (expected.http != config.getInt("port") || expected.socks != config.getInt("socksPort") ||
        expected.mixed != config.getInt("mixedPort") || (expected.any || expected.transparent != 0) &&
        config.optString("bindAddress") != "127.0.0.1" ||
        config.getBoolean("allowLan") || config.getInt("redirPort") != 0 ||
        config.getInt("tproxyPort") != expected.transparent || config.optString("externalController").isNotEmpty())
        throw CoreFailure("ports")
    if (expected.any && expected.authPolicy != config.localAuthPolicy()) throw CoreFailure("local_auth")
    val mode = config.optString("mode")
    if (mode !in setOf("rule", "direct", "global")) throw CoreFailure(StartupIssue.MODE.code)
    providers.await(rpc, refresh = refreshNetwork)
    verifySelections(rpc, selections)
    refreshNetwork()
    rpc.startCheckedEngine()
    return mode
}

internal fun ConcordRpc.engineSnapshot(): JSONObject =
    call("engine.state").optJSONObject("snapshot") ?: throw CoreFailure(StartupIssue.STATE.code)

internal fun ConcordRpc.startCheckedEngine() {
    call("engine.start")
    checkConcordState(engineSnapshot())
}

internal fun ConcordRpc.applySessionMode(name: String, wifiTransition: Boolean) {
    changeMode(name)
    if (!wifiTransition) return
    // A route patch alone leaves existing TCP/UDP flows on their old outbound.
    // Keep fake-IP mappings: Android clients can still have those IPs cached.
    call("connection.close", JSONObject().put("all", true))
    call("network.reset")
    call("dns.clearCache")
}

internal fun ConcordRpc.stopAndroidTun() {
    // On Android stop_vpn_tun also stops the listeners. Its acknowledged
    // transition to configured is stronger than an omitted try_lock sample.
    call("tun.stop")
    if (engineSnapshot().opt("state") != "configured") throw CoreFailure(StartupIssue.STATE.code)
}

internal fun checkConcordState(status: JSONObject) {
    if (status.opt("state") != "running") throw CoreFailure(StartupIssue.STATE.code)
    if (!status.has("faults")) return
    val faults = status.optJSONArray("faults") ?: throw CoreFailure(StartupIssue.STATE.code)
    if (faults.length() == 0) return
    val first = faults.optJSONObject(0)
    throw when (first?.opt("service")) {
        "dns" -> CoreFailure(StartupIssue.DNS_LISTENER.code)
        "tun" -> CoreFailure("tun")
        "mesh" -> CoreFailure(StartupIssue.STATE.code)
        else -> CoreFailure("ports")
    }
}

internal fun JSONObject.concordStatus(mode: String): JSONObject {
    val status = JSONObject().put("mode", mode)
        .put("up", optLong("up")).put("down", optLong("down"))
    usageTotals("totalUp", "totalDown")?.let {
        status.put("upTotal", it.up).put("downTotal", it.down)
    }
    return status
}

internal class ConcordBackend(
    private val service: VpnService,
    private val options: CoreOptions,
    private val routing: NetworkSettings,
    private val selections: CoreSelections,
    private val resourcesChanged: () -> Unit,
    private val lost: () -> Unit,
) : Closeable, UsageSource {
    private val frames = AndroidFrames(options.kernel)
    private val rpc = ConcordSession(frames, lost)
    private val inspector = ConcordInspect(rpc, options.kernel)
    private val telemetry = ConcordTelemetry(rpc, inspector)
    private val usage = ConcordUsage(rpc)
    private var modes = SessionMode("rule", rpc::applySessionMode)
    private var health = ConcordHealth(inheritedTun = false)
    private var attached = false
        set(value) {
            field = value
            health = ConcordHealth(inheritedTun = value)
        }
    var fakeIpRoutes: List<String> = emptyList()
        private set
    private lateinit var providers: ConcordProviders
    private var providerSubscription: Closeable? = null
    private var engineSubscription: Closeable? = null
    @Volatile private var engineWatch: Any? = null

    fun start(profile: JSONObject, links: SessionUplink): Ports = checkedConcordReply {
        val home = File(service.noBackupFilesDir.canonicalFile, "concord/${File(profile.getString("directory")).name}")
        if (home.canonicalFile != home) throw CoreFailure("concord_resource")
        if (!home.isDirectory && !home.mkdirs()) throw CoreFailure("concord_resource")
        val working = File(home, CONFIG)
        val expected: Ports
        // Do not keep the generated copy after the core has read it. Its cache
        // and imported resources live in the same private per-profile home.
        try {
            val summary = ProfileBridge.query("concord", profile.put("runtime", home.path)
                .put("kernel", options.kernel.id)).checkedCoreResult()
            inspector.builtinGlobal = summary.getBoolean("builtinGlobal")
            expected = summary.ports().copy(transparent = profile.optInt("transparentPort"))
            fakeIpRoutes = summary.fakeIpRoutes()
            if (!routing.routeSystemTraffic && !expected.any) throw CoreFailure("local")
            rpc.open(routing.useVpn)
            rpc.call("core.init", JSONObject().put("home", home.path).put("sdkInt", Build.VERSION.SDK_INT))
            val external = summary.getInt("externalProviders")
            providers = ConcordProviders(external, ::watchProviders, resourcesChanged)
            links.listen(providers::networkChanged)
            fun refreshNetwork() = links.refresh(publish = ::network)
            refreshNetwork()
            telemetry.watchLogs()
            if (external > 0) watchProviders()
            val mode = startConcord(rpc, expected, selections.current(), providers, ::refreshNetwork) {
                if (!working.delete() && working.exists()) throw CoreFailure("concord_resource")
            }
            if (mode != summary.opt("mode")) throw CoreFailure(StartupIssue.MODE.code)
            modes = SessionMode(mode, rpc::applySessionMode)
        } finally {
            working.delete()
        }
        telemetry.watchTraffic()
        watchEngine()
        expected
    }

    private fun watchEngine() {
        val token = Any()
        engineWatch = token
        val disconnected = { if (engineWatch === token) lost() }
        engineSubscription = rpc.watch("engine.state", onResync = disconnected) {
            if (!it.runningWithoutFaults()) disconnected()
        }
    }

    private fun unwatchEngine() {
        // The reader may already hold the old Stream when close removes it.
        engineWatch = null
        engineSubscription?.close()
        engineSubscription = null
    }

    fun attach(fd: Int, network: NetworkSettings) = checkedConcordReply {
        frames.setPlatformHost(PlatformCallbacks(service))
        // Ownership transfers at adoptFd, including the failure path. The
        // process exits on startup failure rather than closing a reused fd.
        val handle = frames.adoptFd(fd)
        if (handle == 0L) throw CoreFailure("tun")
        rpc.call("tun.start", inheritedParameters(handle, options, network))
        attached = true
        checkConcordState(rpc.engineSnapshot())
    }

    fun capture(enabled: Boolean) = modes.capture(enabled)

    fun network(uplink: Uplink, changed: Boolean) {
        rpc.call("network.update", uplink.dnsRequest("dnsServers")
            .put("interfaceChanged", changed))
    }

    fun recordPolicy(capture: Boolean) {
        inspector.event("log.watch", JSONObject().put("level", "info").put("time", System.currentTimeMillis())
            .put("text", if (capture) "[Wi-Fi] capture" else "[Wi-Fi] bypass"))
    }

    fun recordObservation(observation: WifiObservation) {
        inspector.event("log.watch", JSONObject().put("level", "info").put("time", System.currentTimeMillis())
            .put("text", "[Wi-Fi] ${observation.label}"))
    }

    fun checkHealth() {
        health.check(rpc)
    }

    private fun watchProviders() {
        providerSubscription?.close()
        providerSubscription = rpc.watch("events.watch", onResync = providers::resync, onEvent = providers::event)
    }

    fun checkProviders() = checkedConcordReply {
        providers.checkCurrent(rpc)
        verifySelections(rpc, selections.current())
    }

    fun status(final: Boolean = false) = telemetry.sample(final).concordStatus(modes.requested)
    fun recordingBaseline() = telemetry.recordingBaseline()

    fun select(group: String, node: String): Boolean {
        val changed = rpc.choose(group, node)
        return options.closeOnSwitch && changed
    }

    fun mode(name: String) = modes.select(name)

    fun inspect(operation: String, args: JSONObject) =
        if (operation.startsWith("inspectDns")) concordDns(rpc, operation, args)
        else inspector.query(operation, args)

    // Interrupting invokeAll cancels each in-flight future. ConcordSession
    // forwards the interrupts as $/cancel for precisely those delay.test IDs.
    suspend fun probe(args: JSONObject) = runInterruptible { inspector.query("inspectDelay", args) }

    override fun beginUsage() = usage.beginUsage()
    override fun takeUsage() = usage.takeUsage()
    override fun acknowledgeUsage(id: Long) = usage.acknowledgeUsage(id)
    override fun stopUsage() = usage.stopUsage()

    override fun close() {
        providerSubscription?.close()
        telemetry.close()
        unwatchEngine()
        try {
            if (attached) runCatching { rpc.call("tun.stop", timeoutMs = 800) }
            runCatching { rpc.call("engine.stop", timeoutMs = 900) }
        } finally {
            if (routing.useVpn) frames.setPlatformHost(null)
            rpc.close()
        }
    }
}
