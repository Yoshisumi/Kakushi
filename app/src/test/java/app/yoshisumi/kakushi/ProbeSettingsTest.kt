package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

class ProbeSettingsTest {
    @get:Rule val folder = TemporaryFolder()
    private val target = "https://probe.invalid:8443/check_204"

    @Test fun draftSurvivesReattachmentAndIsDiscardedOnDismiss() {
        val editor = ProbeEditor()
        editor.show()
        editor.loaded(ProbeSettings.default)
        editor.url = target
        editor.seconds = 12
        editor.show()
        editor.loaded(ProbeSettings.default)
        assertTrue(editor.open)
        assertEquals(target, editor.url)
        assertEquals(12, editor.seconds)
        editor.dismiss()
        assertFalse(editor.open)
        assertEquals("", editor.url)
        editor.show()
        editor.loaded(null)
        assertTrue(editor.failed)
        assertFalse(editor.loading)
        editor.fill(ProbeSettings.default)
        assertFalse(editor.failed)
    }

    @Test fun rejectsAmbiguousUrlsAndInvalidTimeouts() {
        for (bad in listOf(
            "", "http://probe.invalid", "https:/host", "https:///host", "https://user:pass@host",
            "https://@host", "https://host?", "https://host/#", "https://host/x;y", "https://host/\r\n",
            "https://host/%0a", "https://host/%250D", "https://host\\@other", "https://host%40other/",
            "https://host:", "https://host:0", "https://host:0443", "https://host:65536", "https://host:1:2",
            "https://.bad", "https://bad..host", "https://-bad", "https://127.1", "https://0x7f000001",
            "https://0177.0.0.1", "https://256.0.0.1", "https://host/\u007f", target + "x".repeat(2048),
        )) assertNull(ProbeSettings.create(bad, 1))
        for (good in listOf(target, "https://192.0.2.1:65535/", "https://probe.invalid"))
            assertNotNull(ProbeSettings.create(good, 15))
        for (bad in listOf(JSONObject.NULL, true, "1000", 0, 1000.1, 1500, 16000))
            assertNull(ProbeSettings.parse(JSONObject().put("url", target).put("timeoutMs", bad)))
        assertNull(ProbeSettings.parse(JSONObject().put("url", target)))
        assertNull(ProbeSettings.parse(JSONObject().put("timeoutMs", 1000)))
    }

    @Test fun snapshotSurvivesResetAndCorruptionDoesNotSelectAnotherTarget() {
        val file = File(folder.root, "probe")
        val store = ProbeFile(file)
        assertSame(ProbeSettings.default, store.read())
        store.write(checkNotNull(ProbeSettings.create(target, 15)))
        val snapshot = checkNotNull(store.read())
        store.write(ProbeSettings.default)
        assertEquals(5, store.read()?.seconds)
        assertEquals(15000, snapshot.applyTo(JSONObject()).getInt("timeoutMs"))
        assertEquals(target, snapshot.applyTo(JSONObject()).getString("url"))
        assertFalse(snapshot.toString().contains(target))
        file.writeText("5\n$target?PRIVATE")
        assertNull(store.read())
    }

    @Test fun concordUsesOneTargetAndBudgetPerBatch() {
        val calls = ConcurrentLinkedQueue<Pair<JSONObject, Long>>()
        val inspect = ConcordInspect(object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject = when (method) {
                "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":1}}""")
                "proxy.groups" -> JSONObject("""{"groups":[{"name":"pick","type":"Selector","all":["a","b"]}],"nodes":[]}""")
                "delay.test" -> {
                    calls.add(params to timeoutMs)
                    if (params.getString("proxy") == "b") error("PRIVATE")
                    JSONObject().put("value", 42)
                }
                else -> error("unexpected RPC")
            }
        })
        fun args() = JSONObject("""{"kind":"Group","name":"pick","nodes":["a","b"]}""")
        val rejected = inspect.query("inspectDelay", args().put("url", "$target?PRIVATE").put("timeoutMs", 1000))
        assertEquals("probe", rejected.getString("error"))
        assertFalse(rejected.toString().contains("PRIVATE"))
        assertTrue(calls.isEmpty())
        for (seconds in listOf(5, 1, 15)) {
            val input = args()
            if (seconds != 5) checkNotNull(ProbeSettings.create(target, seconds)).applyTo(input)
            val result = inspect.query("inspectDelay", input)
            assertEquals("[42,0]", result.getJSONArray("delays").toString())
            assertFalse(result.toString().contains("PRIVATE"))
            assertEquals(2, calls.size)
            for ((params, budget) in calls) {
                assertEquals(if (seconds == 5) "https://www.gstatic.com/generate_204" else target, params.getString("url"))
                assertEquals(seconds * 1000, params.getInt("timeout"))
                assertEquals(seconds * 1000L + 500L, budget)
            }
            calls.clear()
        }
    }
}
