package app.yoshisumi.kakushi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.net.Inet4Address

internal data class VpnWifiLink(
    val handle: Long, val wifi: Boolean, val ssid: String? = null, val bssid: String? = null,
) {
    override fun toString() = "VpnWifiLink"

    // Never use a different network's name, or mix two sides of a roam.
    fun withIdentity(other: VpnWifiLink?): VpnWifiLink {
        if (!wifi || other == null || !other.wifi || handle != other.handle ||
            ssid != null && other.ssid != null && ssid != other.ssid ||
            bssid != null && other.bssid != null && !bssid.equals(other.bssid, true)) return this
        return copy(ssid = ssid ?: other.ssid, bssid = bssid ?: other.bssid)
    }

    companion object {
        fun wifi(handle: Long, rawSsid: String?, rawBssid: String?): VpnWifiLink {
            // Accept plain vendor names only if they cannot be a hex encoding.
            val name = when {
                rawSsid == null -> null
                rawSsid.length >= 2 && rawSsid.first() == '"' && rawSsid.last() == '"' ->
                    rawSsid.removeSurrounding("\"")
                rawSsid.startsWith('"') || rawSsid.endsWith('"') || rawSsid.startsWith("0x", true) ||
                    rawSsid.all { it.digitToIntOrNull(16) != null } -> null
                else -> rawSsid
            }?.takeIf(::validWifiSsid)
            return VpnWifiLink(handle, true, name, rawBssid?.takeIf(::validWifiBssid)?.lowercase())
        }
    }
}

// A manual resume is scoped to the paused association. A distinct paused
// association must publish false again, even if it kept the network handle.
internal class VpnWifiChanges(private val policy: WifiPolicy) {
    private var last: VpnWifiLink? = null
    private var capturing: Boolean? = null

    fun update(link: VpnWifiLink?): Boolean? {
        val capture = shouldCapture(link)
        val old = last
        // Learn missing fields for roam detection only. Never use a previous
        // identifier as evidence that traffic can bypass the VPN.
        if (old != null && link != null && old.handle == link.handle && old.wifi == link.wifi &&
            (old.ssid == null || link.ssid == null || old.ssid == link.ssid) &&
            (old.bssid == null || link.bssid == null || old.bssid == link.bssid)) {
            last = link.copy(ssid = link.ssid ?: old.ssid, bssid = link.bssid ?: old.bssid)
            if (capture == capturing) return null
        } else {
            last = link
            if (capture && capturing == true) return null
        }
        capturing = capture
        return capture
    }

    fun shouldCapture(link: VpnWifiLink?): Boolean {
        if (link == null) return true
        // A redacted field could still match an allow-list entry. A confirmed
        // deny-list hit, on the other hand, only requires one known field.
        if (link.wifi && policy.needsVpnIdentity && policy.allowList &&
            (policy.ssids.isNotEmpty() && link.ssid == null ||
                policy.bssids.isNotEmpty() && link.bssid == null)) return true
        return policy.shouldCapture(link.wifi, link.ssid, link.bssid)
    }
}

// Best-network callbacks can replace a network without first losing it.
// Do not publish the new link until its initial blocked status has arrived.
internal class VpnWifiBest<N : Any> {
    private var best: N? = null
    private var link: VpnWifiLink? = null
    private var blocked = true
    val current: VpnWifiLink? get() = if (blocked) null else link

    fun available(network: N) {
        best = network
        link = null
        blocked = true
    }

    fun capabilities(network: N, value: VpnWifiLink?) {
        if (network == best) link = value
    }

    fun blocked(network: N, value: Boolean) {
        if (network == best) blocked = value
    }

    fun lost(network: N) {
        if (network == best) {
            best = null
            link = null
        }
    }
}

internal enum class WifiObservation(val label: String) {
    NO_UPLINK("uplink unavailable"), OTHER("non-wifi"), TYPE("wifi transport"),
    LOCATION("location unavailable"), REDACTED("identity incomplete"), IDENTIFIED("identity available"),
}

