package app.yoshisumi.kakushi

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import kotlinx.coroutines.*
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

internal data class Link(
    val handle: Long, val dns: List<String>, val vpn: Boolean = false,
    val priority: Int = 0, val validated: Boolean = true,
    val platform: PlatformDns? = null,
    val path: UplinkPath? = null,
)

// Only compare default next hops, never local addresses (including temporary
// IPv6 addresses). Keep these details out of generated Link/Uplink strings.
internal data class DefaultHop(val ipv4: Boolean, val device: String?, val gateway: InetAddress?) {
    override fun toString() = "DefaultHop"
}

internal data class UplinkPath(
    val defaults: Set<DefaultHop>,
    val nat64: String?,
    val clat: Boolean,
) {
    override fun toString() = "UplinkPath"
}

private fun LinkProperties.uplinkPath(): UplinkPath {
    val defaults = routes.filter { it.isDefaultRoute }.mapTo(mutableSetOf()) {
        DefaultHop(it.destination.address is Inet4Address, it.`interface` ?: interfaceName, it.gateway)
    }
    val prefix = if (Build.VERSION.SDK_INT >= 30) nat64Prefix?.toString() else null
    // Stacked links aren't public. Check only Android's conventional CLAT
    // device for this interface, where visible to the app.
    val clat = try {
        interfaceName?.let { NetworkInterface.getByName("v4-$it") } != null
    } catch (_: SocketException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: NullPointerException) {
        // Pre-S Android can encounter a virtual interface without its parent.
        false
    }
    return UplinkPath(defaults, prefix, clat)
}

// Link properties can change on the same network, with the very same port-53
// addresses. Keep the private DNS identity only for in-memory change detection.
internal data class PlatformDns(val active: Boolean?, val server: String?)

// Android 9 has no raw-query API. Inactive can mean automatic private DNS
// is still being validated. Do not infer permission to query port 53.
internal fun platformDns(sdk: Int, active: Boolean?, server: String?): PlatformDns? =
    if (sdk >= 28) PlatformDns(active, server) else null

internal data class Uplink(
    val network: Long?, val dns: List<String>, val underlying: Long? = null,
    val platform: PlatformDns? = null,
    val path: UplinkPath? = null,
    val awaitingValidation: Boolean = false,
) {
    val dnsNetwork: Long get() = if (platform != null) network ?: 0L else 0L

    fun replaces(old: Uplink?) = old?.network != null && network != null &&
        (network != old.network || underlying != null && old.underlying != null && underlying != old.underlying)
}

private fun Link.uplink(physical: Link? = null) =
    Uplink(handle, dns, physical?.handle, platform, if (vpn) physical?.path else path)

internal fun chooseUplink(active: Link?, physical: List<Link>, ownTun: Boolean, rootCapture: Boolean = false): Uplink {
    if (active?.vpn == false) {
        val selected = active.uplink()
        return if (rootCapture && !active.validated) selected.copy(awaitingValidation = true) else selected
    }
    if (active == null) return Uplink(null, emptyList())
    val best = physical.asSequence().filter { !it.vpn }
        .minWithOrNull(compareByDescending<Link> { it.validated }.thenBy { it.priority }.thenBy { it.handle })
    // A local-only session must keep another VPN's DNS and routing policy.
    // The physical identity is useful for retiring connections, not DNS.
    if (!ownTun) return active.uplink(best)
    // Never feed the virtual DNS endpoints on our own TUN back to Concord.
    return best?.uplink() ?: Uplink(null, emptyList())
}

// Callbacks wake the provider worker during startup. All network reads and
// core updates stay on the serial worker, including the final TUN handoff.
internal class SessionUplink(private val read: () -> Uplink) {
    private var last: Uplink? = null
    private var connected: Uplink? = null
    private var startup: (() -> Unit)? = null
    private var dirty = true

    @Synchronized fun listen(wake: () -> Unit) {
        startup = wake
        dirty = true
    }

    @Synchronized fun changedDuringStartup(retry: Boolean = false) {
        if (!retry) dirty = true
        if (dirty) startup?.invoke()
    }

