package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ConcordInspectTest {
    private fun inspect(handler: (String, JSONObject) -> JSONObject) = ConcordInspect(object : ConcordRpc {
        override fun call(method: String, params: JSONObject, timeoutMs: Long) = handler(method, params)
    })

    private fun JSONObject.row(index: Int = 0) = getJSONArray("rows").getJSONObject(index)

    @Test fun groupsResolveMembersByNameAndValidateWholeDelayBatch() {
        val inspect = inspect { method, args ->
            when (method) {
                "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":1}}""")
                "proxy.groups" -> JSONObject("""{
                    "groups":[
                      {"name":"pick","type":"Selector","now":"b","all":["b","a","nested"],"testUrl":"private"},
                      {"name":"nested","type":"Fallback","hidden":true,"all":["a"]}],
                    "nodes":[{"name":"a","type":"Http","provider":"sub"},{"name":"b","type":"Direct"}]
                }""")
                "proxy.states" -> JSONObject("""{"proxies":[
                    {"name":"a","history":[{"delay":55},{"delay":20}],"extra":["private"]},
                    {"name":"b","history":[]}
                ]}""")
                "delay.test" -> {
                    assertEquals(5000, args.getInt("timeout"))
                    JSONObject().put("value", if (args.getString("proxy") == "b") -2 else 33)
                }
                else -> error(method)
            }
        }
        val groups = inspect.query("inspectGroups", JSONObject())
        assertEquals(1, groups.getInt("total"))
        assertTrue(groups.row().getBoolean("selectable"))
        assertFalse(groups.toString().contains("private"))
        val args = JSONObject().put("name", "pick").put("kind", "Group")
        val page = inspect.query("inspectNodes", args)
        assertEquals("b", page.row().getString("name"))
        assertFalse(page.row().has("ms"))
        assertEquals(20, page.row(1).getInt("ms"))
        assertEquals("Fallback", page.row(2).getString("type"))
        assertFalse(page.toString().contains("private"))
        fun test(vararg names: String) = inspect.query("inspectDelay", args.put("nodes", JSONArray(names.toList())))
        assertEquals("batch", test().getString("error"))
        assertEquals("batch", test(*Array(9) { "a" }).getString("error"))
        assertEquals("node", test("a", "a").getString("error"))
        assertEquals("node", test("a", "unknown").getString("error"))
        assertEquals("[33,0]", test("a", "b").getJSONArray("delays").toString())
        assertEquals("group", inspect.query("inspectNodes", args.put("name", "nested")).getString("error"))
        args.put("kind", "Proxy").put("name", "sub")
        assertEquals(1, inspect.query("inspectNodes", args).getInt("total"))
        assertEquals("node", test("b").getString("error"))
    }

    @Test fun pagingAndBatchesShareOneMembershipUntilReloadOrRouteChange() {
        var reads = 0
        var version = 1
        var current = List(300) { "n$it" }
        val probes = AtomicInteger()
        val inspect = inspect { method, _ ->
            when (method) {
                "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":$version}}""")
                "proxy.groups" -> {
                    reads++
                    val group = JSONObject().put("name", "g").put("type", "Selector").put("all", JSONArray(current))
                    JSONObject().put("groups", JSONArray().put(group)).put("nodes", JSONArray())
                }
                "proxy.states" -> JSONObject().put("proxies", JSONArray())
                "delay.test" -> { probes.incrementAndGet(); JSONObject().put("value", 10) }
                "provider.get" -> JSONObject("""{"type":"proxy","vehicleType":"File"}""")
                "provider.update" -> { current = listOf("new"); JSONObject() }
                else -> error(method)
            }
        }
        fun args() = JSONObject().put("kind", "Group").put("name", "g")
        fun probe(vararg names: String) =
            inspect.query("inspectDelay", args().put("nodes", JSONArray(names.toList())))
        val firstPage = inspect.query("inspectNodes", args())
        val lastPage = inspect.query("inspectNodes", args().put("offset", 256))
        assertEquals(256, firstPage.getInt("next"))
        assertEquals(300, lastPage.getInt("next"))
        assertEquals(firstPage.getString("membership"), lastPage.getString("membership"))
        repeat(3) { batch ->
            assertEquals(8, probe(*Array(8) { "n${batch * 8 + it}" }).getJSONArray("delays").length())
        }
        assertEquals(1, reads)
        assertEquals(24, probes.get())
        assertEquals("node", probe("n0", "unknown").getString("error"))
        current = listOf("n1")
        version++
        assertEquals("node", probe("n0").getString("error"))
        assertEquals(2, reads)
        current = listOf("n2")
        assertEquals("n2", inspect.query("inspectNodes", args()).row().getString("name"))
        assertEquals("node", probe("n1").getString("error"))
        assertEquals(3, reads)
        assertFalse(inspect.query("inspectUpdate", args().put("kind", "Proxy")).has("error"))
        assertEquals("node", probe("n2").getString("error"))
        assertEquals(4, reads)
        assertEquals(24, probes.get())
    }

    @Test fun reloadKeepsIdenticalMembershipButDetectsSameCountReordering() {
        var names = List(300) { "node$it" }
        val inspect = inspect { method, _ ->
            when (method) {
                "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":1}}""")
                "proxy.groups" -> JSONObject().put("nodes", JSONArray()).put("groups", JSONArray()
                    .put(JSONObject().put("name", "g").put("type", "Selector").put("all", JSONArray(names))))
                "proxy.states" -> JSONObject().put("proxies", JSONArray())
                else -> error(method)
            }
        }
        fun stamp() = inspect.query("inspectNodes", JSONObject().put("kind", "Group").put("name", "g"))
            .getString("membership")
        val first = stamp()
        assertEquals(first, stamp())
        names = names.reversed()
        assertFalse(first == stamp())
    }

    @Test fun rulePagesAndSearchShareOnlyTheBoundedSanitizedSnapshot() {
        var reads = 0
        val source = JSONArray()
        repeat(600) {
            source.put(JSONObject().put("type", "Domain").put("payload", "row$it").put("target", "DIRECT"))
        }
        val inspect = inspect { method, _ ->
            when (method) {
                "rule.list" -> { reads++; JSONObject().put("rules", source) }
                "provider.get" -> JSONObject("""{"type":"rule","vehicleType":"File"}""")
                "provider.update" -> JSONObject()
                else -> error(method)
            }
        }
        fun rules(offset: Int, q: String = "", refresh: Boolean = false) =
            inspect.query("inspectRules", JSONObject().put("offset", offset).put("q", q).put("refresh", refresh))
        assertEquals(600, rules(0).getInt("total"))
        assertEquals(257, rules(256).row().getInt("number"))
        source.getJSONObject(599).put("payload", "changed")
        assertEquals(600, rules(0, "row599 direct").row().getInt("number"))
        assertEquals(600, rules(0, " Direct\u3000DOMAIN \trow599 ").row().getInt("number"))
        assertEquals(513, rules(512, "direct    row").row().getInt("number"))
        assertEquals(513, rules(512, "ROW").row().getInt("number"))
        assertEquals(600, rules(512, "ROW").getInt("total"))
        assertEquals(600, rules(0, "direct").getInt("total")) // another window
        assertEquals(1, reads)
        assertEquals(599, rules(512, "ROW", refresh = true).getInt("total"))
        assertEquals(599, rules(512, "ROW").getInt("total"))
        assertEquals(2, reads)
        assertFalse(inspect.query("inspectUpdate", JSONObject().put("kind", "Rule").put("name", "r")).has("error"))
        assertEquals(600, rules(0, "changed").row().getInt("number"))
        assertEquals(3, reads)
    }

    @Test fun cacheRejectsExpiredOversizeAndInvalidatedLoads() {
        val expired = ConcordInspectCache<Int>(0)
        val cache = ConcordInspectCache<Int>(30)
        var calls = 0
        fun read(target: ConcordInspectCache<Int>, keep: Boolean = true, invalidate: Boolean = false) =
            target.read({ true }, { keep }) {
                if (invalidate) target.clear()
                ++calls
            }
        assertEquals(1, read(expired))
        assertEquals(2, read(expired))
        assertEquals(3, read(cache, keep = false))
        assertEquals(4, read(cache, invalidate = true))
        assertEquals(5, read(cache))
        assertEquals(5, read(cache))
        cache.clear()
        assertEquals(6, read(cache))
    }

    @Test fun oversizedRulesArePagedWithoutRetentionAndSessionsNeverShareEntries() {
        val raw = JSONArray()
        val rule = JSONObject().put("type", "Match")
        repeat(50_001) { raw.put(rule) }
        var reads = 0
        fun session() = inspect { _, _ -> reads++; JSONObject().put("rules", raw) }
        val first = session()
        assertEquals(50_001, first.query("inspectRules", JSONObject()).getInt("total"))
        assertEquals(50_001, first.query("inspectRules", JSONObject().put("offset", 50_000)).row().getInt("number"))
        assertEquals(2, reads)
        raw.remove(50_000)
        assertEquals(50_000, first.query("inspectRules", JSONObject()).getInt("total"))
        assertEquals(50_000, session().query("inspectRules", JSONObject().put("offset", 256)).getInt("total"))
        assertEquals(4, reads)
    }

    @Test fun unfilteredConnectionsOnlyReadDisplayFieldsOfTheRequestedPage() {
        val raw = JSONArray()
        repeat(257) { i ->
            val item = JSONObject().put("id", i).put("start", i)
            if (i > 0) item.put("destinationPort", 80)
            raw.put(item)
        }
        val inspect = inspect { _, _ -> JSONObject().put("snapshot", JSONObject().put("connections", raw)) }
        val result = inspect.query("inspectConnections", JSONObject())
        assertEquals(257, result.getInt("total"))
        assertEquals("256", result.row().getString("id"))
        assertEquals("1", result.row(255).getString("id"))
    }

    @Test fun providerUpdateChecksWhichKindTheCoreWillUpdate() {
        var updates = 0
        val inspect = inspect { method, params ->
            val rule = JSONObject("""{"type":"rule","name":"both","count":8,"updatedAt":123,
                "behavior":"ipcidr","vehicleType":"File","path":"private"}""")
            when (method) {
                "provider.list" -> JSONObject().put("providers", JSONArray().put(rule).put(JSONObject(
                    """{"type":"proxy","name":"both","count":1,"vehicleType":"HTTP","testUrl":"private"}""")))
                "provider.get" -> rule
                "provider.update" -> {
                    assertEquals("both", params.getString("name"))
                    updates++
                    JSONObject().put("private", true)
                }
                else -> error(method)
            }
        }
        val providers = inspect.query("inspectProviders", JSONObject())
        assertFalse(providers.toString().contains("private"))
        assertFalse(providers.row().getBoolean("update"))
        assertEquals("IPCIDR", providers.row(1).getString("behavior"))
        assertEquals(123L, providers.row(1).getLong("updated"))
        val args = JSONObject().put("name", "both")
        assertTrue(inspect.query("inspectUpdate", args.put("kind", "Proxy")).has("error"))
        assertEquals(0, inspect.query("inspectUpdate", args.put("kind", "Rule")).length())
        assertEquals(1, updates)
    }

    @Test fun homeSummaryOnlyRequestsStatsEvenWhenSomeCountersAreUnavailable() {
        var calls = 0
        val inspect = inspect { method, params ->
            assertEquals("core.stats", method)
            assertEquals("dashboard", params.getString("view"))
            if (++calls == 1) JSONObject("""{"rss":5000000000,"openConnections":7,"other":1}""")
            else JSONObject("""{"rss":0}""")
        }
        val args = JSONObject().put("summary", true)
        val result = inspect.query("inspectOverview", args)
        assertEquals(5000000000L, result.getLong("rss"))
        assertEquals(7, result.getInt("connections"))
        assertEquals(3, result.length())
        val limited = inspect.query("inspectOverview", args)
        assertTrue(limited.has("uptime"))
        assertEquals(1, limited.length())
        assertEquals(2, calls)
    }

    @Test fun homeSummaryDoesNotBlockOnTheLongDiagnosticTimeout() {
        var calls = 0
        val inspect = ConcordInspect(object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                assertEquals("core.stats", method)
                assertEquals("dashboard", params.getString("view"))
                assertEquals(1000L, timeoutMs)
                if (++calls == 1) throw CoreFailure("timeout")
                return JSONObject().put("openConnections", 0)
            }
        })
        val args = JSONObject().put("summary", true)
        assertTrue(inspect.query("inspectOverview", args).has("error"))
        assertEquals(0, inspect.query("inspectOverview", args).getInt("connections"))
        assertEquals(2, calls)
    }

    @Test fun overviewUsesTotalsAndLiveCounts() {
        val inspect = inspect { method, _ ->
            when (method) {
                "traffic.watch" -> JSONObject("""{"sub":1,"snapshot":{"up":1,"totalUp":999,"totalDown":800}}""")
                "core.stats" -> JSONObject("""{"rules":{"mainCount":80},"connections":{"open":7}}""")
                "provider.list" -> JSONObject("""{"providers":[]}""")
                else -> error(method)
            }
        }
        val result = inspect.query("inspectOverview", JSONObject())
        assertEquals(999L, result.getLong("up"))
        assertEquals(800L, result.getLong("down"))
        assertEquals(80, result.getInt("rules"))
        assertEquals(7, result.getInt("connections"))
        assertEquals(0, result.getInt("providers"))
        assertTrue(result.getLong("uptime") >= 0)
    }

    @Test fun connectionSnapshotAndCloseUseNumericIdsWithoutLeakingMetadata() {
        val closed = mutableListOf<JSONObject>()
        val inspect = inspect { method, params ->
            when (method) {
                "connection.watch" -> JSONObject("""{"sub":1,"snapshot":{"connections":[
                    {"id":1,"start":12,"host":"example.invalid","destinationPort":80},
                    {"id":5000000000,"start":30,"destinationIp":"::1","destinationPort":443,
                     "network":"tcp","process":"Browser","rule":"InUser","rulePayload":"private",
                     "inboundUser":"private","chains":["DIRECT","pick"],"upload":42,"download":12}
                ]}}""")
                "connection.close" -> { closed.add(params); JSONObject() }
                else -> error(method)
            }
        }
        val page = inspect.query("inspectConnections", JSONObject())
        assertEquals("5000000000", page.row().getString("id"))
        assertEquals("[::1]:443", page.row().getString("target"))
        assertEquals("DIRECT ← pick", page.row().getString("chain"))
        assertEquals(42L, page.row().getLong("up"))
        assertFalse(page.toString().contains("private"))
        assertEquals(1, inspect.query("inspectConnections", JSONObject().put("q", " browser ")).getInt("total"))
        assertEquals(1, inspect.query("inspectConnections", JSONObject().put("q", "pick  TCP 443 browser")).getInt("total"))
        for (field in listOf("target", "process", "network", "rule", "chain")) {
            val term = connectionSearch(page.row().getString(field))
            val match = inspect.query("inspectConnections", JSONObject().put("q", term))
            assertEquals(field, 1, match.getInt("total"))
            assertEquals(field, page.row().getString("id"), match.row().getString("id"))
        }
        assertEquals(0, inspect.query("inspectConnections", JSONObject().put("q", "TCP private")).getInt("total"))
        assertTrue(inspect.query("inspectClose", JSONObject().put("id", "all")).has("error"))
        inspect.query("inspectClose", page.row())
        inspect.query("inspectCloseAll", JSONObject())
        assertEquals(2, closed.size)
        assertEquals(5000000000L, closed.first().getJSONArray("ids").getLong(0))
        assertTrue(closed.last().getBoolean("all"))
    }

    @Test fun rulesFilterOnlySafeFieldsAndKeepOriginalNumbers() {
        val rules = JSONArray()
        for (type in listOf("InUser", "AND", "OR", "NOT", "SubRules", "Domain")) {
            rules.put(JSONObject().put("type", type).put("payload", "private").put("target", "DIRECT"))
        }
        rules.put(JSONObject().put("type", "Domain").put("payload", "https://private").put("target", "x@private"))
        val inspect = inspect { _, _ -> JSONObject().put("rules", rules) }
        val result = inspect.query("inspectRules", JSONObject().put("q", " PRIVATE "))
        assertEquals(1, result.getInt("total"))
        assertEquals(6, result.row().getInt("number"))
        assertFalse(result.row().has("hits"))
    }

    @Test fun pagesLimitEscapedSizeAndAdvanceWithoutSkippingRows() {
        val rules = JSONArray()
        val inspect = inspect { _, _ -> JSONObject().put("rules", rules) }
        val args = JSONObject()
        for (offset in listOf(-1, 0.5, Long.MAX_VALUE)) {
            assertEquals("offset", inspect.query("inspectRules", args.put("offset", offset)).getString("error"))
        }
        repeat(300) { rules.put(JSONObject().put("type", "Match")) }
        assertEquals(256, inspect.query("inspectRules", JSONObject()).getInt("next"))
        repeat(300) { rules.getJSONObject(it).put("payload", "\"".repeat(512)) }
        val first = inspect.query("inspectRules", JSONObject().put("refresh", true))
        assertTrue(first.toString().length < 180_000)
        val next = first.getInt("next")
        assertTrue(next in 1..255)
        val second = inspect.query("inspectRules", args.put("offset", next))
        assertEquals(next + 1, second.row().getInt("number"))
        assertEquals(300, second.getInt("total"))
    }

    @Test fun logsAndErrorsNeverForwardRawText() {
        val inspect = inspect { _, _ -> error("private") }
        repeat(514) {
            inspect.event("log.watch", JSONObject().put("level", "warning").put("time", it)
                .put("text", "[TCP] dial private\nhttps://private connection refused"))
        }
        inspect.event("log.watch", JSONObject().put("level", "private").put("time", 999).put("text", "private"))
        val logs = inspect.query("inspectLogs", JSONObject())
        assertEquals(512, logs.getJSONArray("rows").length())
        assertEquals(513, logs.row().getInt("time"))
        assertEquals(2, logs.row(511).getInt("time"))
        assertEquals("[TCP] dial: connection refused", logs.row().getString("text"))
        assertFalse(logs.toString().contains("private"))
        assertEquals("request", inspect.query("inspectGroups", JSONObject()).getString("error"))
    }
}
