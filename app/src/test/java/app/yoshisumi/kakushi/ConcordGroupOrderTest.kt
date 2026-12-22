package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConcordGroupOrderTest {
    @get:Rule val temp = TemporaryFolder()

    private fun session(
        order: List<String>, hidden: Set<String>, builtin: Boolean,
        onRead: (JSONObject) -> Unit = {},
    ): ConcordInspect {
        val groups = JSONArray()
        for (name in order.asReversed()) {
            groups.put(JSONObject().put("name", name).put("type", "Selector")
                .put("hidden", name in hidden).put("all", JSONArray(listOf("Z", "A"))))
        }
        val snapshot = JSONObject().put("groups", groups).put("order", JSONArray(order))
            .put("nodes", JSONArray())
        return ConcordInspect(object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long) = when (method) {
                "proxy.groups" -> snapshot.also(onRead)
                "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":1}}""")
                "proxy.states" -> JSONObject().put("proxies", JSONArray())
                else -> error(method)
            }
        }).apply { builtinGlobal = builtin }
    }

    private fun ConcordInspect.names() = runBlocking {
        inspectPages(nodes = false) { query("inspectGroups", JSONObject().put("offset", it)) }
            ?.map { it.getString("name") }
    }

    private fun ConcordInspect.globalNodes() = query(
        "inspectNodes", JSONObject().put("kind", "Group").put("name", "GLOBAL"),
    )

    @Test fun equalSizeProviderShadowSwapRestartsGroupWalk() = runBlocking {
        val order = (1..257).map { "G" + it.toString().padStart(3, '0') }
        val offsets = mutableListOf<Int>()
        var original: JSONArray? = null
        val inspect = session(listOf("GLOBAL") + order, setOf("GLOBAL"), builtin = true) { snapshot ->
            val groups = original ?: snapshot.getJSONArray("groups").also { original = it }
            val shadowed = if (offsets.size == 1) "G257" else "G001"
            val visible = JSONArray()
            for (i in 0 until groups.length()) {
                val group = groups.getJSONObject(i)
                if (group.getString("name") != shadowed) visible.put(group)
            }
            snapshot.put("groups", visible)
        }
        val rows = inspectPages(nodes = false) { offset ->
            offsets.add(offset)
            inspect.query("inspectGroups", JSONObject().put("offset", offset))
        }
        assertEquals(listOf(0, 256, 0, 256), offsets)
        assertEquals(order.drop(1) + "GLOBAL", rows?.map { it.getString("name") })
    }

    @Test fun stableGroupsIgnoreSelectionChangesAcrossByteLimitedPages() {
        val order = (1..100).map { "$it" + "x".repeat(1000) }
        var reads = 0
        val inspect = session(order, emptySet(), builtin = false) { snapshot ->
            snapshot.getJSONArray("groups").getJSONObject(0).put("now", (++reads).toString())
        }
        assertEquals(order, inspect.names())
        assertEquals(2, reads)
        val single = session(listOf("A"), emptySet(), builtin = false)
        assertFalse(single.query("inspectGroups", JSONObject()).has("membership"))
    }

    @Test fun groupStampPreservesFieldBoundariesAndOrder() {
        val tail = (1..255).map { "g$it" }
        fun stamp(a: String, b: String) = session(listOf(a, b) + tail, emptySet(), builtin = false)
            .query("inspectGroups", JSONObject()).getString("membership")
        for (separator in listOf("\u0000", "\n", "|", ",", ":")) {
            val middle = "${separator}Selector$separator"
            assertNotEquals(stamp("A${middle}B", "C"), stamp("A", "B${middle}C"))
        }
        assertNotEquals(stamp("A", "B"), stamp("B", "A"))
    }

    @Test fun rpcOrderPrecedesPagingAndSyntheticGlobalIsLastAndBrowsable() {
        val names = listOf("Z") + (270 downTo 1).map { "g$it" } + "A"
        val inspect = session(listOf("GLOBAL") + names, setOf("GLOBAL", "g16"), builtin = true)
        assertEquals(names - "g16" + "GLOBAL", inspect.names())
        assertEquals(listOf("Z", "A"), inspect.globalNodes().inspectRows().map { it.getString("name") })
    }

    @Test fun explicitGlobalKeepsItsPositionAndItsVisibilityAcrossSessions() {
        val order = listOf("Z", "GLOBAL", "A")
        val visible = session(order, emptySet(), builtin = false)
        val hidden = session(listOf("GLOBAL", "A", "Z"), setOf("GLOBAL"), builtin = false)
        assertEquals(order, visible.names())
        assertEquals(listOf("A", "Z"), hidden.names())
        assertEquals("group", hidden.globalNodes().getString("error"))
        assertEquals(order, visible.names())
    }

    @Test(timeout = 60_000) fun generatedProfileOrderSurvivesConcordRestart() {
        val binary = System.getenv("KAKUSHI_CONCORD_CHECK")
        assumeTrue(!binary.isNullOrBlank() && !System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val source = temp.newFolder("profiles", "order")
        val home = temp.newFolder("concord", "order")
        fun start(global: String, expected: List<String>) {
            File(source, CONFIG).writeText("""
                dns: {enable: false}
                proxy-groups:
                  - {name: Z, type: select, proxies: [A, DIRECT]}
                  - {name: Hidden, type: select, proxies: [DIRECT], hidden: true}
                  $global
                  - {name: A, type: select, proxies: [REJECT]}
                rules: ['MATCH,Z']
            """.trimIndent())
            val summary = ProfileBridge.query("concord", JSONObject().put("directory", source.canonicalPath)
                .put("runtime", home.canonicalPath)).checkedCoreResult()
            ConcordSession(ConcordProcessTest.ProcessFrames(requireNotNull(binary), home)).use { rpc ->
                rpc.open(androidTun = false)
                rpc.call("core.init", JSONObject().put("home", home.path).put("sdkInt", 37))
                rpc.call("network.update", JSONObject().put("interfaceChanged", false))
                startConcord(rpc, summary.ports())
                val inspect = ConcordInspect(rpc).apply { builtinGlobal = summary.getBoolean("builtinGlobal") }
                assertEquals(expected, inspect.names())
                rpc.call("engine.stop")
            }
        }
        start("", listOf("Z", "A", "GLOBAL"))
        start("- {name: GLOBAL, type: select, proxies: [DIRECT]}", listOf("Z", "GLOBAL", "A"))
        start("- {name: GLOBAL, type: select, proxies: [DIRECT], hidden: true}", listOf("Z", "A"))
        start("", listOf("Z", "A", "GLOBAL"))
    }
}