internal class VpnWifiObserver(
    context: Context, private val policy: WifiPolicy, private val uplink: UplinkObserver,
    private val locationReady: () -> Boolean, private val diagnostic: (WifiObservation) -> Unit,
    private val onCapture: (Boolean) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val manager = app.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val changes = VpnWifiChanges(policy)
    private var started = false
    private var registration: UplinkRegistration? = null
    private val physical = mutableMapOf<Long, VpnWifiBest<Network>>()
    private var identityEnabled = false
    private var lastObservation: WifiObservation? = null
    private var location: BroadcastReceiver? = null
    private var pending: Job? = null
    private var candidate: VpnWifiLink? = null
    private var candidateSince = 0L

    fun start() {
        if (started || !scope.isActive) return
        started = true
        if (manager == null || !policy.enabled) {
            onCapture(true)
            return
        }
        identityEnabled = canReadIdentity()
        if (Build.VERSION.SDK_INT >= 31) observeWifi(manager)
        if (policy.needsVpnIdentity) watchLocation(manager)
        refresh() // Also delivers a protected initial state if there is no callback.
    }

    private fun canReadIdentity() = policy.needsVpnIdentity && app.hasWifiPrecision() &&
        app.wifiLocationEnabled() && locationReady()

    private fun incomplete(link: VpnWifiLink) = link.wifi && policy.needsVpnIdentity &&
        (policy.ssids.isNotEmpty() && link.ssid == null || policy.bssids.isNotEmpty() && link.bssid == null)

    private suspend fun publish(link: VpnWifiLink?) {
        if (policy.logging) {
            val observation = when {
                link == null -> WifiObservation.NO_UPLINK
                !link.wifi -> WifiObservation.OTHER
                !policy.needsVpnIdentity -> WifiObservation.TYPE
                !identityEnabled -> WifiObservation.LOCATION
                incomplete(link) -> WifiObservation.REDACTED
                else -> WifiObservation.IDENTIFIED
            }
            if (lastObservation != observation) diagnostic(observation)
            lastObservation = observation
        }
        // Cancel a pending bypass as soon as a new read starts. Repeated
        // samples of the same association must not restart the 300 ms timer.
        val now = SystemClock.elapsedRealtime()
        if (candidate != link) {
            candidate = link
            candidateSince = now
        }
        if (!changes.shouldCapture(link)) delay(300L - (now - candidateSince))
        changes.update(link)?.let(onCapture)
    }

    // Reuse the service's blocked-aware physical uplink selection. Some
    // systems can report the VPN itself as the application's default.
    fun refresh() {
        if (!started || !scope.isActive) return
        pending?.cancel()
        pending = scope.launch {
            var retries = 0
            do {
                val enabled = identityEnabled
                val identities = physical.mapValues { it.value.current }
                val link = withContext(Dispatchers.IO) {
                    try {
                        readSelected(checkNotNull(manager), identities, enabled)
                    } catch (_: RuntimeException) {
                        null
                    }
                }
                publish(link)
                when {
                    retries < 4 && (link == null || enabled && incomplete(link)) -> delay(250L shl retries++)
                    link == null || link.wifi && enabled &&
                        (Build.VERSION.SDK_INT < 31 || identities[link.handle]?.let(::incomplete) != false) -> delay(5_000)
                    else -> break
                }
            } while (isActive)
        }
    }

    // Some vendor default callbacks expose only the transport. WifiManager's
    // fallback is process-wide, so bind it to the current link by IPv4 as well
    // as the network handle. Never guess on a secondary or IPv6-only link.
    @Suppress("DEPRECATION")
    private fun supplement(cm: ConnectivityManager, active: Network, primary: VpnWifiLink): VpnWifiLink {
        val info = app.getSystemService(WifiManager::class.java)?.connectionInfo ?: return primary
        val ip = info.ipAddress
        if (ip == 0) return primary
        val addresses = cm.getLinkProperties(active)?.linkAddresses ?: return primary
        val expected = ByteArray(4) { (ip ushr (8 * it)).toByte() }
        if (addresses.none { it.address is Inet4Address && it.address.address.contentEquals(expected) }) return primary
        val identity = VpnWifiLink.wifi(primary.handle, info.ssid, info.bssid)
        return primary.withIdentity(identity)
    }

    @Suppress("DEPRECATION")
    private fun readSelected(
        cm: ConnectivityManager, identities: Map<Long, VpnWifiLink?>, enabled: Boolean,
    ): VpnWifiLink? {
        fun selected() = uplink.read(ownTun = true, rootCapture = false).network
        val handle = selected() ?: return null
        val network = if (Build.VERSION.SDK_INT >= 28) Network.fromNetworkHandle(handle)
            else cm.allNetworks.firstOrNull { it.networkHandle == handle } ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (handle in identities && identities[handle] == null) return null
        val primary = snapshot(network, caps) {
            if (enabled && Build.VERSION.SDK_INT < 31) {
                app.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo
            } else null
        } ?: return null
        val known = primary.withIdentity(identities[handle])
        val result = if (Build.VERSION.SDK_INT >= 31 && enabled && incomplete(known))
            supplement(cm, network, known) else known
        return result.takeIf { selected() == handle }
    }

    private inline fun snapshot(
        network: Network, caps: NetworkCapabilities, info: () -> WifiInfo?,
    ): VpnWifiLink? {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        if (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) &&
            !(Build.VERSION.SDK_INT >= 31 && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) &&
            !(Build.VERSION.SDK_INT >= 35 && caps.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE))) return null
        if (!wifi || !policy.needsVpnIdentity) return VpnWifiLink(network.networkHandle, wifi)
        return try {
            val identity = info()
            VpnWifiLink.wifi(network.networkHandle, identity?.ssid, identity?.bssid)
        } catch (_: RuntimeException) {
            VpnWifiLink(network.networkHandle, true)
        }
    }

    // A Wi-Fi listener supplies identity, never the choice of network.
    @RequiresApi(31)
    private fun observeWifi(cm: ConnectivityManager) {
        registration?.close()
        registration = null
        physical.clear()
        if (!identityEnabled) return
        lateinit var listener: UplinkRegistration
        val flags = ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
        // Observe the physical Wi-Fi transport separately. Merely being
        // connected to Wi-Fi must never override a cellular default.
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val wifi = object : ConnectivityManager.NetworkCallback(flags) {
            override fun onAvailable(network: Network) {
                if (registration !== listener) return
                physical[network.networkHandle] = VpnWifiBest<Network>().apply { available(network) }
                refresh()
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (registration !== listener) return
                physical[network.networkHandle]?.capabilities(network, snapshot(network, capabilities) {
                    capabilities.transportInfo as? WifiInfo
                })
                refresh()
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (registration !== listener) return
                physical[network.networkHandle]?.blocked(network, blocked)
                refresh()
            }
            override fun onLost(network: Network) {
                if (registration !== listener) return
                physical.remove(network.networkHandle)
                refresh()
            }
        }
        listener = UplinkRegistration(CoroutineScope(scope.coroutineContext + Dispatchers.IO),
            { cm.registerNetworkCallback(request, wifi, main) },
            { runCatching { cm.unregisterNetworkCallback(wifi) } }, {})
        registration = listener
        listener.start()
    }

    private fun watchLocation(cm: ConnectivityManager) {
        fun reconcile() {
            if (!scope.isActive) return
            val enabled = canReadIdentity()
            if (enabled == identityEnabled) return
            identityEnabled = enabled
            if (Build.VERSION.SDK_INT >= 31) observeWifi(cm)
            refresh()
        }
        // A toggle can redact an unchanged association without a network event.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                reconcile()
            }
        }
        try {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(LocationManager.MODE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            location = receiver
        } catch (_: RuntimeException) {
            // Network callbacks still apply the platform's location redactions.
        }
        // Granting precise location need not change the connected network.
        scope.launch {
            while (isActive) {
                delay(5_000)
                reconcile()
            }
        }
    }

    override fun close() {
        scope.cancel()
        registration?.close()
        registration = null
        physical.clear()
        location?.let { runCatching { app.unregisterReceiver(it) } }
        location = null
        candidate = null
    }
}
