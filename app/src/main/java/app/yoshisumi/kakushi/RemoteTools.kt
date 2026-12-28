package app.yoshisumi.kakushi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.GregorianCalendar

private val referencePattern = Regex("[0-9a-f]{64}")
private val snapshotPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val rankGroups = setOf("app", "domain", "node")

internal fun validToolSnapshot(value: String) = value.matches(snapshotPattern)

// Separate the wire vocabulary from the service's inspection vocabulary. In
// particular, a peer never supplies provider/node names, probe URLs or paths.
internal fun validToolRequest(op: String, a: JSONObject): Boolean {
    fun ref(key: String) = (a.opt(key) as? String)?.matches(referencePattern) == true
    fun index(key: String) = (a.opt(key) as? Int)?.let { it in 0..1_000_000_000 } == true
    fun fields(vararg keys: String) = a.length() == keys.size && keys.all(a::has)
    val offset = a.opt("offset") as? Int
    fun query() = (a.opt("q") as? String)?.let {
        it.length <= 180 && it.none(Char::isISOControl) && it.encodeToByteArray().decodeToString() == it
    } == true
    fun owner() = index("source") && ref("owner") && a.opt("kind") in setOf("Group", "Proxy")
    fun confirmed() = a.opt("confirm") == true
    return when (op) {
        "tools.overview", "tools.logs", "tools.geo", "tools.dns" -> fields()
        "tools.lookup" -> fields("view", "name", "type") && ref("view") &&
            a.opt("type") in setOf("A", "AAAA", "CNAME") && (a.opt("name") as? String)?.let {
                it.length in 1..253 && dnsToolsName(it) == it
            } == true
        "tools.clearDns", "tools.flushFakeIp" -> fields("view", "confirm") && confirmed() && ref("view")
        "tools.groups", "tools.providers" -> fields("offset") && index("offset")
        "tools.rules" -> fields("offset", "q") && index("offset") && query()
        "tools.connections" -> offset != null && offset in 0 until ConnectionOrders.LIMIT &&
            (fields("offset", "q", "traffic", "snapshot") ||
                fields("offset", "q", "traffic", "snapshot", "before") && offset > 0 &&
                (a.opt("before") as? Int)?.let { it > offset && it <= ConnectionOrders.LIMIT } == true) &&
            query() && a.opt("traffic") is Boolean && (a.opt("snapshot") as? String)?.let {
                if (offset == 0) it.isEmpty() else validToolSnapshot(it)
            } == true
        "tools.close" -> fields("view", "target", "id", "confirm") && confirmed() &&
            ref("view") && ref("target") && (a.opt("id") as? String)?.let {
                it.length in 1..19 && it.toLongOrNull()?.let { n -> n >= 0 && n.toString() == it } == true
            } == true
        "tools.closeAll" -> fields("view", "confirm") && confirmed() && ref("view")
        "tools.update" -> fields("view", "source", "owner", "confirm") && confirmed() &&
            ref("view") && index("source") && ref("owner")
        "tools.nodes" -> fields("offset", "source", "owner", "kind") && index("offset") && owner()
        "tools.delay" -> fields("offset", "source", "owner", "kind", "targets") &&
            index("offset") && owner() && a.optJSONArray("targets")?.let { ids ->
                ids.length() in 1..8 && (0 until ids.length()).all {
                    (ids.opt(it) as? String)?.matches(referencePattern) == true
                } && (0 until ids.length()).map { ids.getString(it) }.distinct().size == ids.length()
            } == true
        "tools.ranking" -> fields("group", "offset", "generation") && index("offset") &&
            a.opt("group") in rankGroups && (a.opt("generation") as? String)?.let {
                if (offset == 0) it.isEmpty() else it.length in 1..19 &&
                    it.toLongOrNull()?.let { n -> n > 0 && n.toString() == it } == true
            } == true
        "tools.rankRecord" -> fields("view", "enabled", "confirm") && ref("view") &&
            confirmed() && a.opt("enabled") is Boolean
        "tools.history" -> fields("period", "offset") && (offset ?: -1) in 0..3650 &&
            a.opt("period") in setOf("DAY", "WEEK", "MONTH")
        "tools.historyClear" -> fields("view", "confirm") && ref("view") && confirmed()
        "tools.historyRecord", "tools.historyChart" -> fields("view", "enabled", "confirm") &&
            ref("view") && a.opt("enabled") is Boolean && confirmed()
        else -> false
    }
}

