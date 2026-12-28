package app.yoshisumi.kakushi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteToolsTest {
    private val ref = "b".repeat(64)
    private fun page(total: Int, next: Int, vararg rows: JSONObject) =
        JSONObject().put("view", ref).put("total", total).put("next", next).put("rows", JSONArray(rows.toList()))

    private fun node(i: Int) = JSONObject().put("ref", i.toString(16).padStart(64, '0')).put("name", "node $i")

    @Test fun reselectingRootKeepsAppliedQuerySortAndPagingUntilDebounce() {
        for (tool in listOf(Tool.Connections, Tool.Rules)) {
            val current = Browser(tool, choice = 1, search = "old", pages = listOf(0, 96), stamp = "old-order")
            assertSame(current, current.select(tool))
            assertEquals("old", current.args().getString("q"))
            val changed = current.firstPage("new")
            assertEquals("new", changed.args().getString("q"))
            assertEquals(1, changed.choice)
            assertEquals(listOf(0), changed.pages)
            assertEquals("", changed.stamp)
            assertEquals(changed, changed.firstPage())
            assertEquals(Browser(Tool.Overview), current.select(Tool.Overview))
        }
    }

    @Test fun reselectingFromNodesRestoresParentPageAndLocalSearch() {
        val parent = Browser(Tool.Providers, pages = listOf(0, 48))
        val source = Source(49, "Proxy", ref, "Provider", parent, "parent query", ref)
        val child = Browser(Tool.Providers, source = source)
        val back = child.select(Tool.Providers)
        assertSame(parent, back)
        assertEquals("parent query", child.searchFor(back, "node query"))
        assertEquals("", child.searchFor(child.select(Tool.Rules), "node query"))
        assertEquals("node query", child.searchFor(child.copy(pages = listOf(0, 48)), "node query"))
    }

    @Test fun connectionPagingRequiresSnapshotAndUsesOriginalSlotCursor() {
        val first = Browser(Tool.Connections, search = "example")
        val data = page(ConnectionOrders.LIMIT + 1, 96)
        assertNull(first.advance(data))
        assertNull(first.advance(data.put("snapshot", "").put("generation", "42")))
        val token = java.util.UUID.randomUUID().toString()
        data.put("total", ConnectionOrders.LIMIT).put("snapshot", token)
        val second = requireNotNull(first.advance(data))
        assertTrue(validToolRequest(second.op, second.args()))
        assertEquals(token, second.stamp)
        assertEquals("example", second.search)
        assertNull(second.advance(data))
        data.put("next", 120).put("cursor", 193)
        assertEquals(listOf(0, 96, 193), second.advance(data)?.pages)
        assertNull(second.advance(data.put("snapshot", java.util.UUID.randomUUID().toString())))
        assertNull(first.advance(data.put("snapshot", "invalid")))
        assertEquals(96, Browser(Tool.Rules).advance(page(100, 96))?.offset)
        assertNull(Browser(Tool.Rules).advance(page(96, 96)))
    }

    @Test fun previousConnectionPageKeepsItsOriginalUpperBoundThroughRemoteProjection() {
        val live = JSONArray()
        for (id in 0..513) live.put(JSONObject().put("id", id).put("start", -id)
            .put("process", "Browser").put("destinationPort", 443))
        val inspect = ConcordInspect(object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                assertEquals("connection.watch", method)
                return JSONObject().put("snapshot", JSONObject().put("connections", live))
            }
        })
        fun read(browser: Browser): JSONObject {
            val args = JSONObject(browser.args().toString())
            assertTrue(validToolRequest(browser.op, args))
            val raw = inspect.query("inspectConnections", remoteConnectionQuery(args))
            assertFalse(raw.has("error"))
            return remoteConnectionPage(ref, raw)
        }
        val first = Browser(Tool.Connections, choice = 1, search = "browser 443")
        val second = requireNotNull(first.advance(read(first)))
        val third = requireNotNull(second.advance(read(second)))
        assertEquals(listOf(0, 256, 512), third.pages)
        val visible = read(third)
        repeat(255) { live.remove(257) }
        val back = third.previous(visible)
        val bounded = read(back)
        assertEquals(listOf(256), bounded.inspectRows().map { it.getInt("id") })
        assertEquals(512, back.args().getInt("before"))
        assertEquals(first, back.firstPage())
        val forward = requireNotNull(back.advance(bounded))
        assertFalse(forward.args().has("before"))
        assertEquals(listOf(512, 513), read(forward).inspectRows().map { it.getInt("id") })
        live.remove(256)
        assertEquals(first, third.previous(read(third)))
        assertEquals(first, back.previous(read(back)))
    }

    @Test fun previousConnectionBoundsAreExclusiveAndOnlyValidForSnapshotPages() {
        val first = Browser(Tool.Connections)
        val next = first.copy(pages = listOf(0, 256), stamp = java.util.UUID.randomUUID().toString())
        assertTrue(validToolRequest(next.op, next.args().put("before", 512)))
        assertFalse(validToolRequest(first.op, first.args().put("before", 512)))
        for (invalid in listOf(0, 1, 256, 512.5, "512", ConnectionOrders.LIMIT + 1, JSONObject.NULL))
            assertFalse(validToolRequest(next.op, next.args().put("before", invalid)))
        assertFalse(validToolRequest(next.op, next.args().put("before", 512).put("extra", true)))
        val rules = Browser(Tool.Rules, pages = listOf(0, 96, 192))
        assertEquals(rules.copy(pages = listOf(0, 96)), rules.previous(JSONObject().put("prior", -1)))
    }

    @Test fun toolSearchCombinesDisplayedFieldsAndIgnoresHiddenMetadata() {
        val provider = JSONObject().put("name", "News").put("kind", "Rule").put("vehicle", "HTTP")
            .put("behavior", "Domain").put("owner", ref).put("url", "private")
        assertTrue(SearchTerms("rule news http DOMAIN").matchesToolRow(provider))
        assertFalse(SearchTerms("http classical").matchesToolRow(provider))
        assertFalse(SearchTerms("private").matchesToolRow(provider))
        assertFalse(SearchTerms(ref).matchesToolRow(provider))
        val group = JSONObject().put("name", "Default").put("kind", "Group")
            .put("type", "Selector").put("now", "Tokyo")
        assertTrue(SearchTerms("group selector tokyo").matchesToolRow(group))
    }

    @Test fun hiddenGroupSearchUsesTheSameAbsoluteNumberAsThePicker() {
        val numbered: (Int) -> String = { "Proxy 群組 $it" }
        val group = JSONObject().put("name", "[…]").put("kind", "Group").put("position", 67).put("now", "DIRECT")
        assertEquals("Proxy 群組 68", groupDisplayName("[…]", 64 + 3, numbered))
        assertTrue(SearchTerms("群組 68 DIRECT").matchesToolRow(group, numbered))
        assertFalse(SearchTerms("群組 4").matchesToolRow(group, numbered))
        assertFalse(SearchTerms("群組 68").matchesToolRow(group.put("name", "News"), numbered))
    }

    @Test fun cancelledUpdatesKeepReceiptsThroughFullReadbackUntilIndependentRefresh() = runBlocking {
        val cancelled = ToolBatchFeedback(planned = 2, completed = 1, cancelled = true)
        val reading = cancelled.forRead(afterWrite = true)
        fun provider(owner: String) = JSONObject().put("owner", owner).put("kind", "Rule").put("update", true)
        val first = page(2, 1, provider(ref))
        val last = page(2, 2, provider("a".repeat(64)).put("behavior", "Classical"))
        val result = toolTable("tools.providers", 0, first, { _, _ -> !reading.cancelled }) { offset, _ ->
            if (offset == 0) first else last
        }
        assertFalse(result.has("next"))
        assertEquals(1, result.inspectRows().single { SearchTerms("classical").matchesToolRow(it) }.getInt("position"))
        assertEquals(ToolBatchFeedback(planned = 2, completed = 1), reading)
        assertEquals(ToolBatchFeedback(), reading.forRead(afterWrite = false))
        val complete = ToolBatchFeedback(planned = 2, completed = 2)
        assertEquals(complete, complete.forRead(afterWrite = true))
        assertEquals(ToolBatchFeedback(), complete.forRead(afterWrite = false))
    }

    @Test fun probesKeepOriginalPageOffsetsAfterFilteringAndDeduplication() = runBlocking {
        val first = page(12, 10, *Array(10, ::node)).put("membership", ref)
        val all = toolTable("tools.nodes", 0, first, { _, _ -> true }) { offset, _ ->
            assertEquals(10, offset)
            page(12, 12, node(2), node(11)).put("membership", ref)
        }
        assertFalse(all.has("next"))
        val rows = all.inspectRows()
        val batches = toolProbes(rows.drop(1))
        assertEquals(listOf(0, 0, 10), batches.map { it.offset })
        assertEquals(listOf(8, 1, 1), batches.map { it.targets.size })
        val terms = SearchTerms("11")
        val matches = rows.filter { terms.matches(it.getString("name")) }
        assertEquals(listOf(ProbeBatch(10, listOf(node(11).getString("ref")))), toolProbes(matches))
    }

    @Test fun providersVerifyOrderedOwnersAndPreserveSourcePositions() = runBlocking {
        fun provider(id: String) = JSONObject().put("owner", id).put("kind", "Proxy").put("update", true)
            .put("name", "https://example.invalid").put("url", "private").put("position", 77)
        val first = page(2, 1, provider(ref))
        val last = page(2, 2, provider("a".repeat(64)))
        val offsets = mutableListOf<Int>()
        val table = toolTable("tools.providers", 0, first, { _, _ -> true }) { offset, _ ->
            offsets.add(offset)
            if (offset == 0) first else last
        }
        assertEquals(listOf(1, 0, 1), offsets)
        assertEquals(listOf(0, 1), table.inspectRows().map { it.getInt("position") })
        assertFalse(table.toString().contains("private"))
        assertEquals("[…]", table.inspectRows().last().getString("name"))
        try {
            toolTable("tools.providers", 0, first, { _, _ -> true }) { offset, _ ->
                if (offset == 0) page(2, 1, provider(ref).put("update", false)) else last
            }
            fail()
        } catch (e: DeviceControlFailure) {
            assertEquals("stale", e.code)
        }
    }

    @Test fun groupSelectionUsesAbsoluteSourceAfterSearch() = runBlocking {
        fun group(id: String, label: String) = JSONObject().put("owner", id).put("kind", "Group")
            .put("name", label).put("update", false)
        val first = page(2, 1, group(ref, "one")).put("membership", ref)
        val table = toolTable("tools.groups", 0, first, { _, _ -> true }) { offset, _ ->
            assertEquals(1, offset)
            page(2, 2, group("c".repeat(64), "two")).put("membership", ref)
        }
        val row = table.inspectRows().single { SearchTerms("two").matches(it.getString("name")) }
        assertEquals(1, row.getInt("position"))
        assertEquals("c".repeat(64), row.getString("owner"))
    }

    @Test fun onlyGroupTitlesAcceptDisplaySeparatorsInRuntimeTables() = runBlocking {
        suspend fun read(kind: String, name: String): JSONObject {
            val raw = JSONObject().put("owner", ref).put("kind", kind).put("update", false)
                .put("name", name).put("now", name)
            val op = if (kind == "Group") "tools.groups" else "tools.providers"
            return toolTable(op, 0, page(1, 1, raw), { _, _ -> true }) { _, _ -> error("extra page") }
                .inspectRows().single()
        }
        val title = "Music & Radio"
        val group = read("Group", title)
        assertEquals(title, group.getString("name"))
        assertEquals("[…]", group.getString("now"))
        assertEquals("[…]", read("Proxy", title).getString("name"))
        assertEquals("[…]", read("Group", "example.invalid/data").getString("name"))
        val media = "\uD83D\uDCFA 爱奇艺（国际）　&　\uD83C\uDFAC 哔哩哔哩"
        val result = read("Group", media)
        assertEquals(media, result.getString("name"))
        assertTrue(SearchTerms("爱奇艺 哔哩哔哩").matchesToolRow(result) { "Proxy 群組 $it" })
        assertEquals("[…]", result.getString("now"))
        assertEquals("[…]", read("Proxy", media).getString("name"))
        assertEquals("[…]", read("Group", "爱奇艺 & \uD83C\uDFAC accessToken").getString("name"))
        assertEquals("[…]", read("Group", "爱奇艺 & \u200F哔哩哔哩").getString("name"))
    }

    @Test fun refuseMixedSessionsReorderingAndNonAdvancingPages() {
        val first = page(2, 1, node(0)).put("membership", ref)
        for ((key, value) in listOf("view" to "a".repeat(64), "membership" to "c".repeat(64),
            "total" to 3, "next" to 1, "next" to "2", "next" to 3)) {
            assertThrows(DeviceControlFailure::class.java) {
                runBlocking {
                    toolTable("tools.nodes", 0, first, { _, _ -> true }) { _, _ ->
                        page(2, 2, node(1)).put("membership", ref).put(key, value)
                    }
                }
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                toolTable("tools.nodes", 0, first, { _, _ -> true }) { _, _ -> throw CancellationException() }
            }
        }
    }

    @Test fun boundedOrLegacyTablesExplicitlyRetainPageNavigation() = runBlocking {
        val legacy = page(2, 1, node(0))
        val large = page(20_001, 1, node(0)).put("membership", ref)
        val stopped = page(2, 1, node(0)).put("membership", ref)
        for (first in listOf(legacy, large, stopped)) {
            val data = toolTable("tools.nodes", 0, first, { _, _ -> first !== stopped }) { _, _ ->
                error("Unexpected page request")
            }
            assertEquals(1, data.getInt("next"))
            assertEquals(1, data.inspectRows().size)
        }
    }

    @Test fun rankingRequiresOneGenerationAndAbsoluteRanks() = runBlocking {
        fun rank(n: Int) = page(2, n, JSONObject().put("rank", n)).put("enabled", true).put("generation", "42")
        val result = toolTable("tools.ranking", 0, rank(1), { _, _ -> true }) { offset, generation ->
            assertEquals(1, offset)
            assertEquals("42", generation)
            rank(2)
        }
        assertEquals(2, result.inspectRows().size)
        for (bad in listOf(rank(2).put("generation", "43"), rank(1).put("next", 2))) {
            try {
                toolTable("tools.ranking", 0, rank(1), { _, _ -> true }) { _, _ -> bad }
                fail()
            } catch (e: DeviceControlFailure) {
                assertEquals("stale", e.code)
            }
        }
    }

    @Test fun membershipBindsOwnerAndOrderedNamesButIgnoresDelay() {
        val a = node(1).put("type", "Proxy")
        val b = node(2).put("type", "Proxy")
        val original = toolMembership(ref, page(2, 2, a, b))
        assertEquals(original, toolMembership(ref, page(2, 2, a.put("ms", 42), b)))
        assertNotEquals(original, toolMembership(ref, page(2, 2, b, a)))
        assertNotEquals(original, toolMembership("other", page(2, 2, a, b)))
        assertThrows(DeviceControlFailure::class.java) { toolMembership(ref, page(2, 1, a)) }
    }

    @Test fun noRawInspectionOrExtraFields() {
        for (op in listOf("tools.overview", "tools.geo", "tools.logs")) {
            assertTrue(validToolRequest(op, JSONObject()))
            for (field in listOf("operation", "path", "action", "url", "args"))
                assertFalse(validToolRequest(op, JSONObject().put(field, JSONObject.NULL)))
        }
        for (op in listOf("inspectLogs", "tools.inspectLogs", "tools.rpc", "tools.logs ", "tools.exec"))
            assertFalse(validToolRequest(op, JSONObject()))
    }

    @Test fun neverCoerceConfirmationOrConnectionIdentifiers() {
        val args = JSONObject().put("view", ref).put("target", ref).put("id", "0").put("confirm", true)
        assertTrue(validToolRequest("tools.close", args))
        for (id in listOf(0, "-1", "+1", "01", "0.0", "9223372036854775808", JSONObject.NULL))
            assertFalse(validToolRequest("tools.close", args.put("id", id)))
        args.put("id", Long.MAX_VALUE.toString())
        for (confirm in listOf("true", false, 1, JSONObject.NULL))
            assertFalse(validToolRequest("tools.close", args.put("confirm", confirm)))
        args.remove("id")
        args.remove("target")
        assertFalse(validToolRequest("tools.closeAll", args))
        assertTrue(validToolRequest("tools.closeAll", args.put("confirm", true)))
    }

    @Test fun connectionPageAndRankGenerationAreStrict() {
        val args = JSONObject().put("q", "http").put("traffic", false).put("offset", 0).put("snapshot", "")
        assertTrue(validToolRequest("tools.connections", args))
        for (offset in listOf(-1, "1", 0.25, 1.0, Int.MAX_VALUE, JSONObject.NULL))
            assertFalse(validToolRequest("tools.connections", args.put("offset", offset)))
        args.put("offset", 2)
        assertFalse(validToolRequest("tools.connections", args))
        args.put("snapshot", java.util.UUID.randomUUID().toString())
        assertTrue(validToolRequest("tools.connections", args))
        assertFalse(validToolRequest("tools.connections", args.put("q", "x".repeat(181))))
        assertFalse(validToolRequest("tools.connections", args.put("q", "a\nb")))
        val rank = JSONObject().put("group", "domain").put("generation", "").put("offset", 0)
        assertTrue(validToolRequest("tools.ranking", rank))
        assertFalse(validToolRequest("tools.ranking", rank.put("offset", 96)))
        assertTrue(validToolRequest("tools.ranking", rank.put("generation", "89")))
        assertFalse(validToolRequest("tools.ranking", rank.put("action", "stop")))
    }

    @Test fun latencyIsLimitedToEightUniqueReferencesAndLocalSettings() {
        val args = JSONObject().put("source", 0).put("owner", ref).put("kind", "Group").put("offset", 0)
        fun test(ids: List<String>) = validToolRequest("tools.delay", args.put("targets", JSONArray(ids)))
        assertFalse(test(emptyList()))
        assertFalse(test(listOf(ref, ref)))
        assertFalse(test(listOf("raw node")))
        val nine = (1..9).map { it.toString().repeat(64) }
        assertFalse(test(nine))
        assertTrue(test(nine.take(8)))
        args.put("url", "https://example.invalid/")
        assertFalse(test(listOf(ref)))
    }

    @Test fun dnsLimitsResolversAndProjectsOnlyAddressOrAliasAnswers() {
        val query = JSONObject().put("view", ref).put("name", "example.org").put("type", "AAAA")
        assertTrue(validToolRequest("tools.lookup", query))
        assertFalse(validToolRequest("tools.lookup", query.put("name", "https://example.org")))
        assertFalse(validToolRequest("tools.lookup", query.put("name", "example.org").put("type", "TXT")))
        assertFalse(validToolRequest("tools.lookup", query.put("type", "A").put("resolver", "other")))
        val source = JSONObject("""{"rcode":0,"authorities":[{"data":"unrelated"}],"answers":[
            {"rtype":28,"ttl":4000000000,"data":"2001:db8::2","name":"example.org.","other":"raw"},
            {"rtype":16,"data":"private"},{"rtype":1,"data":"private"}]}""")
        val result = remoteDnsAnswers(source)
        val answers = result.getJSONArray("rows")
        assertEquals(1, answers.length())
        assertEquals(4000000000L, answers.getJSONObject(0).getLong("ttl"))
        assertFalse(answers.getJSONObject(0).has("other"))
        assertFalse(result.has("authorities"))
    }

    @Test fun connectionProjectionDropsDiagnosticsAndBindsIdentityToSession() {
        val row = JSONObject().put("id", "43").put("start", 12L).put("target", "[2001:db8::1]:443")
            .put("network", "tcp").put("process", "/path/app").put("rule", "token=example")
            .put("chain", "https://example.invalid").put("diagnostic", "untrusted").put("up", 42L)
        val safe = remoteConnection(ref, row)
        assertEquals("[2001:db8::1]:443", safe.getString("target"))
        assertEquals(42L, safe.getLong("up"))
        assertFalse(safe.has("diagnostic"))
        for (field in listOf("process", "rule", "chain")) assertEquals("[…]", safe.getString(field))
        assertNotEquals(safe.getString("ref"), remoteConnection("other", row).getString("ref"))
        row.put("target", "user@example.invalid:80")
        assertEquals("[…]", remoteConnection(ref, row).getString("target"))
    }

    @Test fun historicalTotalsUseRemoteCalendarAndOnlySelectedPeriod() {
        val data = UsageHistory(hours = mapOf(2024022823 to UsageBytes(1, 2),
            2024022900 to UsageBytes(3, 4), 2024030101 to UsageBytes(5, 6)))
        val month = remoteHistory(data, UsagePeriod.MONTH, 20240301, 1)
        assertEquals(29, month.getJSONArray("rows").length())
        assertEquals(4L, month.getLong("up"))
        assertEquals(6L, month.getLong("down"))
        val day = remoteHistory(data, UsagePeriod.DAY, 20240301, 1)
        assertEquals(24, day.getJSONArray("rows").length())
        assertEquals(3L, day.getJSONArray("rows").getJSONObject(0).getLong("up"))
        assertEquals(4L, day.getLong("down"))
    }

    @Test fun historyEditsPreserveOtherSettingsAndRejectReplays() {
        val old = UsageHistory(chart = false, hours = mapOf(2024120100 to UsageBytes(80, 12)))
        val args = JSONObject().put("view", remoteHistoryView(old)).put("confirm", true)
        val cleared = editRemoteHistory(old, "tools.historyClear", args)
        assertTrue(cleared.hours.isEmpty())
        assertFalse(cleared.chart)
        assertEquals(old.generation + 1, cleared.generation)
        assertEquals("stale", assertThrows(DeviceControlFailure::class.java) {
            editRemoteHistory(cleared, "tools.historyClear", args)
        }.code)
        val paused = editRemoteHistory(old, "tools.historyRecord", args.put("enabled", false))
        assertFalse(paused.recording)
        assertEquals(old.hours, paused.hours)
        assertEquals("invalid", assertThrows(DeviceControlFailure::class.java) {
            editRemoteHistory(old, "tools.historyRecord", args.put("confirm", "true"))
        }.code)
    }
}
