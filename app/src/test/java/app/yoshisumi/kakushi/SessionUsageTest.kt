package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionUsageTest {
    private val usage = SessionUsage()

    private fun entry(app: String = "", domain: String = "", node: String = "", up: Long = 1, down: Long = 2) =
        JSONObject().put("app", app).put("domain", domain).put("node", node).put("up", up).put("down", down)

    private fun page(group: String, previous: JSONObject? = null): JSONObject {
        val args = JSONObject().put("group", group).put("action", "query")
        if (previous != null) args.put("offset", previous.getInt("next")).put("generation", previous.getLong("generation"))
        return usage.query(args)
    }

    private fun rows(group: String) = page(group).getJSONArray("rows")

    @Test fun consentAndClearing() {
        val batch = JSONArray().put(entry("com.example.app", "example.org", "DIRECT"))
        usage.add(batch)
        assertFalse(usage.enabled)
        assertFalse(usage.query(JSONObject().put("action", "start")).getBoolean("enabled"))
        usage.start()
        assertEquals(0, rows("app").length())
        usage.add(batch)
        usage.start()
        assertEquals(1, rows("node").length())
        usage.stop()
        usage.stop()
        assertFalse(usage.enabled)
        usage.add(batch)
        usage.start()
        for (group in listOf("app", "domain", "node")) assertEquals(0, rows(group).length())
    }

    @Test fun groupsAreIndependentAndSharesAreSessionWide() {
        usage.start()
        usage.add(JSONArray()
            .put(entry("org.example.App", "Example.COM.", "東京 01", 6, 3).put("host", "sub.Example.COM."))
            .put(entry("org.example.App", "example.com", "DIRECT", 0, 1)))
        usage.add(JSONArray().put(entry(domain = "example.co.uk", node = "DIRECT", up = 1, down = 9)
            .put("host", "a.b.example.co.uk").also { it.remove("app") }))
        val apps = rows("app")
        assertEquals("", apps.getJSONObject(0).getString("name"))
        val app = apps.getJSONObject(1)
        assertEquals("org.example.App", app.getString("name"))
        assertEquals(2, app.getInt("rank"))
        assertEquals(6L, app.getLong("up"))
        assertEquals(4L, app.getLong("down"))
        assertEquals(0.5, app.getDouble("share"), 1e-10)
        val domains = rows("domain")
        assertEquals("example.co.uk", domains.getJSONObject(0).getString("name"))
        assertEquals("example.com", domains.getJSONObject(1).getString("name"))
        val nodes = rows("node")
        assertEquals("DIRECT", nodes.getJSONObject(0).getString("name"))
        assertEquals(0.55, nodes.getJSONObject(0).getDouble("share"), 1e-10)
        assertEquals("東京 01", nodes.getJSONObject(1).getString("name"))
    }

    @Test fun privateLabelsAndRawHostsAreDiscarded() {
        usage.start()
        val bad = listOf("", "192.0.2.1", "2001:db8::1", "https://example.org/a", "/bin/example",
            "token=abc", "api-key abc", "Bearer abc", "a".repeat(2048), "bad\u0000name", "a\u202Eb", "a\nb",
            "a@b.net", "12345678-1234-1234-1234-123456789012")
        val batch = JSONArray()
        for (name in bad) batch.put(entry(name, name, name).put("host", "private.example.com"))
        usage.add(batch)
        for (group in listOf("app", "domain", "node")) {
            val rows = rows(group)
            assertEquals(1, rows.length())
            assertEquals("", rows.getJSONObject(0).getString("name"))
            assertEquals(bad.size, rows.getJSONObject(0).getInt("up"))
        }
    }

    @Test fun normalizeInternationalDomainAndKeepNodeMultiplier() {
        usage.start()
        usage.add(JSONArray().put(entry(domain = "bücher.de", node = "JP 1.5x").put("host", "shop.bücher.de"))
            .put(entry(domain = "xn--bcher-kva.de", node = "JP 1.5x")))
        assertEquals("xn--bcher-kva.de", rows("domain").getJSONObject(0).getString("name"))
        assertEquals(1, rows("domain").length())
        assertEquals("JP 1.5x", rows("node").getJSONObject(0).getString("name"))
    }

    @Test fun privateAndMultilevelSuffixesKeepIndependentSites() {
        usage.start()
        val sites = listOf("alice.github.io", "bob.github.io", "city.kawasaki.jp", "example.k12.ca.us")
        usage.add(JSONArray(sites.map { entry(domain = it).put("host", "private.$it") }))
        val domains = rows("domain")
        assertEquals(sites, List(domains.length()) { domains.getJSONObject(it).getString("name") })
    }

    @Test fun malformedCountersDoNotContributeAndSaturationPreservesOrder() {
        usage.start()
        usage.add(JSONArray().put(42).put(JSONObject.NULL).put(JSONObject().put("up", 1))
            .put(entry(up = -1)).put(entry(down = -1)).put(entry(up = 0, down = 0))
            .put(entry().put("up", "1")).put(entry().put("down", 1.5))
            .put(entry(node = "A", up = Long.MAX_VALUE, down = 1))
            .put(entry(node = "B", up = Long.MAX_VALUE, down = Long.MAX_VALUE))
            .put(entry(node = "B")))
        val nodes = rows("node")
        assertEquals(2, nodes.length())
        val top = nodes.getJSONObject(0)
        assertEquals("B", top.getString("name"))
        assertEquals(Long.MAX_VALUE, top.getLong("up"))
        assertEquals(Long.MAX_VALUE, top.getLong("down"))
        assertEquals(2.0 / 3, top.getDouble("share"), 1e-10)
    }

    @Test fun pagesAreBoundedConsistentAndDiscardedAcrossSessions() {
        usage.start()
        val batch = JSONArray()
        repeat(2300) { batch.put(entry(node = "界".repeat(124) + it.toString().padStart(4, '0'))) }
        usage.add(batch)
        val first = page("node")
        assertEquals(2049, first.getInt("total"))
        assertEquals(252L, first.getJSONArray("rows").getJSONObject(0).getLong("up"))
        usage.add(JSONArray().put(entry(node = "界".repeat(124) + "2047", up = 1000)))
        val names = mutableSetOf<String>()
        var p = first
        var bytes = 0L
        while (true) {
            assertTrue(p.toString().toByteArray().size < 85000)
            assertTrue(p.toString().length * 2 < 85000)
            val rows = p.getJSONArray("rows")
            assertTrue(rows.length() > 0)
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                assertTrue(names.add(row.getString("name")))
                assertEquals(names.size, row.getInt("rank"))
                bytes += row.getLong("up")
            }
            if (p.getInt("next") == p.getInt("total")) break
            p = page("node", p)
        }
        assertEquals(2300L, bytes)
        assertEquals(2049, names.size)
        assertEquals(1001L, rows("node").getJSONObject(0).getLong("up"))
        assertTrue(page("node", first).has("error"))
        usage.stop()
        usage.start()
        page("node")
        assertTrue(page("node", first).has("error"))
    }
}