private fun JSONObject.numbers(vararg fields: String) = JSONObject().also { out ->
    fields.forEach { field -> (opt(field) as? Number)?.let { out.put(field, it) } }
}

private fun JSONObject.labels(raw: JSONObject, vararg fields: String, group: Boolean = false) = apply {
    fields.forEach { key ->
        (raw.opt(key) as? String)?.takeIf(String::isNotBlank)?.let {
            put(key, controlName(it, group && key == "name"))
        }
    }
}

private fun JSONObject.ownerLabels(group: Boolean) = numbers("count", "updated")
    .labels(this, "name", "type", "now", "vehicle", "behavior", group = group)

private fun JSONObject.page(transform: (JSONObject) -> JSONObject): JSONObject {
    val rows = JSONArray()
    inspectRows().forEach { rows.put(transform(it)) }
    return numbers("total", "next").put("rows", rows)
}

private fun ownerRef(view: String, row: JSONObject) = controlRef("tools.owner", view,
    row.optString("kind", "Group"), row.getString("name"), row.optString("type"))

// Scope the core's ordered membership digest to this process, session and owner.
// A single page has no core stamp, so bind probes to its ordered members too.
internal fun toolMembership(scope: String, raw: JSONObject): String {
    val stamp = raw.opt("membership") as? String
    if (stamp != null) {
        controlCheck(stamp.matches(referencePattern))
        return controlRef("tools.members", scope, stamp)
    }
    val rows = raw.inspectRows()
    controlCheck(raw.getInt("total") == rows.size && raw.getInt("next") == rows.size)
    return controlRef("tools.members", scope, *rows.map {
        controlRef(it.getString("name"), it.getString("type"))
    }.toTypedArray())
}

private fun nodeRef(membership: String, row: JSONObject) =
    controlRef("tools.node", membership, row.getString("name"), row.getString("type"))

internal data class ProbeBatch(val offset: Int, val targets: List<String>)

internal fun SearchTerms.matchesToolRow(row: JSONObject, numberedGroup: ((Int) -> String)? = null): Boolean {
    if (isEmpty) return true
    val name = row.optString("name")
    val kind = row.optString("kind")
    val title = if (kind == "Group" && numberedGroup != null)
        groupDisplayName(name, row.getInt("position"), numberedGroup) else name
    return matches(title, row.optString("type"), kind, row.optString("vehicle"),
        row.optString("behavior"), row.optString("now"))
}

internal data class ToolBatchFeedback(
    val planned: Int = 0, val completed: Int = 0, val cancelled: Boolean = false,
) {
    // Cancellation stops the current phase. Only its own readback keeps the receipts.
    fun forRead(afterWrite: Boolean) = if (afterWrite) copy(cancelled = false) else ToolBatchFeedback()
}

internal fun toolProbes(rows: List<JSONObject>): List<ProbeBatch> =
    rows.distinctBy { it.getString("ref") }.groupBy { it.getInt("pageOffset") }
        .flatMap { (offset, page) ->
            page.map { it.getString("ref") }.chunked(8).map { ProbeBatch(offset, it) }
        }

private const val TOOL_ROWS = 20_000
private const val TOOL_PAGES = 256
private const val TOOL_BYTES = 6 * 1024 * 1024

