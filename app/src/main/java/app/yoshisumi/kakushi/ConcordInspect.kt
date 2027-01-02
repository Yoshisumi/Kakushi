package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val PAGE_SIZE = 256
private const val PAGE_BUDGET = 85_000
private const val BATCH = 8
private const val MASK = "[…]"

private fun JSONObject.string(key: String) = opt(key) as? String ?: ""
private fun JSONArray.objects() = (0 until length()).asSequence().map { getJSONObject(it) }
private fun failure(code: String) = JSONObject().put("error", code)

private fun <T> membershipStamp(items: List<T>, name: (T) -> String, type: (T) -> String): String {
    val hash = MessageDigest.getInstance("SHA-256")
    fun field(value: String) {
        val bytes = value.encodeToByteArray()
        for (shift in 24 downTo 0 step 8) hash.update((bytes.size ushr shift).toByte())
        hash.update(bytes)
    }
    items.forEach { field(name(it)); field(type(it)) }
    return hash.digest().toHexString()
}

private fun display(value: String): String {
    if ("://" in value || value.any { it in "@?#\r\n" }) return MASK
    if (value.length <= 512) return value
    return value.take(if (value[511].isHighSurrogate()) 511 else 512) + "…"
}

// Count the serialized rows, including Android's escaping, before crossing Binder.
private inline fun page(total: Int, offset: Int, row: (Int) -> JSONObject): JSONObject {
    val rows = JSONArray()
    var remaining = PAGE_BUDGET
    for (i in offset until minOf(total, offset + PAGE_SIZE)) {
        val entry = row(i)
        val size = entry.toString().toByteArray().size + 1
        if (size > PAGE_BUDGET) return failure("large")
        if (size > remaining) break
        rows.put(entry)
        remaining -= size
    }
    return JSONObject().put("rows", rows).put("total", total).put("next", offset + rows.length())
}

internal class ConcordInspect(private val rpc: ConcordRpc, kernel: Kernel = Kernel.CONCORD) {
    // Set once during session preparation, before inspection is available.
    var builtinGlobal = false
    private val started = System.nanoTime()
    private val updating = AtomicBoolean()
    private val logs = ConcordInspectLogs(kernel)
    private val membership = ConcordInspectCache<Members>(12)
    private val ruleTable = ConcordInspectCache<Rules>(30)
    private val orders = ConnectionOrders()
    private val revision = AtomicLong()

    fun event(method: String, params: JSONObject) {
        if (method == "log.watch") logs.add(params)
    }

    fun query(operation: String, args: JSONObject): JSONObject {
        val offset = args.opt("offset") ?: 0
        if (offset !is Number || offset.toDouble() != offset.toInt().toDouble() ||
            offset.toInt() !in 0..(1 shl 30)) return failure("offset")
        val from = offset.toInt()
        val q = args.string("q").trim()
        val name = args.string("name")
        val kind = args.string("kind")
        return try {
            when (operation) {
                "inspectOverview" -> overview(args.optBoolean("summary"))
                "inspectGroups" -> {
                    if (from == 0) membership.clear()
                    groups(from)
                }
                "inspectNodes", "inspectDelay" -> {
                    if (kind != "Proxy" && kind != "Group") return failure("kind")
                    val probe = operation == "inspectDelay"
                    val settings = if (probe) ProbeSettings.parse(args) ?: return failure("probe") else null
                    val version = revision.get()
                    if (probe && updating.get()) return failure("busy")
                    val members = members(kind, name, args.optBoolean("refresh") || (!probe && from == 0))
                    val nodes = members.nodes ?: return failure(if (kind == "Group") "group" else "provider")
                    if (settings != null) delay(members, args.optJSONArray("nodes"), version, settings)
                    else nodesPage(nodes, from).also { page ->
                        if (!page.has("error") && (from > 0 || page.getInt("next") < nodes.size))
                            page.put("membership", members.stamp)
                    }
                }
                "inspectProviders" -> providers(from)
                "inspectUpdate" -> update(kind, name)
                "inspectRules" -> rules(from, q, args.optBoolean("refresh"))
                "inspectConnections" -> connections(from, q, args.string("sort") == "traffic", args)
                "inspectClose", "inspectCloseAll" -> {
                    val params = JSONObject()
                    if (operation == "inspectCloseAll") params.put("all", true)
                    else {
                        val id = args.string("id").toLongOrNull() ?: return failure("id")
                        if (id < 0) return failure("id")
                        params.put("ids", JSONArray().put(id))
                    }
                    rpc.call("connection.close", params)
                    JSONObject()
                }
                "inspectLogs" -> logs.snapshot()
                else -> failure("request")
            }
        } catch (_: Exception) {
            failure(when (operation) {
                "inspectClose", "inspectCloseAll" -> "close"
                "inspectUpdate" -> "update"
                else -> "request"
            })
        }
    }

