package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject

internal enum class RemoteKind { FLAG, CHOICE, NUMBER, PORT, COUNTRY, LIST, MAP, WIFI, APP, GEO, RULES }

internal class RemoteField(
    val key: String, val label: Int, val kind: RemoteKind = RemoteKind.FLAG,
    val choices: List<String> = emptyList(), val protocol: String = "",
) {
    val blind get() = kind in setOf(RemoteKind.LIST, RemoteKind.MAP, RemoteKind.WIFI, RemoteKind.RULES)
}

internal enum class RemoteSection(val title: Int) {
    NETWORK(R.string.net_title), ACCESS(R.string.net_access), CORE(R.string.nav_overrides),
    GENERAL(R.string.ov_general), PORTS(R.string.ov_ports), DNS(R.string.ov_dns),
    FAKE(R.string.ov_fake), FALLBACK(R.string.ov_fallback), SNIFF(R.string.ov_sniffer),
    RULES(R.string.cp_rules), BOOT(R.string.nav_automation), WIFI(R.string.wifi_title), LOOK(R.string.appearance),
    WIDGETS(R.string.home_widgets), GEO(R.string.nav_resources);

    val isOverride get() = this in GENERAL..SNIFF
    val preference get() = this == BOOT || this == LOOK || this == WIDGETS
}

private fun choice(key: String, title: Int, vararg values: String) =
    RemoteField(key, title, RemoteKind.CHOICE, values.toList())