// Walk the remote wire pages, never a single oversized management frame. Keep
// the original page boundary for delay commands and the absolute source index.
internal suspend fun toolTable(
    op: String, start: Int, first: JSONObject,
    proceed: (Int, Int) -> Boolean,
    fetch: suspend (Int, String) -> JSONObject,
): JSONObject {
    val ranking = op == "tools.ranking"
    val providers = op == "tools.providers"
    val nodes = op == "tools.nodes"
    val view = first.opt("view") as? String ?: throw DeviceControlFailure("failed")
    val total = first.opt("total") as? Int ?: throw DeviceControlFailure("failed")
    val generation = first.opt("generation") as? String ?: ""
    val membership = first.opt("membership")
    controlCheck(view.matches(referencePattern) && total in 0..1_000_000_000 && start in 0..total)
    if (ranking) {
        controlCheck(first.opt("enabled") is Boolean && (first.optBoolean("enabled") || total == 0))
        if (total > 0) controlCheck(generation.toLongOrNull()?.let { it > 0 && it.toString() == generation } == true)
    } else if (!providers && membership != null) {
        controlCheck(membership is String && membership.matches(referencePattern))
    }
    val rows = JSONArray()
    val owners = hashSetOf<String>()
    var bytes = 0
    var pages = 0
    var firstEnd = 0
    fun result(single: Boolean): JSONObject {
        val out = JSONObject().put("view", view).put("total", total)
        if (ranking) out.put("enabled", first.getBoolean("enabled")).put("generation", generation)
        if (single) {
            out.put("next", firstEnd).put("rows", JSONArray(List(firstEnd - start) { rows.getJSONObject(it) }))
        } else out.put("rows", rows)
        return out
    }
    suspend fun walk(verify: Boolean): Boolean {
        var offset = start
        do {
            currentCoroutineContext().ensureActive()
            val initial = !verify && offset == start
            if (++pages > TOOL_PAGES) return false
            val doubleCheck = providers && firstEnd in 1 until total
            if (!initial && !proceed(if (verify) total + offset else offset,
                    if (doubleCheck) total * 2 else total)) return false
            val page = if (initial) first else fetch(offset, generation)
            currentCoroutineContext().ensureActive()
            controlCheck(page.opt("view") == view && page.opt("total") == total)
            if (ranking) controlCheck(page.opt("enabled") == first.opt("enabled") &&
                page.opt("generation") == first.opt("generation"))
            else if (!providers) controlCheck(page.opt("membership") == membership)
            val data = page.optJSONArray("rows") ?: throw DeviceControlFailure("failed")
            val next = page.opt("next") as? Int ?: throw DeviceControlFailure("failed")
            controlCheck(data.length() <= 256 && next in offset..total &&
                next - offset == data.length() && (next > offset || total == 0))
            if (initial) firstEnd = next
            bytes += page.toString().encodeToByteArray().size
            if (!initial && bytes > TOOL_BYTES) return false
            for (i in 0 until data.length()) {
                val raw = data.optJSONObject(i) ?: throw DeviceControlFailure("failed")
                val position = offset + i
                if (verify) {
                    val saved = rows.getJSONObject(position)
                    controlCheck(saved.opt("owner") == raw.opt("owner") && saved.opt("update") == raw.opt("update") &&
                        saved.opt("kind") == raw.opt("kind"))
                    continue
                }
                val row = when {
                    ranking -> {
                        controlCheck(raw.opt("rank") == position + 1)
                        raw.numbers("up", "down", "rank", "share").labels(raw, "name")
                    }
                    nodes -> {
                        val ref = raw.opt("ref") as? String ?: throw DeviceControlFailure("failed")
                        controlCheck(ref.matches(referencePattern))
                        raw.numbers("ms").labels(raw, "name", "type").put("ref", ref).put("pageOffset", offset)
                    }
                    else -> {
                        val owner = raw.opt("owner") as? String ?: throw DeviceControlFailure("failed")
                        controlCheck(owner.matches(referencePattern) && owners.add(owner))
                        controlCheck(raw.opt("update") is Boolean && if (providers)
                            raw.opt("kind") in setOf("Rule", "Proxy") else raw.opt("kind") == "Group")
                        raw.ownerLabels(group = op == "tools.groups")
                            .put("owner", owner).put("kind", raw.getString("kind"))
                            .put("update", providers && raw.getBoolean("update")).put("position", position)
                    }
                }
                rows.put(row)
            }
            if (initial && (start > 0 || total > TOOL_ROWS ||
                    next < total && !providers && !ranking && membership == null)) return false
            offset = next
        } while (offset < total)
        return true
    }
    if (!walk(false)) return result(true)
    // Providers are sorted by kind and name but have no core membership stamp.
    // Recheck the complete ordered identity and update eligibility before use.
    if (providers && firstEnd < total && !walk(true)) return result(true)
    return result(false)
}