    private fun snapshot(method: String) = rpc.call(method).getJSONObject("snapshot")

    private fun overview(summary: Boolean): JSONObject {
        val stats = if (summary) {
            rpc.call("core.stats", JSONObject().put("view", "dashboard"), timeoutMs = OVERVIEW_INTERVAL_MS)
        } else rpc.call("core.stats", JSONObject().put("view", "detail"))
        val open = (if (summary) stats.opt("openConnections") else stats.optJSONObject("connections")?.opt("open")) as? Number
        val result = JSONObject().put("uptime", (System.nanoTime() - started) / 1_000_000)
        stats.optLong("rss").takeIf { it > 0 }?.let { result.put("rss", it) }
        if (open != null) result.put("connections", open)
        // Never materialize the connection table, rules or providers for a
        // home widget, even when an optional runtime statistic is missing.
        if (summary) return result
        val traffic = snapshot("traffic.watch")
        val rules = stats.optJSONObject("rules")?.opt("mainCount") as? Number
        return result.put("up", traffic.getLong("totalUp")).put("down", traffic.getLong("totalDown"))
            .put("connections", open ?: snapshot("connection.watch").getJSONArray("connections").length())
            .put("rules", rules ?: loadRules().rows.size)
            .put("providers", sources().count())
    }

    private fun visible(group: JSONObject) =
        !group.optBoolean("hidden") || (builtinGlobal && group.string("name") == "GLOBAL")

    private fun groups(offset: Int): JSONObject {
        val snapshot = rpc.call("proxy.groups")
        val remaining = snapshot.getJSONArray("groups").objects().filter(::visible)
            .associateByTo(linkedMapOf<String, JSONObject>()) { it.getString("name") }
        // The RPC puts the built-in GLOBAL first in order. A declared GLOBAL
        // follows the profile like any other group, including its hidden flag.
        val global = if (builtinGlobal) remaining.remove("GLOBAL") else null
        val order = snapshot.optJSONArray("order")
        val groups = buildList<JSONObject> {
            if (order != null) for (i in 0 until order.length()) {
                remaining.remove(order.getString(i))?.let { add(it) }
            }
            addAll(remaining.values)
            if (global != null) add(global)
        }
        return page(groups.size, offset) {
            val g = groups[it]
            val type = g.getString("type")
            JSONObject().put("name", g.getString("name")).put("type", type)
                .put("now", g.string("now")).put("selectable", type == "Selector")
        }.also { page ->
            // Provider shadowing can change the visible order without changing its size.
            // Selection changes alone must not invalidate a walk.
            if (!page.has("error") && (offset > 0 || page.getInt("next") < groups.size))
                page.put("membership", membershipStamp(groups, { it.getString("name") }, { it.getString("type") }))
        }
    }

    private data class Node(val name: String, val type: String)

    private data class Route(val epoch: Long, val version: Long)

    private class Members(val kind: String, val name: String, val route: Route, val nodes: List<Node>?) {
        val names by lazy { nodes.orEmpty().mapTo(hashSetOf()) { it.name } }
        // Hash once per multipage snapshot. A cache miss in another window
        // must be harmless if the actual ordered membership stayed the same.
        val stamp by lazy { membershipStamp(nodes.orEmpty(), Node::name, Node::type) }

        fun fits() = nodes != null && nodes.size <= 20_000 &&
            name.length + nodes.sumOf { it.name.length.toLong() + it.type.length } <= 1_000_000L
    }

    private fun members(kind: String, name: String, refresh: Boolean): Members {
        // Provider swaps advance the route stamp, including automatic reloads outside inspectUpdate.
        val route by lazy(LazyThreadSafetyMode.NONE) {
            val stamp = snapshot("route.watch")
            Route(stamp.getLong("epoch"), stamp.getLong("version"))
        }
        return membership.read(
            reuse = { !refresh && it.kind == kind && it.name == name && it.route == route },
            retain = Members::fits,
        ) { Members(kind, name, route, fetchMembers(kind, name)) }
    }

    private fun fetchMembers(kind: String, name: String): List<Node>? {
        if (name.isEmpty()) return null
        val proxies = rpc.call("proxy.groups")
        val nodes = proxies.getJSONArray("nodes").objects()
        if (kind == "Proxy") {
            val members = nodes.filter { it.string("provider") == name }
                .map { Node(it.getString("name"), it.getString("type")) }.toList()
            if (members.isEmpty() && sources().none { it.string("name") == name && it.string("type") == "proxy" })
                return null
            return members
        }
        val groups = proxies.getJSONArray("groups").objects()
        val group = groups.firstOrNull { it.string("name") == name && visible(it) } ?: return null
        val all = group.optJSONArray("all") ?: return emptyList()
        val types = (nodes + groups).associate { it.getString("name") to it.getString("type") }
        return List(all.length()) {
            val member = all.getString(it)
            Node(member, types[member].orEmpty())
        }
    }

