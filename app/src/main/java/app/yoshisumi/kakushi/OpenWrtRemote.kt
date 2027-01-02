package app.yoshisumi.kakushi

import org.json.JSONObject

// Never use the editable pairing label to select a protocol or grant access.
// A capability can only narrow the operations of an already approved peer.
internal class OpenWrtCapabilities private constructor(private val features: Set<String>) {
    val profiles = "profiles.yaml" in features
    val kernelChange = "openwrt.kernel" in features
    val pause = "openwrt.pause" in features
    private val groupTools = features.containsAll(listOf("tools.groups", "tools.nodes", "tools.delay"))

    fun allows(op: String) = when (op) {
        "profiles.list", "profiles.select", "profiles.add", "profiles.read", "profiles.write",
        "profiles.delete", "profiles.properties", "profiles.update", "profiles.backup", "profiles.restore" -> profiles
        "openwrt.kernel" -> kernelChange
        "openwrt.pause" -> pause
        "tools.groups", "tools.nodes", "tools.delay" -> groupTools
        "tools.overview", "tools.logs", "tools.geo" -> op in features
        else -> false
    }

    companion object {
        val legacy = OpenWrtCapabilities(setOf("profiles.yaml", "tools.overview", "tools.geo", "tools.logs"))
        fun advertised(reply: JSONObject) = OpenWrtCapabilities(reply.stringSet("capabilities"))
    }
}

private fun JSONObject.stringSet(key: String): Set<String> {
    val values = optJSONArray(key) ?: return emptySet()
    if (values.length() > 64) return emptySet()
    return (0 until values.length()).mapTo(mutableSetOf()) {
        values.opt(it) as? String ?: return emptySet()
    }
}

internal suspend fun negotiateOpenWrt(
    status: DeviceControlStatus, read: suspend (String, JSONObject) -> JSONObject,
): OpenWrtCapabilities? {
    controlCheck(status.management, "denied")
    if (status.hasPlatform) return status.openWrt
    // r1 predates platform reporting. Its basic "groups" is independent of
    // tools.groups, which it always rejects as local, even when stopped. The
    // other shipped peers implement this read or report an inactive core.
    // No file, setting, URL or command is sent to discover legacy support.
    return try {
        read("tools.groups", JSONObject().put("offset", 0))
        null
    } catch (e: DeviceControlFailure) {
        when (e.code) {
            "local" -> OpenWrtCapabilities.legacy
            "offline", "invalid", "failed", "stale" -> null
            else -> throw e
        }
    }
}

internal val openWrtKernels = listOf("concord", "kakusu")
internal fun openWrtKernelName(key: String) = when (key) {
    "concord" -> "Concord"
    "kakusu" -> "Kakusu"
    else -> error("Unknown kernel")
}

internal class OpenWrtStatus(raw: JSONObject, running: Boolean) {
    private fun transport(value: Any?, tcp: Boolean) = when (value) {
        "tun" -> "TUN"
        "tproxy" -> "TProxy"
        "redirect" -> if (tcp) "Redirect" else null
        else -> null
    }
    val kernel = (raw.opt("kernel") as? String)?.takeIf { it in openWrtKernels }
    val kernels = openWrtKernels.filter(raw.stringSet("kernels")::contains)
    val runningKernel = (raw.opt("runningKernel") as? String)?.takeIf { running && it in openWrtKernels }
    val capture = raw.opt("capture") as? Boolean
    val coreOnly = raw.opt("coreOnly") as? Boolean
    val proxy = raw.opt("proxy") as? Boolean
    val tcp = transport(raw.opt("tcp"), true)
    val udp = transport(raw.opt("udp"), false)
    val router = raw.opt("router") as? Boolean
    val lan = raw.opt("lan") as? Boolean
    val ipv4 = raw.opt("ipv4") as? Boolean
    val ipv6 = raw.opt("ipv6") as? Boolean
    val dns4 = raw.opt("dns4") as? Boolean
    val dns6 = raw.opt("dns6") as? Boolean
}

internal fun DeviceControlStatus.canSetKernel(key: String): Boolean {
    val config = router ?: return false
    return management && idle && !busy && openWrt?.kernelChange == true && config.kernel != null &&
        config.kernel != key && key in config.kernels && config.capture == false
}

internal val DeviceControlStatus.canPauseCapture: Boolean
    get() = management && running && !busy && !paused && openWrt?.pause == true && router?.capture == true

internal class OpenWrtChange(val view: String, val kernel: String? = null) {
    fun allowed(state: DeviceControlStatus) = view == state.view &&
        (if (kernel == null) state.canPauseCapture else state.canSetKernel(kernel))

    suspend fun send(state: DeviceControlStatus, call: suspend (String, JSONObject) -> JSONObject) {
        controlCheck(allowed(state))
        val args = JSONObject().put("view", view).put("confirm", true)
        val receipt = if (kernel == null) call("openwrt.pause", args)
            else call("openwrt.kernel", args.put("kernel", kernel))
        controlCheck(receipt.length() == 1 &&
            (if (kernel == null) receipt.opt("paused") == true else receipt.opt("kernel") == kernel), "unconfirmed")
    }
}

internal const val OPENWRT_YAML_LIMIT = 10 * 1024 * 1024
private val routerName = Regex("""[\p{L}\p{M}\p{N}\p{So} ._+()\[\]（）【】-]+""")
internal fun validOpenWrtName(name: String) = validRemoteProfileName(name) &&
    !name.startsWith('.') && !name.startsWith('-') && name.encodeToByteArray().size <= 180 &&
    '\uFFFD' !in name && routerName.matches(name)
