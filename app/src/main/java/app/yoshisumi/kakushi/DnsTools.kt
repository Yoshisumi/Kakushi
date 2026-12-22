package app.yoshisumi.kakushi

import org.json.JSONObject
import java.net.IDN

internal const val DNS_CAPABILITIES = "inspectDnsCapabilities"
internal const val DNS_QUERY = "inspectDnsQuery"
internal const val DNS_CLEAR = "inspectDnsClearCache"
internal const val DNS_FLUSH = "inspectDnsFlushFakeIp"

internal val dnsRecordTypes = linkedMapOf(
    1 to "A", 28 to "AAAA", 5 to "CNAME", 15 to "MX", 16 to "TXT", 2 to "NS",
    6 to "SOA", 33 to "SRV", 12 to "PTR", 257 to "CAA", 65 to "HTTPS", 64 to "SVCB",
)

private val dnsLabel = Regex("[a-zA-Z0-9_-]{1,63}")

internal fun dnsQueryArgs(input: String, type: String, caps: JSONObject): JSONObject? {
    if (caps.has("error") || !caps.optBoolean("query") || type !in dnsRecordTypes.values) return null
    val name = dnsToolsName(input) ?: return null
    return JSONObject().put("name", name).put("qtype", type)
}

internal fun dnsToolsName(input: String): String? {
    if (input.length !in 1..512) return null
    val name = try {
        IDN.toASCII(input.trim()).removeSuffix(".")
    } catch (_: IllegalArgumentException) {
        return null
    }
    return name.takeIf { it.length in 1..253 && it.split('.').all { label ->
        dnsLabel.matches(label) && !label.startsWith('-') && !label.endsWith('-')
    } }
}

internal fun concordDns(rpc: ConcordRpc, operation: String, args: JSONObject): JSONObject {
    fun error(code: String) = JSONObject().put("error", code)
    return try {
        when (operation) {
            DNS_CAPABILITIES -> {
                val dns = rpc.call("core.stats", JSONObject().put("view", "detail")).optJSONObject("dns")
                JSONObject().put("query", true).put("cache", true)
                    .put("fakeIp", dns?.optJSONObject("fakeIpV4") != null || dns?.optJSONObject("fakeIpV6") != null)
            }
            DNS_QUERY -> {
                if (args.has("resolver") && args.opt("resolver") != "default") return error("resolver")
                val name = dnsToolsName(args.opt("name") as? String ?: "") ?: return error("name")
                val type = args.opt("qtype") as? String
                if (type == null || type !in dnsRecordTypes.values) return error("type")
                val reply = rpc.call("dns.query", JSONObject().put("name", name).put("qtype", type))
                val result = JSONObject().put("rcode", reply.getInt("rcode"))
                    .put("truncated", reply.getBoolean("truncated"))
                for (section in listOf("answers", "authorities", "additionals")) {
                    result.put(section, reply.getJSONArray(section))
                }
                if (result.toString().toByteArray().size > 85_000) error("large") else result
            }
            DNS_CLEAR, DNS_FLUSH -> {
                rpc.call(if (operation == DNS_CLEAR) "dns.clearCache" else "dns.flushFakeIp")
                JSONObject()
            }
            else -> error("request")
        }
    } catch (failure: CoreFailure) {
        error(if (failure.reason == "timeout") "timeout" else "dns")
    } catch (_: Exception) {
        error("dns")
    }
}