    private fun nodesPage(nodes: List<Node>, offset: Int): JSONObject {
        val names = nodes.subList(minOf(offset, nodes.size), minOf(nodes.size, offset + PAGE_SIZE)).map { it.name }
        val states = if (names.isEmpty()) emptyMap() else {
            rpc.call("proxy.states", JSONObject().put("names", JSONArray(names)))
                .getJSONArray("proxies").objects().associateBy { it.getString("name") }
        }
        return page(nodes.size, offset) {
            val node = nodes[it]
            val row = JSONObject().put("name", node.name).put("type", node.type)
            val history = states[node.name]?.optJSONArray("history")
            if (history != null && history.length() > 0) {
                row.put("ms", history.getJSONObject(history.length() - 1).getInt("delay").coerceAtLeast(0))
            }
            row
        }
    }

    private fun delay(members: Members, requested: JSONArray?, version: Long, settings: ProbeSettings): JSONObject {
        if (requested == null || requested.length() !in 1..BATCH) return failure("batch")
        val names = List(requested.length()) { requested.opt(it) as? String ?: return failure("node") }
        if (names.distinct().size != names.size || !members.names.containsAll(names))
            return failure("node")
        if (updating.get() || revision.get() != version) return failure("busy")
        val budget = settings.timeoutMs + 500L
        val jobs = names.map { name ->
            Callable {
                if (updating.get() || revision.get() != version) return@Callable 0
                val params = JSONObject().put("proxy", name).put("timeout", settings.timeoutMs)
                    .put("url", settings.url)
                rpc.call("delay.test", params, budget).getInt("value").coerceAtLeast(0)
            }
        }
        val results = probes.invokeAll(jobs, budget, TimeUnit.MILLISECONDS)
        return JSONObject().put("delays", JSONArray(results.map { runCatching { it.get() }.getOrDefault(0) }))
    }

    private fun sources() = rpc.call("provider.list").getJSONArray("providers").objects()
        .filter { it.string("vehicleType") != "Compatible" }

    private fun JSONObject.updatable() = string("vehicleType") in listOf("HTTP", "File")

    private fun providers(offset: Int): JSONObject {
        val sources = sources().sortedWith(compareBy({ it.string("type") }, { it.string("name") })).toList()
        val rules = sources.filter { it.string("type") == "rule" }.mapTo(hashSetOf()) { it.string("name") }
        return page(sources.size, offset) {
            val source = sources[it]
            val name = source.getString("name")
            val rule = source.getString("type") == "rule"
            val row = JSONObject().put("name", name).put("kind", if (rule) "Rule" else "Proxy")
                .put("vehicle", source.getString("vehicleType")).put("count", source.getLong("count"))
                .put("update", source.updatable() && (rule || name !in rules))
            if (rule) row.put("behavior", when (source.string("behavior")) {
                "ipcidr" -> "IPCIDR"
                "domain" -> "Domain"
                "classical" -> "Classical"
                else -> "Unknown"
            })
            if (!source.isNull("updatedAt")) row.put("updated", source.getLong("updatedAt"))
            row
        }
    }

    private fun update(kind: String, name: String): JSONObject {
        if (kind !in listOf("Proxy", "Rule") || name.isEmpty()) return failure("provider")
        if (!updating.compareAndSet(false, true)) return failure("busy")
        try {
            // Both name-only RPCs resolve a shared name to the rule provider first.
            val params = JSONObject().put("name", name)
            val provider = rpc.call("provider.get", params)
            if (provider.string("type") != kind.lowercase() || !provider.updatable()) return failure("provider")
            rpc.call("provider.update", params, 60_000L)
            return JSONObject()
        } finally {
            revision.incrementAndGet()
            membership.clear()
            ruleTable.clear()
            updating.set(false)
        }
    }

    private class Rule(source: JSONObject) {
        val type = source.getString("type")
        val payload = when (type) {
            "InUser", "AND", "OR", "NOT", "SubRules" -> MASK
            else -> display(source.string("payload"))
        }
        val adapter = display(source.string("target"))

        fun matches(query: SearchTerms) = query.matches(type, payload, adapter)

        fun row(index: Int) = JSONObject().put("number", index + 1).put("type", type)
            .put("payload", payload).put("adapter", adapter)
    }

    private class Rules(val rows: List<Rule>, val cacheable: Boolean)