    // The last framework callback may arrive while a provider download is
    // blocked. Retry on the tools dispatcher, never inside the snapshot lock.
    suspend fun notifyStartup() {
        repeat(5) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                changedDuringStartup(retry = attempt > 0)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A subsequent callback may succeed first; finishStartup also
                // detaches the listener before any runtime publications.
                if (attempt < 4) delay(125L shl attempt)
            }
        }
    }

    @Synchronized fun finishStartup() {
        startup = null
        dirty = true
    }

    @Synchronized fun refresh(forceRead: Boolean = false, publish: (Uplink, Boolean) -> Unit) {
        if (!dirty && !forceRead) return
        readAndPublish(publish)
    }

    @Synchronized private fun readAndPublish(publish: (Uplink, Boolean) -> Unit): Uplink {
        dirty = true // Retry even a forced read if delivery fails.
        val current = read()
        // Root capture can start using a default before validation completes.
        // Refresh stale DNS on recovery, not on a transient validation loss.
        // A real route, DNS or handle change must always be published.
        val onlyLostValidation = current.awaitingValidation && current.copy(awaitingValidation = false) == last
        if (current != last && !onlyLostValidation) publish(current, current.replaces(connected))
        remember(current)
        return current
    }

    // A framework read or a core update may block. Check the same scope
    // before publishing and again before handing off the TUN descriptor.
    fun refreshActive(scope: CoroutineScope, publish: (Uplink, Boolean) -> Unit): Uplink {
        val current = readAndPublish { link, changed ->
            scope.ensureActive()
            publish(link, changed)
        }
        scope.ensureActive()
        return current
    }

    private fun remember(current: Uplink) {
        dirty = false
        last = current
        // A VPN can remain active while physical callbacks briefly report
        // no candidates. Keep the previous identity only for that same VPN.
        if (current.network != null && (current.network != connected?.network || current.underlying != null)) {
            connected = current
        }
    }
}

// Called from main; all reads and publications stay on the serial service worker.
internal class UplinkRefresh(
    private val worker: CoroutineScope,
    private val links: SessionUplink,
    private val publish: (Uplink, Boolean) -> Unit,
) {
    private var pending: Job? = null

    fun changed() {
        pending?.cancel()
        pending = worker.launch {
            var waitMs = 500L
            var rechecks = 0
            while (isActive) {
                try {
                    val current = links.refreshActive(this, publish)
                    // Publish offline immediately. A final onLost can race the
                    // default network read; recheck even after duplicate nulls.
                    if (current.network != null || rechecks >= 4) return@launch
                    delay(250L shl rechecks++)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    // The last framework callback may be the only one we get.
                    delay(waitMs)
                    waitMs = minOf(waitMs * 2, 30_000L)
                }
            }
        }
    }

    fun stop() { pending?.cancel() }
}

// start and close run on main. One IO job owns both Binder calls, including
// a registration that only returns after close. It sleeps while registered.
internal class UplinkRegistration(
    private val scope: CoroutineScope,
    private val register: () -> Unit,
    private val unregister: () -> Unit,
    private val recovered: () -> Unit,
    private val waitForRetry: suspend (Long) -> Unit = { delay(it) },
) : Closeable {
    private var closed = false
    private var listener: Job? = null

    fun start() {
        if (listener != null || closed) return
        listener = scope.launch(start = CoroutineStart.LAZY) {
            var retried = false
            var waitMs = 500L
            while (true) {
                ensureActive()
                try {
                    register()
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Callback quota can remain exhausted beyond the initial burst.
                    retried = true
                    waitForRetry(waitMs)
                    waitMs = if (waitMs == 4_000L) 30_000L else minOf(waitMs * 2, 300_000L)
                }
            }
            try {
                ensureActive()
                if (retried) recovered()
                awaitCancellation()
            } finally {
                unregister()
            }
        }
        listener?.start()
    }

    override fun close() {
        closed = true
        listener?.cancel()
    }
}

// Since API 29 each onAvailable is followed by an initial blocked status,
// *after* the link properties callback. Do not choose a pending candidate.
// Never hold this lock over ConnectivityManager calls on the service worker.
internal class UplinkAvailability<N : Any>(private val reportsBlocked: Boolean) {
    private val physical = mutableMapOf<N, Boolean>()
    private var current: N? = null
    private var superseded: N? = null
    private var lostDefault = false
    private var usable = false

    @Synchronized fun available(network: N, track: Boolean) {
        if (track) physical[network] = !reportsBlocked
        else {
            // A new default supersedes the previous one even without an
            // onLost for that still-connected physical network.
            if (current != network) superseded = current
            current = network
            lostDefault = false
            usable = !reportsBlocked
        }
    }

