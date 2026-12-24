package app.yoshisumi.kakushi

import java.io.File
import java.io.IOException
import java.util.Properties

internal enum class AccessMode { ALL, ALLOW, DENY }
internal enum class AccessSort { NAME, PACKAGE, INSTALLED, UPDATED }
internal enum class CaptureMode(val label: String) {
    VPN("VPN Service"), TPROXY("TProxy"), EBPF("eBPF");
    val requiresRoot get() = this != VPN
}

internal data class NetworkSettings(
    val routeSystemTraffic: Boolean = true,
    val bypassLan: Boolean = true,
    val ipv6: Boolean = true,
    val dnsHijacking: Boolean = true,
    val allowBypass: Boolean = false,
    val metered: Boolean = false,
    val systemProxy: Boolean = false,
    val mode: AccessMode = AccessMode.ALL,
    val allowPackages: Set<String> = emptySet(),
    val denyPackages: Set<String> = emptySet(),
    val sort: AccessSort = AccessSort.NAME,
    val reverse: Boolean = false,
    val showSystem: Boolean = false,
    val showOffline: Boolean = false,
    val captureMode: CaptureMode = CaptureMode.VPN,
    val proxyRcsVoWifi: Boolean = false,
) {
    val useVpn get() = routeSystemTraffic && !captureMode.requiresRoot
    val useRoot get() = routeSystemTraffic && captureMode.requiresRoot
    val packages get() = listFor(mode)

    fun listFor(target: AccessMode) = when (target) {
        AccessMode.ALL -> emptySet()
        AccessMode.ALLOW -> allowPackages
        AccessMode.DENY -> denyPackages
    }

    fun editList(target: AccessMode, change: (Set<String>) -> Set<String>) = when (target) {
        AccessMode.ALL -> error("ALL has no editable list")
        AccessMode.ALLOW -> copy(allowPackages = change(allowPackages))
        AccessMode.DENY -> copy(denyPackages = change(denyPackages))
    }

    fun proxyPort(mixedPort: Int) =
        mixedPort.takeIf { routeSystemTraffic && systemProxy && it in 1024..65535 }

    // Android treats an omitted allow-list as "all". Count successful additions,
    // not stored package names: uninstall can race both lookup and Builder calls.
    fun applyAccess(
        ownPackage: String, ownUid: Int, uid: (String) -> Int?,
        allow: (String) -> Boolean, deny: (String) -> Boolean,
    ) {
        if (mode != AccessMode.ALLOW) check(deny(ownPackage))
        if (mode == AccessMode.ALL) return
        var allowed = false
        for (name in packages) {
            if (name == ownPackage || name.isBlank()) continue
            val id = uid(name) ?: continue
            if (id == ownUid || id < 0) continue
            if (mode == AccessMode.DENY) deny(name)
            else if (allow(name)) allowed = true
        }
        if (mode == AccessMode.ALLOW && !allowed) throw EmptyAccessListException()
    }
}

internal class EmptyAccessListException : IllegalStateException("No installed apps in allow-list")

internal class InvalidNetworkSettings : IllegalArgumentException("Invalid network settings")

// Single writer (UI). Rename within the same directory so even on Android 7 a
// concurrent :concord reader sees a complete old or new file, never a backup gap.
internal class NetworkFile(private val file: File) {
    fun read(): NetworkSettings {
        val input = file.openSetting() ?: return NetworkSettings()
        val p = input.buffered().use {
            try {
                Properties().apply { load(it) }
            } catch (_: IllegalArgumentException) {
                throw InvalidNetworkSettings()
            }
        }
        return try {
            decode(p)
        } catch (_: IllegalArgumentException) {
            throw InvalidNetworkSettings()
        }
    }