internal fun RemoteSection.fields(): List<RemoteField> = when (this) {
    RemoteSection.NETWORK -> listOf(
        RemoteField("route", R.string.net_tun), RemoteField("lan", R.string.net_lan),
        RemoteField("hijack", R.string.net_hijack),
        RemoteField("proxyRcsVoWifi", R.string.net_proxy_rcs_vowifi), RemoteField("ipv6", R.string.ov_ipv6),
        RemoteField("bypass", R.string.net_bypass), RemoteField("metered", R.string.net_metered),
        RemoteField("proxy", R.string.net_proxy), RemoteField("speed", R.string.show_speed),
    )
    RemoteSection.ACCESS -> listOf(
        choice("mode", R.string.net_access, "ALL", "ALLOW", "DENY"),
        RemoteField("system", R.string.net_system), RemoteField("offline", R.string.access_offline),
        RemoteField("reverse", R.string.net_reverse),
        choice("sort", R.string.net_sort, "NAME", "PACKAGE", "INSTALLED", "UPDATED"),
        RemoteField("ALLOW", R.string.access_allow, RemoteKind.APP),
        RemoteField("DENY", R.string.access_deny, RemoteKind.APP),
    )
    RemoteSection.CORE -> listOf(
        RemoteField("mtu", R.string.rs_mtu, RemoteKind.NUMBER),
        RemoteField("congestion", R.string.core_congestion, RemoteKind.CHOICE, controllers),
        RemoteField("close", R.string.core_close_switch),
    )
    RemoteSection.GENERAL -> listOf(
        choice("mode", R.string.ov_mode, "rule", "global", "direct"),
        choice("log-level", R.string.ov_log, "error", "warning", "debug", "silent"),
        RemoteField("ipv6", R.string.ov_ipv6), RemoteField("unified-delay", R.string.ov_delay),
        RemoteField("tcp-concurrent", R.string.ov_tcp),
        choice("find-process-mode", R.string.ov_process, "off", "strict", "always"),
        RemoteField("hosts", R.string.ov_hosts, RemoteKind.MAP),
    )
    RemoteSection.PORTS -> listOf(
        RemoteField("mixed-port", R.string.ov_mixed, RemoteKind.PORT),
        RemoteField("port", R.string.ov_http, RemoteKind.PORT),
        RemoteField("socks-port", R.string.ov_socks, RemoteKind.PORT),
    )
    RemoteSection.DNS -> listOf(
        RemoteField("dns.enable", R.string.ov_strategy),
        choice("dns.enhanced-mode", R.string.ov_enhanced, "normal", "redir-host", "fake-ip"),
        RemoteField("dns.ipv6", R.string.ov_ipv6), RemoteField("dns.prefer-h3", R.string.ov_h3),
        RemoteField("dns.use-hosts", R.string.ov_use_hosts),
        RemoteField("dns.use-system-hosts", R.string.ov_system_hosts),
        RemoteField("clash-for-android.append-system-dns", R.string.ov_append),
        RemoteField("dns.nameserver", R.string.ov_ns, RemoteKind.LIST),
        RemoteField("dns.default-nameserver", R.string.ov_default, RemoteKind.LIST),
        RemoteField("dns.nameserver-policy", R.string.ov_policy, RemoteKind.MAP),
        RemoteField("dns.proxy-server-nameserver", R.string.ov_proxy_ns, RemoteKind.LIST),
        RemoteField("dns.proxy-server-nameserver-policy", R.string.ov_proxy_policy, RemoteKind.MAP),
        RemoteField("dns.direct-nameserver", R.string.ov_direct_ns, RemoteKind.LIST),
        RemoteField("dns.direct-nameserver-follow-policy", R.string.ov_direct_policy),
        RemoteField("dns.respect-rules", R.string.ov_rules),
    )
    RemoteSection.FAKE -> listOf(
        choice("dns.fake-ip-filter-mode", R.string.ov_filter_mode, "blacklist", "whitelist", "rule"),
        RemoteField("dns.fake-ip-filter", R.string.ov_filter, RemoteKind.LIST),
        RemoteField("profile.store-fake-ip", R.string.ov_store),
    )
    RemoteSection.FALLBACK -> listOf(
        RemoteField("dns.fallback", R.string.ov_fallback_ns, RemoteKind.LIST),
        RemoteField("dns.fallback-filter.geoip", R.string.ov_geoip),
        RemoteField("dns.fallback-filter.geoip-code", R.string.ov_country, RemoteKind.COUNTRY),
        RemoteField("dns.fallback-filter.domain", R.string.ov_domains, RemoteKind.LIST),
        RemoteField("dns.fallback-filter.ipcidr", R.string.ov_cidr, RemoteKind.LIST),
        RemoteField("dns.fallback-lazy-query", R.string.ov_lazy),
    )
    RemoteSection.SNIFF -> buildList {
        add(RemoteField("sniffer.enable", R.string.ov_sniffer))
        add(RemoteField("sniffer.force-dns-mapping", R.string.ov_mapping))
        add(RemoteField("sniffer.parse-pure-ip", R.string.ov_pure_ip))
        add(RemoteField("sniffer.override-destination", R.string.ov_dest))
        for (p in listOf("HTTP", "TLS", "QUIC")) {
            add(RemoteField("sniffer.sniff.$p.ports", R.string.ov_sniff_ports, RemoteKind.LIST, protocol = p))
            add(RemoteField("sniffer.sniff.$p.override-destination", R.string.ov_sniff_dest, protocol = p))
        }
        add(RemoteField("sniffer.force-domain", R.string.ov_force_domain, RemoteKind.LIST))
        add(RemoteField("sniffer.skip-domain", R.string.ov_skip_domain, RemoteKind.LIST))
        add(RemoteField("sniffer.skip-src-address", R.string.ov_skip_src, RemoteKind.LIST))
        add(RemoteField("sniffer.skip-dst-address", R.string.ov_skip_dst, RemoteKind.LIST))
    }
    RemoteSection.RULES -> listOf(RemoteField("extra", R.string.profile_extra, RemoteKind.RULES))
    RemoteSection.BOOT -> listOf(RemoteField("boot", R.string.automation_boot),
        RemoteField("restore", R.string.automation_restore))
    RemoteSection.WIFI -> listOf(
        RemoteField("enabled", R.string.wifi_enabled), RemoteField("connected", R.string.wifi_connected),
        RemoteField("disconnected", R.string.wifi_disconnected), RemoteField("match", R.string.wifi_match),
        RemoteField("allow", R.string.access_allow),
        RemoteField("ssids", R.string.wifi_ssids, RemoteKind.WIFI),
        RemoteField("bssids", R.string.wifi_bssids, RemoteKind.WIFI),
    )
    RemoteSection.LOOK -> listOf(
        choice("theme", R.string.appearance, "system", "light", "dark"),
        RemoteField("dynamic", R.string.dynamic_color), RemoteField("nothing", R.string.nothing),
        choice("nodeColumns", R.string.node_columns, "1", "2", "3"),
        RemoteField("hideFailedNodes", R.string.node_hide_failed),
        choice("nodeOrder", R.string.inspect_proxies, "original", "name", "delay"),
    )
    RemoteSection.WIDGETS -> HomeMetric.entries.map { RemoteField(it.id, it.label) }
    RemoteSection.GEO -> geoFiles.map { RemoteField(it, R.string.geo_choose, RemoteKind.GEO) }
}

internal fun rsRequire(condition: Boolean, reason: String = "invalid") {
    if (!condition) throw DeviceControlFailure(reason)
}

internal fun rsInvalid(): Nothing = throw DeviceControlFailure("invalid")

internal class RemoteEdit(
    val section: RemoteSection, val field: RemoteField?, val version: String?, val value: Any?,
    val offset: Int, val search: String,
)

