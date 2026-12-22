package app.yoshisumi.kakushi

import org.json.JSONObject

internal enum class StartupIssue(val code: String, val message: Int) {
    SITE_DOWNLOAD("geosite_download", R.string.startup_site_download),
    COUNTRY_DOWNLOAD("country_download", R.string.startup_country_download),
    ASN_DOWNLOAD("asn_download", R.string.startup_asn_download),
    SITE_MISSING("geosite_missing", R.string.startup_site_missing),
    COUNTRY_MISSING("country_missing", R.string.startup_country_missing),
    ASN_MISSING("asn_missing", R.string.startup_asn_missing),
    SITE_INVALID("geosite_invalid", R.string.startup_site_invalid),
    COUNTRY_INVALID("country_invalid", R.string.startup_country_invalid),
    ASN_INVALID("asn_invalid", R.string.startup_asn_invalid),
    SITE_CATEGORY("geosite_category", R.string.startup_site_category),
    GEO_SAVE("geo_save", R.string.startup_geo_save),
    DNS("concord_dns", R.string.startup_dns),
    DNS_LISTENER("concord_dns_listener", R.string.startup_dns_listener),
    RULE("concord_rule", R.string.startup_rule),
    RULE_PROVIDER("concord_rule_provider", R.string.startup_rule_provider),
    PROXY_PROVIDER("concord_proxy_provider", R.string.startup_proxy_provider),
    PROVIDER_LIST("concord_provider_list", R.string.startup_provider_list),
    PROVIDER_TIMEOUT("concord_provider_timeout", R.string.startup_provider_timeout),
    NODE("concord_node", R.string.startup_node),
    GROUP("concord_group", R.string.startup_group),
    MODE("concord_mode", R.string.startup_mode),
    STATE("concord_state", R.string.startup_state),
    APPLY_TIMEOUT("concord_apply_timeout", R.string.startup_apply_timeout),
    TIMEOUT("timeout", R.string.startup_timeout);

    companion object {
        val byCode = entries.associateBy { it.code }
    }
}

internal fun rpcTimeout(method: String) = CoreFailure("timeout", when (method) {
    "config.apply" -> StartupIssue.APPLY_TIMEOUT
    "provider.list" -> StartupIssue.PROVIDER_TIMEOUT
    else -> StartupIssue.TIMEOUT
})

internal fun concordRpcFailure(method: String, error: JSONObject): CoreFailure {
    val data = error.optJSONObject("data")
    val kind = data?.opt("kind")
    val code = error.optInt("code")
    return when {
        code == -32011 || kind == "rejected" || data?.optBoolean("fellBack") == true -> {
            val issue = if (method == "config.apply" && code == -32011 && data?.opt("kind") == "rejected")
                applyIssue(error, data) else null
            CoreFailure("concord_rejected", issue)
        }
        code == -32017 || kind == "payload_too_large" -> CoreFailure("large")
        code == -32015 || kind == "timeout" -> rpcTimeout(method)
        method == "tun.start" -> CoreFailure("tun")
        method == "config.apply" && kind == "not_found" && data.opt("entity") == "file" -> CoreFailure("read")
        method == "core.hello" || method == "core.init" -> CoreFailure("library")
        method == "provider.list" -> CoreFailure("concord_provider", StartupIssue.PROVIDER_LIST)
        method == "engine.start" || method == "engine.state" || method == "tun.stop" ||
            method == "config.apply" && kind == "conflict" -> CoreFailure(StartupIssue.STATE.code)
        else -> CoreFailure("failed")
    }
}

internal fun warningIssue(warning: JSONObject): StartupIssue? = when (warning.opt("code") as? String) {
    "proxy_quarantined" -> StartupIssue.NODE
    "provider_emptied" -> StartupIssue.PROXY_PROVIDER
    "group_members_dropped", "group_refused", "group_default_ignored" -> StartupIssue.GROUP
    "rule_unknown_script", "rule_never_matches" -> StartupIssue.RULE
    else -> when ((warning.opt("path") as? String)?.substringBefore('.')?.substringBefore('[')) {
        "dns", "hosts" -> StartupIssue.DNS
        "proxy-providers" -> StartupIssue.PROXY_PROVIDER
        "rule-providers" -> StartupIssue.RULE_PROVIDER
        "proxies" -> StartupIssue.NODE
        "proxy-groups" -> StartupIssue.GROUP
        "rules", "sub-rules" -> StartupIssue.RULE
        "mode" -> StartupIssue.MODE
        else -> null
    }
}