private val ipv6Target = Regex("""\[[0-9a-fA-F:.]+]:\d+""")

internal fun remoteConnectionQuery(args: JSONObject): JSONObject {
    val params = JSONObject().put("offset", args.getInt("offset")).put("q", args.getString("q"))
        .put("sort", if (args.getBoolean("traffic")) "traffic" else "recent")
    args.getString("snapshot").takeIf { it.isNotEmpty() }?.let { params.put("snapshot", it) }
    if (args.has("before")) params.put("before", args.getInt("before"))
    return params
}

internal fun remoteConnectionPage(view: String, raw: JSONObject) =
    raw.page { remoteConnection(view, it) }.put("snapshot", raw.optString("snapshot"))
        .put("cursor", raw.optInt("cursor", raw.optInt("next")))
        .put("prior", raw.optInt("prior", -1))

internal fun remoteConnection(view: String, row: JSONObject): JSONObject {
    val id = row.getString("id")
    val target = row.optString("target")
    val port = target.substringAfterLast(':', "").toIntOrNull()
    val host = controlLabel(target.substringBeforeLast(':', "").removeSurrounding("[", "]")
        .replace(':', '-'))
    val display = if (host == "[…]" || port == null || port !in 0..65535 ||
        target.count { it == ':' } > 1 && !target.matches(ipv6Target)) "[…]" else target
    return row.numbers("start", "up", "down").labels(row, "network", "process", "rule", "chain")
        .put("target", display).put("id", id).put("ref", controlRef("tools.connection", view, id))
}

// A response may include unrelated records, TXT secrets or verbose diagnostics.
// Only addresses and aliases from the answer section belong in this view.
internal fun remoteDnsAnswers(reply: JSONObject): JSONObject {
    val rows = JSONArray()
    val records = reply.getJSONArray("answers")
    val address = Regex("[a-fA-F0-9:.]{2,45}")
    for (i in 0 until minOf(records.length(), 256)) {
        val record = records.getJSONObject(i)
        val value = record.opt("data") as? String ?: continue
        val label = when (record.optInt("rtype")) {
            1, 28 -> value.takeIf(address::matches) ?: continue
            5 -> controlLabel(value)
            else -> continue
        }
        rows.put(record.numbers("rtype", "ttl").labels(record, "name").put("data", label))
    }
    return reply.numbers("rcode").put("rows", rows)
}

internal fun remoteHistoryView(data: UsageHistory) =
    controlRef("tools.history", data.generation.toString(), data.recording.toString(), data.chart.toString())

internal fun remoteHistory(data: UsageHistory, period: UsagePeriod, today: Int, offset: Int): JSONObject {
    val days = period.days(today, offset)
    val rows = JSONArray()
    val bars = data.bars(days)
    bars.forEachIndexed { i, bytes ->
        rows.put(JSONObject().put("day", if (days.size == 1) days.first() else days[i])
            .put("hour", if (days.size == 1) i else -1).put("up", bytes.up).put("down", bytes.down))
    }
    val total = bars.fold(UsageBytes(), UsageBytes::plus)
    return JSONObject().put("view", remoteHistoryView(data)).put("recording", data.recording)
        .put("chart", data.chart).put("rows", rows).put("up", total.up).put("down", total.down)
}

internal fun editRemoteHistory(data: UsageHistory, op: String, args: JSONObject): UsageHistory {
    controlCheck(validToolRequest(op, args), "invalid")
    controlCheck(remoteHistoryView(data) == args.getString("view"))
    return when (op) {
        "tools.historyClear" -> data.copy(hours = emptyMap(), generation = data.generation + 1)
        "tools.historyRecord" -> data.copy(recording = args.getBoolean("enabled"), generation = data.generation + 1)
        "tools.historyChart" -> data.copy(chart = args.getBoolean("enabled"))
        else -> throw DeviceControlFailure("invalid")
    }
}