    private fun decode(p: Properties): NetworkSettings {
        fun field(key: String) = requireNotNull(p.getProperty(key))
        fun flag(key: String) = field(key).toBooleanStrict()
        fun names(key: String) = field(key).split(',').filter { it.isNotBlank() }.toSet()
        val mode = AccessMode.valueOf(field("mode"))
        val split = p.containsKey("allowPackages") || p.containsKey("denyPackages")
        // The original ALL mode let users prepare the shared list for either
        // direction. Preserve both choices once; never seed the opposite of
        // an active policy. Require BOTH keys after migration, even if empty.
        val legacy = if (split) emptySet() else names("packages")
        return NetworkSettings(
            routeSystemTraffic = flag("tun"), bypassLan = flag("lan"), ipv6 = flag("ipv6"),
            dnsHijacking = flag("hijack"), allowBypass = flag("bypass"), metered = flag("metered"),
            systemProxy = flag("proxy"),
            mode = mode,
            allowPackages = if (split) names("allowPackages") else if (mode == AccessMode.DENY) emptySet() else legacy,
            denyPackages = if (split) names("denyPackages") else if (mode == AccessMode.ALLOW) emptySet() else legacy,
            sort = AccessSort.valueOf(field("sort")), reverse = flag("reverse"), showSystem = flag("system"),
            showOffline = p.getProperty("offline", "false").toBooleanStrict(),
            captureMode = CaptureMode.valueOf(p.getProperty("capture", CaptureMode.VPN.name)),
            proxyRcsVoWifi = p.getProperty("proxyRcsVoWifi", "false").toBooleanStrict(),
        )
    }

    fun write(s: NetworkSettings) {
        val properties = Properties().apply {
            setProperty("tun", s.routeSystemTraffic.toString())
            setProperty("capture", s.captureMode.name)
            setProperty("proxyRcsVoWifi", s.proxyRcsVoWifi.toString())
            setProperty("lan", s.bypassLan.toString())
            setProperty("ipv6", s.ipv6.toString())
            setProperty("hijack", s.dnsHijacking.toString())
            setProperty("bypass", s.allowBypass.toString())
            setProperty("metered", s.metered.toString())
            setProperty("proxy", s.systemProxy.toString())
            setProperty("mode", s.mode.name)
            setProperty("packages", s.packages.joinToString(","))
            setProperty("allowPackages", s.allowPackages.joinToString(","))
            setProperty("denyPackages", s.denyPackages.joinToString(","))
            setProperty("offline", s.showOffline.toString())
            setProperty("sort", s.sort.name)
            setProperty("reverse", s.reverse.toString())
            setProperty("system", s.showSystem.toString())
        }
        val pending = File(file.parentFile, "${file.name}.new")
        pending.outputStream().use {
            properties.store(it, null)
            it.fd.sync()
        }
        if (!pending.renameTo(file)) throw IOException("Cannot replace network settings")
    }
}

internal const val DNS4 = "172.19.0.2"
internal const val DNS6 = "fdfe:dcba:9876::2"

// Positive routes work before API 33, where excludeRoute is unavailable. Use
// CMFA's private, link-local, multicast and broadcast exclusions. The virtual
// DNS endpoints themselves are inside private ranges and need host routes.
private val publicV4 by lazy {
    val excluded = listOf(
        1L..0x00ffffffL, 0x0a000000L..0x0affffffL, 0x7f000000L..0x7fffffffL,
        0xa9fe0000L..0xa9feffffL, 0xac100000L..0xac1fffffL, 0xc0a80000L..0xc0a8ffffL,
        0xe0000000L..0xefffffffL, 0xffffffffL..0xffffffffL,
    )
    buildList {
        fun split(start: Long, prefix: Int) {
            val size = 1L shl (32 - prefix)
            val end = start + size - 1
            if (excluded.any { start in it && end in it }) return
            if (excluded.any { it.first <= end && it.last >= start }) {
                split(start, prefix + 1)
                split(start + size / 2, prefix + 1)
            } else {
                val ip = (3 downTo 0).joinToString(".") { ((start shr (it * 8)) and 255L).toString() }
                add(ip to prefix)
            }
        }
        split(0L, 0)
        add(DNS4 to 32)
    }
}

private val publicV6 = listOf(
    "::" to 1, "8000::" to 2, "c000::" to 3, "e000::" to 4, "f000::" to 5,
    "f800::" to 6, "fe00::" to 9, "fec0::" to 10, DNS6 to 128,
)

internal fun NetworkSettings.routes(fakeIpRoutes: List<String> = emptyList()): List<Pair<String, Int>> = buildList {
    if (bypassLan) addAll(publicV4) else add("0.0.0.0" to 0)
    if (ipv6) {
        if (bypassLan) addAll(publicV6) else add("::" to 0)
    }
    if (bypassLan && fakeIpRoutes.isNotEmpty()) addFakeIpRoutes(fakeIpRoutes, ipv6)
}