internal fun remoteEdit(op: String, args: JSONObject, upload: Boolean): RemoteEdit {
    val section = RemoteSection.entries.singleOrNull { it.name == args.opt("section") } ?: rsInvalid()
    val keys = mutableSetOf("section")
    val write = op != "settings.read"
    rsRequire(op in setOf("settings.read", "settings.write", "settings.install"))
    rsRequire(upload == (op == "settings.install") && (!write || upload == (section == RemoteSection.GEO)))
    if (write) {
        keys += setOf("version", "key", "confirm")
        rsRequire(args.opt("confirm") == true)
        if (!upload) keys += "value"
    }
    var offset = 0
    var search = ""
    if (section == RemoteSection.ACCESS) {
        keys += setOf("offset", "search")
        offset = args.opt("offset") as? Int ?: rsInvalid()
        search = args.opt("search") as? String ?: rsInvalid()
        rsRequire(offset in 0..100000 && offset % REMOTE_APP_PAGE == 0 &&
            search.length <= 128 && search.none(Char::isISOControl) &&
            search.encodeToByteArray().decodeToString() == search)
    }
    rsRequire(args.keys().asSequence().toSet() == keys)
    if (!write) return RemoteEdit(section, null, null, null, offset, search)
    val version = args.opt("version") as? String ?: rsInvalid()
    rsRequire(version.matches(Regex("[0-9a-f]{64}")))
    val field = section.fields().singleOrNull { it.key == args.opt("key") } ?: rsInvalid()
    val raw = args.opt("value")
    val value = when {
        upload -> null
        section.isOverride && raw === JSONObject.NULL -> null
        else -> field.parseRemote(raw)
    }
    return RemoteEdit(section, field, version, value, offset, search)
}

internal fun RemoteField.parseRemote(raw: Any?): Any {
    if (kind == RemoteKind.FLAG) return raw as? Boolean ?: rsInvalid()
    if (kind == RemoteKind.NUMBER) return (raw as? Int)?.takeIf { it in 1280..9000 } ?: rsInvalid()
    if (kind == RemoteKind.PORT) return (raw as? Int)?.takeIf { it in 1024..65535 } ?: rsInvalid()
    val text = raw as? String ?: rsInvalid()
    val limit = if (kind == RemoteKind.RULES) 65536 else 32768
    rsRequire(text.length <= limit && text.encodeToByteArray().size <= limit &&
        text.encodeToByteArray().decodeToString() == text && text.none { it.isISOControl() && it !in "\r\n\t" })
    val lines = text.lines()
    val trimmed = lines.map { it.trim() }.filter(String::isNotEmpty)
    return when (kind) {
        RemoteKind.CHOICE -> text.takeIf { it in choices } ?: rsInvalid()
        RemoteKind.COUNTRY -> text.takeIf { it.matches(Regex("[a-zA-Z]{2}")) }?.uppercase() ?: rsInvalid()
        RemoteKind.APP -> text.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_.]{0,254}")) } ?: rsInvalid()
        RemoteKind.RULES -> try {
            extraRuleLines(text).also { rules ->
                rsRequire(rules.none { it.startsWith("PROCESS-PATH,") })
            }
        } catch (_: InvalidExtraRule) { rsInvalid() }
        RemoteKind.WIFI -> {
            val entries = if (text.isEmpty()) emptyList() else lines
            rsRequire(entries.size <= WIFI_LIST_LIMIT && entries.all {
                if (key == "ssids") validWifiSsid(it) else validWifiBssid(it)
            })
            entries
        }
        RemoteKind.LIST -> {
            rsRequire(trimmed.isNotEmpty())
            if (trimmed == listOf("[]")) {
                rsRequire(protocol.isEmpty() && key !in setOf("dns.nameserver", "dns.default-nameserver"))
                JSONArray()
            } else {
                rsRequire(trimmed.none { it == "[]" } && (protocol.isEmpty() || trimmed.all(::validSniffPort)))
                if (key.endsWith("nameserver") || key == "dns.fallback") rsRequire(trimmed.all(::remoteResolver))
                JSONArray(trimmed)
            }
        }
        RemoteKind.MAP -> {
            rsRequire(trimmed.isNotEmpty())
            try {
                val pairs = overridePairs(trimmed)
                rsRequire(pairs.keys.none { it == "<<" || it.startsWith('/') || '\\' in it })
                if (key != "hosts") rsRequire(pairs.values.all { entries -> entries.all(::remoteResolver) })
                overrideMapping(trimmed)
            } catch (_: IllegalArgumentException) { rsInvalid() }
        }
        else -> rsInvalid()
    }
}

