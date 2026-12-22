package app.yoshisumi.kakushi

import android.content.Context
import java.io.File
import java.util.Properties

internal const val WIFI_LIST_LIMIT = 256

internal fun validWifiSsid(value: String): Boolean {
    if (value.length !in 1..32 || value.isBlank() || value.any(Char::isISOControl)) return false
    // Check Android's privacy placeholder without trimming the actual network name.
    val label = value.trim().removeSurrounding("\"").trim()
    if (label.isEmpty() || label.equals("<unknown ssid>", ignoreCase = true)) return false
    val bytes = value.toByteArray()
    return bytes.size <= 32 && bytes.toString(Charsets.UTF_8) == value
}

private val mac = Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")

internal fun validWifiBssid(value: String): Boolean =
    value.length == 17 && mac.matches(value) && value != "02:00:00:00:00:00" &&
        value != "00:00:00:00:00:00" && !value.equals("ff:ff:ff:ff:ff:ff", ignoreCase = true)

internal data class WifiPolicy(
    val enabled: Boolean = false,
    val disconnected: Boolean = true,
    val connected: Boolean = true,
    val match: Boolean = true,
    val logging: Boolean = false,
    val allowList: Boolean = false,
    val ssids: List<String> = emptyList(),
    val bssids: List<String> = emptyList(),
) {
    val needsVpnIdentity get() = enabled && connected && match && (ssids.isNotEmpty() || bssids.isNotEmpty())

    // Accept the actual SSID. Strip WifiInfo.getSSID()'s single pair of transport
    // quotes at the Android boundary only; quotes in the name itself are literal.
    fun shouldCapture(wifi: Boolean, ssid: String?, bssid: String?): Boolean {
        if (!enabled) return true
        if (!wifi) return disconnected
        if (!connected || !match) return connected
        // A missing or redacted identifier cannot match either list. The other
        // identifier can still match, even when the first one is unavailable.
        val hit = (ssid != null && validWifiSsid(ssid) && ssid in ssids) ||
            (bssid != null && validWifiBssid(bssid) && bssids.any { it.equals(bssid, ignoreCase = true) })
        return hit == allowList
    }

    // A failure to determine the transport is not evidence of a disconnect.
    // Only capture if both possible transport decisions agree to do so.
    fun shouldCaptureWithoutIdentity(wifi: Boolean? = null): Boolean =
        if (wifi != null) shouldCapture(wifi, null, null)
        else shouldCapture(false, null, null) && shouldCapture(true, null, null)

    fun valid() = ssids.size <= WIFI_LIST_LIMIT && bssids.size <= WIFI_LIST_LIMIT &&
        ssids.all(::validWifiSsid) && bssids.all(::validWifiBssid)

    override fun toString() = "WifiPolicy(enabled=$enabled, match=$match, allowList=$allowList)"
}

internal class InvalidWifiPolicy : IllegalArgumentException("Invalid Wi-Fi policy")

internal class WifiPolicyFile(private val file: File) {
    fun read(): WifiPolicy {
        val input = file.openSetting() ?: return WifiPolicy()
        return input.use {
            if (it.channel.size() !in 1L..131072L) throw InvalidWifiPolicy()
            try {
                val data = Properties().apply { load(it.buffered()) }
                fun field(key: String) = requireNotNull(data.getProperty(key))
                fun flag(key: String) = field(key).toBooleanStrict()
                fun entries(key: String): List<String> {
                    val count = field(key).toInt()
                    require(count in 0..WIFI_LIST_LIMIT)
                    return List(count) { index -> field("$key.$index") }
                }
                val policy = WifiPolicy(
                    enabled = flag("enabled"), disconnected = flag("disconnected"),
                    connected = flag("connected"), match = flag("match"), logging = flag("logging"),
                    allowList = flag("allowList"), ssids = entries("ssids"), bssids = entries("bssids"),
                )
                require(data.size == 8 + policy.ssids.size + policy.bssids.size && policy.valid())
                policy
            } catch (_: IllegalArgumentException) {
                // Parser diagnostics can include part of a private value.
                throw InvalidWifiPolicy()
            }
        }
    }

    fun write(policy: WifiPolicy) {
        if (!policy.valid()) throw InvalidWifiPolicy()
        val data = Properties().apply {
            fun entries(key: String, values: List<String>) {
                setProperty(key, values.size.toString())
                values.forEachIndexed { index, value -> setProperty("$key.$index", value) }
            }
            setProperty("enabled", policy.enabled.toString())
            setProperty("disconnected", policy.disconnected.toString())
            setProperty("connected", policy.connected.toString())
            setProperty("match", policy.match.toString())
            setProperty("logging", policy.logging.toString())
            setProperty("allowList", policy.allowList.toString())
            entries("ssids", policy.ssids)
            entries("bssids", policy.bssids)
        }
        file.atomicWrite { data.store(it, null) }
    }
}

// Never inherit a Root bypass list (or opt into identity access) on a VPN upgrade.
private fun Context.wifiPolicyFile(vpn: Boolean) = WifiPolicyFile(File(noBackupFilesDir,
    if (vpn) "vpn-wifi-policy.properties" else "wifi-policy.properties"))

internal fun Context.readWifiPolicy(vpn: Boolean): WifiPolicy = wifiPolicyFile(vpn).read()

// Only the UI writes, inside routingWrites. The service can read either complete
// snapshot during a live edit without contending for the active profile lease.
internal fun Context.writeWifiPolicy(policy: WifiPolicy, vpn: Boolean) = wifiPolicyFile(vpn).write(policy)