    private fun loadRules(refresh: Boolean = false): Rules =
        ruleTable.read(reuse = { !refresh }, retain = { it.cacheable }) {
            val raw = rpc.call("rule.list").getJSONArray("rules")
            val view = object : AbstractList<Rule>() {
                override val size = raw.length()
                override fun get(index: Int) = Rule(raw.getJSONObject(index))
            }
            // Oversize results stay request-local. Only sanitized fields enter the cache.
            if (view.size > 50_000) return@read Rules(view, false)
            val rows = ArrayList<Rule>(view.size)
            var chars = 0L
            for (rule in view) {
                chars += rule.type.length.toLong() + rule.payload.length + rule.adapter.length
                if (chars > 2_000_000L) return@read Rules(view, false)
                rows.add(rule)
            }
            Rules(rows, true)
        }

    private fun rules(offset: Int, q: String, refresh: Boolean): JSONObject {
        val rows = loadRules(refresh).rows
        if (q.isEmpty()) return page(rows.size, offset) { rows[it].row(it) }
        val indices = IntArray(PAGE_SIZE)
        val terms = SearchTerms(q)
        var total = 0
        for (i in rows.indices) {
            if (!rows[i].matches(terms)) continue
            if (total in offset until offset + PAGE_SIZE) indices[total - offset] = i
            total++
        }
        return page(total, offset) {
            val index = indices[it - offset]
            rows[index].row(index)
        }
    }

    private fun JSONObject.target(): String {
        val host = string("host").ifEmpty { string("destinationIp") }
        val address = if (':' in host) "[$host]" else host
        return display("$address:${getInt("destinationPort")}")
    }

    private fun JSONObject.chain(): String {
        val chains = optJSONArray("chains") ?: return ""
        return display((0 until chains.length()).joinToString(" ← ") { chains.getString(it) })
    }

    private fun JSONObject.matchesConnection(terms: SearchTerms) =
        terms.matches(target(), display(string("process")), string("network"), display(string("rule")), chain())

    private class Connection(val raw: JSONObject) {
        val start = raw.getLong("start")
        val id = raw.getLong("id").toString()
        val up = raw.optLong("upload")
        val down = raw.optLong("download")
        // Two nonnegative Long counters fit exactly in a ULong.
        val total = up.coerceAtLeast(0).toULong() + down.coerceAtLeast(0).toULong()
    }

    private fun connections(offset: Int, q: String, byTraffic: Boolean, args: JSONObject): JSONObject {
        if (offset > 0 && args.has("snapshot") && !args.optBoolean("refresh")) {
            val token = args.string("snapshot")
            val ids = orders.read(token, q, byTraffic) ?: return failure("snapshot")
            val before = args.optInt("before", ids.size)
            if (before <= offset || before > ids.size) return failure("snapshot")
            val live = snapshot("connection.watch").getJSONArray("connections").objects()
                .associateBy { it.getLong("id") }
            // The cursor counts original slots; display ranks count only survivors.
            val positions = IntArray(PAGE_SIZE)
            var prior = -1
            var available = 0
            var from = 0
            var total = 0
            for (i in ids.indices) {
                if (ids[i] !in live) continue
                if (i < offset) {
                    prior = i
                    from++
                } else if (i < before && available < PAGE_SIZE) positions[available++] = i
                total++
            }
            val result = page(from + available, from) {
                Connection(live.getValue(ids[positions[it - from]])).row()
            }
            if (result.has("error")) return result
            val count = result.optInt("next") - from
            if (count > 0) result.put("cursor", positions[count - 1] + 1)
            return result.put("total", total).put("from", from).put("prior", prior).put("snapshot", token)
        }
        val raw = snapshot("connection.watch").getJSONArray("connections")
        val terms = SearchTerms(q)
        val rows = raw.objects().filter { terms.isEmpty || it.matchesConnection(terms) }
            .map(::Connection).toMutableList()
        rows.sortWith { a, b ->
            when {
                byTraffic && a.total != b.total -> b.total.compareTo(a.total)
                a.start != b.start -> b.start.compareTo(a.start)
                else -> a.id.compareTo(b.id)
            }
        }
        val from = if (args.optBoolean("refresh")) 0 else offset
        val result = page(rows.size, from) { rows[it].row() }
        if (from == 0 && !result.has("error") && result.getInt("next") < rows.size &&
            rows.size <= ConnectionOrders.LIMIT) {
            result.put("snapshot", orders.save(q, byTraffic, LongArray(rows.size) { rows[it].raw.getLong("id") }))
        }
        return result
    }

    private fun Connection.row() = JSONObject().put("id", id).put("start", start)
        .put("target", raw.target()).put("network", raw.string("network"))
        .put("process", display(raw.string("process"))).put("rule", display(raw.string("rule")))
        .put("chain", raw.chain()).put("up", up).put("down", down)

    private companion object {
        val probes = ThreadPoolExecutor(BATCH, BATCH, 30L, TimeUnit.SECONDS, LinkedBlockingQueue())
            .apply { allowCoreThreadTimeOut(true) }
    }
}