private fun remoteResolver(entry: String): Boolean {
    if (entry.any { it.isWhitespace() || it == '\\' || it == '@' }) return false
    val endpoint = entry.substringBefore('#')
    if ("://" !in endpoint) return endpoint.matches(Regex("[A-Za-z0-9._:\\[\\]-]+"))
    val protocol = endpoint.substringBefore("://")
    val address = endpoint.substringAfter("://")
    if (protocol == "system") return address.isEmpty()
    if (protocol !in setOf("https", "h3", "tls", "quic", "udp", "tcp", "dhcp", "rcode")) return false
    return address.isNotEmpty() && address.first() !in "/?" && !address.contains("://")
}

// Only validated public scalars may travel back. Never stringify an arbitrary
// saved value: even a normally boolean field may contain damaged/private data.
internal fun RemoteSection.publicOverrides(source: JSONObject): JSONObject {
    rsRequire(isOverride)
    val visible = OverrideFilter(source, null, false)
    return JSONObject().also { out ->
        for (f in fields()) {
            if (!visible.matches(f.key, "", "")) continue
            val raw = source.overrideValue(f.key)
            out.put(f.key, when {
                raw == null -> JSONObject.NULL
                f.blind -> true
                else -> try { f.parseRemote(raw) } catch (_: DeviceControlFailure) { throw DeviceControlFailure("local") }
            })
        }
    }
}

internal fun RemoteEdit.mergeOverrides(source: JSONObject, network: NetworkSettings): JSONObject {
    val f = field ?: rsInvalid()
    rsRequire(section.publicOverrides(source).has(f.key), "local")
    var parent = source
    for (part in f.key.split('.').dropLast(1)) {
        if (!parent.has(part)) break
        parent = parent.optJSONObject(part) ?: throw DeviceControlFailure("local")
    }
    val next = source.updatedOverride(f.key, value)
    if (f.kind == RemoteKind.PORT) {
        val ports = section.fields().mapNotNull { next.opt(it.key)?.let { v -> it.parseRemote(v) as Int } }
        rsRequire(ports.distinct().size == ports.size)
        rsRequire(network.routeSystemTraffic || ports.isNotEmpty())
        rsRequire(!network.useVpn || !network.systemProxy || next.has("mixed-port") || !source.has("mixed-port"))
    }
    rsRequire(next.toString().encodeToByteArray().size <= 96 * 1024)
    return next
}

// The metered switch is exposed only on API 29+ in VPN mode. With routing
// enabled, an absent proxy field then means the mixed port is unavailable.
internal fun JSONObject.showRemoteProxy() = opt("route") == true && has("metered")

// Check the peer's reply in the request coroutine, before lazy rows render.
// A malformed value must not turn into a cast failure on the UI thread.
internal fun RemoteSection.checkSettingsReply(reply: JSONObject) {
    rsRequire(reply.opt("restart") is Boolean)
    rsRequire((reply.opt("version") as? String)?.matches(Regex("[0-9a-f]{64}")) == true)
    val view = reply.optJSONObject("values") ?: rsInvalid()
    if (this == RemoteSection.GEO || this == RemoteSection.RULES)
        rsRequire(((view.opt("profile") as? String)?.length ?: 0) in 1..128)
    if (this == RemoteSection.ACCESS) {
        val rows = view.optJSONArray("apps") ?: rsInvalid()
        val total = view.opt("total") as? Int ?: rsInvalid()
        rsRequire(rows.length() <= REMOTE_APP_PAGE && rows.length() <= total)
        val packages = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: rsInvalid()
            val name = row.opt("package") as? String ?: rsInvalid()
            rsRequire(name.length in 1..255 && packages.add(name) &&
                ((row.opt("label") as? String)?.length ?: 0) in 1..255 &&
                row.opt("ALLOW") is Boolean && row.opt("DENY") is Boolean)
        }
    }
    for (field in fields()) {
        val raw = view.opt(field.key)
        if (raw == null) {
            rsRequire(isOverride || this == RemoteSection.NETWORK || this == RemoteSection.LOOK)
            continue
        }
        if (raw === JSONObject.NULL && (isOverride || this == RemoteSection.GEO)) continue
        when (field.kind) {
            RemoteKind.APP, RemoteKind.RULES -> rsRequire(raw is Int && raw >= 0)
            RemoteKind.LIST, RemoteKind.MAP, RemoteKind.WIFI -> rsRequire(raw is Boolean)
            RemoteKind.GEO -> {
                val meta = raw as? JSONObject ?: rsInvalid()
                rsRequire(!meta.has("cached") || meta.opt("cached") is Boolean)
                rsRequire(!meta.has("global") || meta.opt("global") is Boolean)
                for (key in listOf("size", "time")) {
                    val number = meta.opt(key)
                    rsRequire(number is Int && number >= 0 || number is Long && number >= 0L)
                }
            }
            else -> field.parseRemote(raw)
        }
    }
}