    @Synchronized fun lost(network: N, track: Boolean) {
        if (track) physical.remove(network)
        else if (current == network) lostDefault = true
    }

    @Synchronized fun blocked(network: N, track: Boolean, value: Boolean) {
        if (track) {
            if (network in physical) physical[network] = !value
        } else if (current == network) usable = !value
    }

    // The active network can already be known at startup before callbacks
    // register. Reject known blocks and stale reads after the default is lost.
    @Synchronized fun allowsDefault(network: N) =
        (if (current == network) usable && !lostDefault else lostDefault || superseded != network) &&
            physical[network] != false

    @Synchronized fun candidates() = physical.filterValues { it }.keys.toList()
}

/** Android may report a VPN as the default network across a Wi-Fi/cellular
 * handoff. Observe physical networks without requesting or binding to one. */
internal class UplinkObserver(
    private val manager: ConnectivityManager,
    private val main: Handler,
    private val changed: Runnable,
) : Closeable {
    // A VPN can stay active while Android blocks this UID on one of its
    // candidate networks. Keep blocked candidates out of DNS selection.
    private val availability = UplinkAvailability<Network>(Build.VERSION.SDK_INT >= 29)
    private val retries = CoroutineScope(Dispatchers.IO)
    private var closed = false
    private val urgent = Runnable { changed.run() }
    private val settled = Runnable { changed.run() }

    private inner class Callback(private val track: Boolean) : ConnectivityManager.NetworkCallback() {
        fun schedule(immediate: Boolean = false, settle: Boolean = false): Unit = synchronized(this@UplinkObserver) {
            if (closed) return@synchronized
            // Availability, transports and link properties arrive separately.
            main.removeCallbacks(changed)
            if (immediate) {
                // Don't let a burst of capability updates mask a lost handle
                // or defer a private DNS change behind the debounce window.
                main.removeCallbacks(urgent)
                main.post(urgent)
            } else main.postDelayed(changed, 200)
            if (settle) {
                // The worker may still see the old non-null default.
                main.removeCallbacks(settled)
                main.postDelayed(settled, 350)
            }
        }

        override fun onAvailable(network: Network) {
            availability.available(network, track)
            schedule(settle = !track)
        }

        override fun onLost(network: Network) {
            availability.lost(network, track)
            schedule(immediate = true, settle = true)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            availability.blocked(network, track, blocked)
            // An unblock may be the sole event after all offline retries.
            // Re-read on the worker, not from the framework callback.
            schedule(immediate = true)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = schedule()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            schedule(immediate = true)
    }

    private fun registration(track: Boolean, register: (Callback) -> Unit): UplinkRegistration {
        val callback = Callback(track)
        return UplinkRegistration(retries, { register(callback) },
            { runCatching { manager.unregisterNetworkCallback(callback) } },
            { callback.schedule(immediate = true) })
    }

    private val default = registration(false) { manager.registerDefaultNetworkCallback(it) }
    private val candidates = registration(true) {
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        manager.registerNetworkCallback(request, it)
    }

    fun start() {
        default.start()
        candidates.start()
    }

    // Only called on IO dispatchers, never from a NetworkCallback.
    fun read(ownTun: Boolean, rootCapture: Boolean): Uplink {
        val active = manager.activeNetwork?.takeIf(availability::allowsDefault)?.let(::link)
        val links = if (active?.vpn == true) availability.candidates().mapNotNull(::link) else emptyList()
        return chooseUplink(active, links, ownTun, rootCapture)
    }

    private fun link(network: Network): Link? {
        val caps = manager.getNetworkCapabilities(network) ?: return null
        val priority = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 3
            else -> 2
        }
        val properties = manager.getLinkProperties(network)
        val platform = if (Build.VERSION.SDK_INT >= 28) {
            platformDns(Build.VERSION.SDK_INT, properties?.isPrivateDnsActive, properties?.privateDnsServerName)
        } else null
        val dns = properties?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress }.map { if (':' in it) "[$it]:53" else "$it:53" }.distinct()
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        return Link(network.networkHandle, dns, vpn, priority,
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), platform,
            if (vpn) null else properties?.uplinkPath())
    }

    override fun close() {
        synchronized(this) { closed = true }
        retries.cancel()
        default.close()
        candidates.close()
        main.removeCallbacks(changed)
        main.removeCallbacks(urgent)
        main.removeCallbacks(settled)
    }
}