internal suspend fun KakushiApp.manageTools(op: String, args: JSONObject): JSONObject {
    controlCheck(validToolRequest(op, args), "invalid")
    try {
        return when (op) {
            "tools.geo" -> withContext(Dispatchers.IO) {
                val geo = profileStore().geoResources() ?: throw DeviceControlFailure("local")
                val rows = JSONArray()
                for (name in geoFiles) {
                    val row = JSONObject().put("name", name)
                    geo.installed[name]?.let {
                        row.put("bytes", it.bytes).put("modified", it.modified).put("cached", it.cached || it.global)
                        if (it.global) row.put("global", true)
                    }
                    rows.put(row)
                }
                JSONObject().put("rows", rows)
            }
            "tools.history" -> withContext(Dispatchers.IO) {
                remoteHistory(UsageFile(noBackupFilesDir).read(), UsagePeriod.valueOf(args.getString("period")),
                    GregorianCalendar().usageDay(), args.getInt("offset"))
            }
            "tools.historyRecord", "tools.historyChart", "tools.historyClear" -> withContext(Dispatchers.IO) {
                UsageFile(noBackupFilesDir).update { editRemoteHistory(it, op, args) }
                JSONObject()
            }
            else -> liveTools(op, args)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: DeviceControlFailure) {
        throw e
    } catch (_: Exception) {
        throw DeviceControlFailure("failed")
    }
}

private suspend fun KakushiApp.liveTools(op: String, args: JSONObject): JSONObject {
    val state = proxy.state
    if (!state.running || state.sessionId <= 0) {
        if (op == "tools.overview") return JSONObject().put("running", false)
        throw DeviceControlFailure(if (state.idle) "offline" else "busy")
    }
    val session = state.sessionId
    val view = controlRef("tools", session.toString())
    if (args.has("view")) controlCheck(args.getString("view") == view)
    fun current() = controlCheck(state.running && state.sessionId == session)
    suspend fun inspect(action: String, params: JSONObject = JSONObject()): JSONObject {
        current()
        val result = proxy.inspect(action, params)
        current()
        if (result.has("error")) throw DeviceControlFailure(when (result.optString("error")) {
            "busy", "offline", "timeout" -> result.getString("error")
            "snapshot", "stale", "group", "provider", "node" -> "stale"
            else -> "failed"
        })
        return result
    }
    fun paging() = JSONObject().put("offset", args.getInt("offset"))
    val result = when (op) {
        "tools.overview" -> inspect("inspectOverview").numbers("up", "down", "connections", "rules",
            "providers", "uptime", "rss").put("running", true).put("upRate", state.up).put("downRate", state.down)
        "tools.dns", "tools.lookup", "tools.clearDns", "tools.flushFakeIp" -> {
            val caps = inspect(DNS_CAPABILITIES)
            val out = when (op) {
                "tools.lookup" -> {
                    val query = dnsQueryArgs(args.getString("name"), args.getString("type"), caps)
                        ?: throw DeviceControlFailure("invalid")
                    val reply = inspect(DNS_QUERY, query)
                    withContext(Dispatchers.Default) { remoteDnsAnswers(reply) }
                }
                "tools.clearDns", "tools.flushFakeIp" -> {
                    val cache = op == "tools.clearDns"
                    controlCheck(caps.optBoolean(if (cache) "cache" else "fakeIp"))
                    inspect(if (cache) DNS_CLEAR else DNS_FLUSH)
                    JSONObject()
                }
                else -> JSONObject()
            }
            out.put("cache", caps.optBoolean("cache")).put("fakeIp", caps.optBoolean("fakeIp"))
        }
        "tools.connections" -> {
            val raw = inspect("inspectConnections", remoteConnectionQuery(args))
            withContext(Dispatchers.Default) { remoteConnectionPage(view, raw) }
        }
        "tools.close" -> {
            val id = args.getString("id")
            controlCheck(args.getString("target") == controlRef("tools.connection", view, id))
            inspect("inspectClose", JSONObject().put("id", id))
            JSONObject()
        }
        "tools.closeAll" -> {
            inspect("inspectCloseAll")
            JSONObject()
        }
        "tools.logs" -> {
            val raw = inspect("inspectLogs")
            withContext(Dispatchers.Default) {
                // Reapply the core classifier at the network boundary. Never forward log arguments.
                val safe = ConcordInspectLogs()
                raw.inspectRows().asReversed().forEach(safe::add)
                safe.snapshot()
            }
        }
        "tools.rules" -> {
            val raw = inspect("inspectRules", paging().put("q", args.getString("q"))
                .put("refresh", args.getInt("offset") == 0))
            withContext(Dispatchers.Default) {
                raw.page { it.numbers("number", "hits").labels(it, "type", "payload", "adapter") }
            }
        }
        "tools.providers", "tools.groups" -> {
            val raw = inspect(if (op == "tools.groups") "inspectGroups" else "inspectProviders", paging())
            withContext(Dispatchers.Default) {
                val table = raw.page {
                    it.ownerLabels(group = op == "tools.groups")
                        .put("kind", it.optString("kind", "Group")).put("owner", ownerRef(view, it))
                        .put("update", it.optBoolean("update"))
                }
                if (op == "tools.groups") table.put("membership", toolMembership(view, raw))
                table
            }
        }
        "tools.nodes", "tools.delay", "tools.update" -> {
            val groups = args.optString("kind") == "Group"
            val owner = args.getString("owner")
            val sources = inspect(if (groups) "inspectGroups" else "inspectProviders",
                JSONObject().put("offset", args.getInt("source")))
            val row = withContext(Dispatchers.Default) {
                sources.inspectRows().singleOrNull { ownerRef(view, it) == owner }
            } ?: throw DeviceControlFailure("stale")
            val kind = row.optString("kind", "Group")
            val params = JSONObject().put("kind", kind).put("name", row.getString("name"))
            if (op == "tools.update") {
                controlCheck(row.optBoolean("update"))
                inspect("inspectUpdate", params)
                proxy.reloadGroups()
                JSONObject()
            } else {
                controlCheck(kind == args.getString("kind"))
                val offset = args.getInt("offset")
                val nodes = inspect("inspectNodes", params.put("offset", offset)
                    .put("refresh", offset == 0 || op == "tools.delay"))
                val membership = withContext(Dispatchers.Default) { toolMembership(owner, nodes) }
                if (op == "tools.nodes") withContext(Dispatchers.Default) {
                    nodes.page { it.numbers("ms").labels(it, "name", "type").put("ref", nodeRef(membership, it)) }
                        .put("membership", membership)
                } else {
                    val targets = args.getJSONArray("targets")
                    val names = withContext(Dispatchers.Default) {
                        val members = nodes.inspectRows().associateBy { nodeRef(membership, it) }
                        List(targets.length()) { i ->
                            members[targets.getString(i)]?.getString("name") ?: throw DeviceControlFailure("stale")
                        }
                    }
                    controlCheck(names.sumOf { it.length } <= 12_000, "invalid")
                    val settings = readProbeSettings() ?: throw DeviceControlFailure("local")
                    val reply = inspect("inspectDelay", settings.applyTo(params).put("nodes", JSONArray(names)))
                    val delays = reply.getJSONArray("delays")
                    controlCheck(delays.length() == names.size, "failed")
                    JSONObject().put("delays", JSONArray(names.indices.map { delays.getInt(it) }))
                }
            }
        }
        "tools.ranking", "tools.rankRecord" -> {
            val params = if (op == "tools.ranking") paging().put("group", args.getString("group"))
                .put("action", "query").put("generation", args.getString("generation").toLongOrNull() ?: 0L)
            else JSONObject().put("action", if (args.getBoolean("enabled")) "start" else "stop")
            val raw = inspect(SESSION_USAGE, params)
            withContext(Dispatchers.Default) {
                raw.page { it.numbers("up", "down", "rank", "share").labels(it, "name") }
                    .put("generation", raw.optString("generation")).put("enabled", raw.getBoolean("enabled"))
            }
        }
        else -> throw DeviceControlFailure("invalid")
    }
    current()
    return result.put("view", view)
}
