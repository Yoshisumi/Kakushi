package app.yoshisumi.kakushi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.*
import org.json.JSONObject

internal const val JOIN_DEVICE = 0x4b500101
internal const val USE_DEVICE = 0x4b500102
internal const val APPROVAL_MS = 60_000L
internal fun Context.hasLanPermission() = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

internal data class DeviceLan(val network: Network, val address: Inet4Address, val prefix: Int)

@Suppress("DEPRECATION")
internal fun Context.deviceLans(): List<DeviceLan> {
    if (!hasLanPermission()) return emptyList()
    val manager = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
    val active = manager.activeNetwork
    return manager.allNetworks.sortedByDescending { it == active }.flatMap { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@flatMap emptyList()
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@flatMap emptyList()
        manager.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { link ->
            val ip = link.address as? Inet4Address ?: return@mapNotNull null
            if (!ip.isSiteLocalAddress || link.prefixLength !in 8..30) null
            else DeviceLan(network, ip, link.prefixLength)
        }
    }
}

// A peer can stall a TLS handshake, partial frame or write indefinitely even
// with SO_TIMEOUT. Close the underlying socket on deadline or parent shutdown.
internal suspend fun <T : Any> Socket.bounded(ms: Long, work: suspend () -> T): T = withTimeoutOrNull(ms) {
    val guard = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { runCatching { close() } }
    }
    try { work() } finally { guard.cancel() }
} ?: throw SocketTimeoutException()

internal fun Socket.encryptedTunnel(
    target: PairAddress, factory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
): SSLSocket {
    require(target.webSocket)
    val outer = factory.createSocket(this, target.host, target.port, true) as SSLSocket
    try {
        outer.sslParameters = outer.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        outer.enabledProtocols = outer.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        outer.soTimeout = soTimeout
        outer.startHandshake()
        return outer
    } catch (error: Exception) {
        runCatching { outer.close() }
        throw error
    }
}

internal suspend fun <T : Any> Context.contact(
    endpoint: PairAddress, pin: String, joining: Boolean, managing: Boolean = false, work: suspend (DeviceChannel) -> T,
): T = withContext(Dispatchers.IO) {
    val deadline = when {
        managing -> MANAGEMENT_TIMEOUT
        joining -> APPROVAL_MS + 25000
        else -> 12000L
    }
    val lan = if (endpoint.proxy != null) null else deviceLans().first { endpoint.reachableFrom(it.address, it.prefix) }
    // Resolve only after explicit confirmation; connect to the exact vetted
    // address, never a second DNS result, proxy auto-config or a redirect.
    val destinations = endpoint.address?.let { listOf(it) } ?: runInterruptible { InetAddress.getAllByName(endpoint.host) }
        .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress || it.isLinkLocalAddress }
        .sortedByDescending { it is Inet4Address }.take(4)
    val identity = deviceIdentity
    for (destination in destinations) {
        ensureActive()
        val raw = lan?.network?.socketFactory?.createSocket() ?: Socket(Proxy.NO_PROXY)
        var connected = false
        try {
            raw.use {
                return@withContext raw.bounded(deadline) {
                    raw.connect(InetSocketAddress(destination, endpoint.port), 4500)
                    connected = true
                    raw.soTimeout = 8000
                    val outer = if (endpoint.webSocket) raw.encryptedTunnel(endpoint) else null
                    try {
                        val tunnel = outer?.let {
                            val uri = checkNotNull(endpoint.proxy)
                            DeviceWebSocket.client(it.inputStream, it.outputStream, uri.rawAuthority, uri.rawPath.ifEmpty { "/" })
                        }
                        val channel = identity.secure(tunnel?.input ?: raw.inputStream, tunnel?.output ?: raw.outputStream,
                            server = false) { it.startsWith(pin) }
                        currentCoroutineContext().ensureActive()
                        check(channel.peerPin.startsWith(pin))
                        (outer ?: raw).soTimeout = when {
                            managing -> 165_000
                            joining -> APPROVAL_MS.toInt() + 8000
                            else -> 10000
                        }
                        work(channel).also { runCatching { tunnel?.output?.close() } }
                    } finally { runCatching { outer?.close() } }
                }
            }
        } catch (e: java.io.IOException) {
            // No automatic replay after a connection has been established.
            if (connected) throw e
            ensureActive()
        }
    }
    throw java.io.IOException()
}

internal suspend fun Context.pairDevice(target: PairTarget) = withContext(Dispatchers.IO) {
    DeviceStore.load(this@pairDevice)
    withTimeoutOrNull(APPROVAL_MS + 30000) {
        contact(target.endpoint, target.pin, joining = true) { socket ->
            val previous = DeviceStore.beforePairing("out:" + socket.peerPin)
            withRemoteWork(noBackupFilesDir) { dir ->
                lateinit var publish: () -> Unit
                socket.requestPairing(target, localDeviceName) { peer ->
                    publish = DeviceStore.prepare(previous, peer, dir)
                }
                try {
                    publish()
                } catch (_: Exception) {
                    throw PairReceiptMissing()
                }
            }
        }
    } ?: throw SocketTimeoutException()
}

internal suspend fun Context.sendDeviceCommand(id: String, request: JSONObject): JSONObject {
    val peer = withContext(Dispatchers.IO) {
        DeviceStore.load(this@sendDeviceCommand)
        DeviceStore.peers.value.first { it.id == id && it.endpoint != null }
    }
    return contact(checkNotNull(peer.endpoint), peer.pin, joining = false) { socket ->
        DeviceHost.operations.run(peer, { DeviceStore.peers.value.any { it === peer } }) {
            DataOutputStream(socket.output).apply {
                writeInt(USE_DEVICE)
                deviceFrame(request)
            }
            DataInputStream(socket.input).deviceFrame()
        }
    }
}