// In the pinned engine, ApiError::rejected duplicates one ApplyError in
// issues[0]. No section or geo identifier survives as a separate field.
// Recognize only the start of a known format, never search a name, URL or
// rule body for keywords. Drop all text before completing the RPC waiter.
private fun applyIssue(error: JSONObject, data: JSONObject): StartupIssue? {
    val message = error.opt("message") as? String ?: return null
    val issues = data.optJSONArray("issues") ?: return null
    if (issues.length() != 1 || issues.optJSONObject(0)?.opt("message") != message) return null
    val text = message.take(2048)
    geoIssue(text)?.let { return it }
    val wrapper = geoContext.find(text)
    if (wrapper != null && text.length == message.length) {
        val source = text.substring(wrapper.value.length)
        if ("] error: " !in source) geoIssue(source)?.let { return it }
    }
    return when {
        text.startsWith("dns.") || text.startsWith("'dns.") || text.startsWith("dns: ") ||
            text.startsWith("hosts[") || text.startsWith("DNS FallbackDomain[") ||
            text.startsWith("DNS FallbackGeosite[") || text.startsWith("load GeoIP dns fallback filter error, ") ->
            StartupIssue.DNS
        text.startsWith("rules[") || text.startsWith("sub-rules[") ||
            text.startsWith("sub-rule error: circular references [") || text == "sub-rule name is empty" ||
            text == "too many distinct rule targets" -> StartupIssue.RULE
        text.startsWith("parse rule provider ") || text.startsWith("rule provider ") ||
            text == "empty or incomplete inline rule provider" || text == "empty or incomplete rule provider" ->
            StartupIssue.RULE_PROVIDER
        text.startsWith("parse proxy provider ") -> StartupIssue.PROXY_PROVIDER
        text.startsWith("proxy group[") || text.startsWith("proxy group ") ||
            text.startsWith("loop is detected in ProxyGroup,") -> StartupIssue.GROUP
        text.startsWith("proxy [") || proxyIndex.containsMatchIn(text) ||
            text.startsWith("proxy ") && text.endsWith(" is the duplicate name") -> StartupIssue.NODE
        text.startsWith("yaml: unmarshal errors: mode: invalid mode ") -> StartupIssue.MODE
        else -> null
    }
}

private val proxyIndex = Regex("""^proxy [0-9]+: """)
private val geoContext = Regex(
    """^(?:(?:rules|sub-rules\[[^\]\r\n]+])\[[0-9]+] \[[^\r\n]*] error: """ +
        """|dns\.(?:proxy-server-)?nameserver-policy\[[0-9]+]: """ +
        """|(?:dns\.fake-ip-filter|sniffer\.(?:force|skip)-domain)\[[0-9]+] "[^"\r\n]*": """ +
        """|sniffer\.skip-(?:src|dst)-address: """ +
        """|DNS FallbackGeosite\[[0-9]+] format error: |load GeoIP dns fallback filter error, )"""
)

private fun geoIssue(text: String): StartupIssue? = when {
    text.startsWith("can't download GeoSite.dat: ") ||
        text == "can't download GeoSite database file: no data" -> StartupIssue.SITE_DOWNLOAD
    text.startsWith("can't download MMDB: ") ||
        text == "can't download MMDB database file: no data" -> StartupIssue.COUNTRY_DOWNLOAD
    text.startsWith("can't download ASN.mmdb: ") ||
        text == "can't download ASN database file: no data" -> StartupIssue.ASN_DOWNLOAD
    text.startsWith("can't find GeoSite.dat: ") -> StartupIssue.SITE_MISSING
    text.startsWith("can't find MMDB: ") -> StartupIssue.COUNTRY_MISSING
    text.startsWith("can't find ASN.mmdb: ") -> StartupIssue.ASN_MISSING
    text.startsWith("invalid MMDB database file: ") || text.startsWith("MMDB invalid: ") ->
        StartupIssue.COUNTRY_INVALID
    text.startsWith("invalid ASN database file: ") || text.startsWith("ASN.mmdb invalid: ") ->
        StartupIssue.ASN_INVALID
    text.startsWith("invalid GeoSite database file: ") || text.startsWith("GeoSite.dat invalid: ") ->
        StartupIssue.SITE_INVALID
    text.startsWith("failed to decode geodata file: GeoSite.dat, base error: ", ignoreCase = true) ->
        if (text.endsWith(", base error: code not found")) StartupIssue.SITE_CATEGORY else StartupIssue.SITE_INVALID
    text.startsWith("can't save GeoSite database file: ") || text.startsWith("can't save MMDB database file: ") ||
        text.startsWith("can't save ASN database file: ") -> StartupIssue.GEO_SAVE
    else -> null
}
