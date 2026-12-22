package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DnsToolsTest {
    private fun rpc(handler: (String, JSONObject) -> JSONObject) = object : ConcordRpc {
        override fun call(method: String, params: JSONObject, timeoutMs: Long) = handler(method, params)
    }

    @Test fun acceptsServiceLabelsAndIdnButRejectsUrlsAndEmptyLabels() {
        assertEquals("_sip._tcp.example.org", dnsToolsName(" _sip._tcp.example.org. "))
        assertEquals("xn--bcher-kva.example", dnsToolsName("bücher.example"))
        for (name in listOf("", ".", "a..b", "-a.org", "a-.org", "a b", "https://example.org",
            "example.org/path", "user@example.org", "a".repeat(64), "abc.".repeat(64))) {
            assertNull(dnsToolsName(name))
        }
    }

    @Test fun queryUsesOnlyTheDefaultResolver() {
        val caps = JSONObject().put("query", true)
        val args = requireNotNull(dnsQueryArgs("example.org.", "AAAA", caps))
        assertFalse(args.has("resolver"))
        assertEquals("example.org", args.getString("name"))
        assertEquals("AAAA", args.getString("qtype"))
        assertNull(dnsQueryArgs("example.org", "ANY", caps))
        assertNull(dnsQueryArgs("example.org", "A", caps.put("query", false)))
        assertNull(dnsQueryArgs("example.org", "A", caps.put("query", true).put("error", "offline")))
    }

    private fun running() = Dashboard().apply { servicePhase("running", 1) }
    private fun caps() = JSONObject().put("query", true)
    private fun DnsDraft.ready(state: Dashboard) = forState(state)!!.apply {
        refresh(caps())
        edit("query.test", "SRV")
    }

    @Test fun recreationKeepsReplyWithoutSubmittingAgain() = runBlocking {
        val draft = DnsDraft(this)
        val state = running()
        val form = draft.ready(state)
        var calls = 0
        val reply = JSONObject().put("rcode", 42)
        assertTrue(draft.submit(state, form, DNS_QUERY) { _, args ->
            calls++
            assertFalse(args.has("resolver"))
            reply
        })
        state.phase = "checking"
        assertNull(draft.forState(state))
        state.servicePhase("running", 1)
        val restored = draft.forState(state)!!
        restored.refresh(caps())
        assertSame(form, restored)
        assertSame(reply, restored.result)
        assertEquals("query.test", restored.input)
        assertEquals("SRV", restored.type)
        assertEquals(1, calls)
    }

    @Test fun idleAndStoppingForgetEvenIfSessionIdStaysTheSame() = runBlocking {
        for (phase in listOf("idle", "stopping")) {
            val draft = DnsDraft(this)
            val state = running()
            val old = draft.ready(state)
            draft.submit(state, old, DNS_QUERY) { _, _ -> JSONObject() }
            state.phase = phase
            assertNull(draft.forState(state))
            assertNull(old.result)
            assertEquals("", old.input)
            state.phase = "running"
            val next = draft.forState(state)!!
            assertNotSame(old, next)
            assertEquals("", next.input)
            assertEquals("A", next.type)
        }
    }

    @Test fun lateReplyCannotEnterReplacementSessionOrResubmitOldForm() = runBlocking {
        val draft = DnsDraft(this)
        val state = running()
        val old = draft.ready(state)
        val pending = CompletableDeferred<JSONObject>()
        draft.submit(state, old, DNS_QUERY) { _, _ -> pending.await() }
        state.servicePhase("running", 2)
        pending.complete(JSONObject().put("rcode", 17))
        old.request!!.join()
        val next = draft.forState(state)!!
        assertNotSame(old, next)
        assertNull(old.result)
        assertNull(next.result)
        assertEquals("", next.input)
        assertFalse(draft.submit(state, old, DNS_QUERY) { _, _ -> error("stale") })
    }

    @Test fun busySurvivesRecreationAndDisconnectReleasesItWithoutRetry() = runBlocking {
        val draft = DnsDraft(this)
        val state = running()
        val form = draft.ready(state)
        val pending = CompletableDeferred<JSONObject>()
        assertTrue(draft.submit(state, form, DNS_QUERY) { _, _ -> pending.await() })
        val restored = draft.forState(state)!!
        assertTrue(restored.busy)
        assertFalse(draft.submit(state, restored, DNS_QUERY) { _, _ -> error("duplicate") })
        state.phase = "checking"
        pending.complete(JSONObject().put("error", "offline"))
        form.request!!.join()
        state.phase = "running"
        assertFalse(restored.busy)
        assertEquals("offline", restored.result!!.getString("error"))
        draft.submit(state, restored, DNS_QUERY) { _, _ -> awaitCancellation() }
        restored.request!!.cancelAndJoin()
        assertFalse(restored.busy)
        assertNull(restored.result)
    }

    @Test fun failedRefreshPreservesReplyUntilSupportIsKnown() = runBlocking {
        val draft = DnsDraft(this)
        val state = running()
        val form = draft.ready(state)
        val reply = JSONObject().put("rcode", 7)
        draft.submit(state, form, DNS_QUERY) { _, _ -> reply }
        form.refresh(JSONObject().put("error", "offline"))
        assertTrue(form.failed)
        assertSame(reply, form.result)
        assertFalse(draft.submit(state, form, DNS_QUERY) { _, _ -> error("unverified") })
        form.refresh(caps())
        assertFalse(form.failed)
        assertSame(reply, form.result)
        form.refresh(caps().put("query", false))
        assertNull(form.result)
    }

    @Test fun editsDiscardCompletedAndPendingResultsEvenAfterUndo() = runBlocking {
        val draft = DnsDraft(this)
        val state = running()
        val form = draft.ready(state)
        val edits = listOf<DnsDraft.Form.() -> Unit>(
            { edit(input = "other.test") }, { edit(type = "A") })
        for (change in edits) {
            draft.submit(state, form, DNS_QUERY) { _, _ -> JSONObject() }
            assertNotNull(form.result)
            form.change()
            assertNull(form.result)
            form.edit("query.test", "SRV")
            val pending = CompletableDeferred<JSONObject>()
            draft.submit(state, form, DNS_QUERY) { _, _ -> pending.await() }
            form.change()
            form.edit("query.test", "SRV")
            pending.complete(JSONObject())
            form.request!!.join()
            assertNull(form.result)
        }
    }

    @Test fun concordRejectsUnsupportedResolversBeforeRpc() {
        val unused = rpc { _, _ -> throw AssertionError("unexpected RPC") }
        val args = JSONObject().put("name", "example.org").put("qtype", "A")
        for (value in listOf("direct", "other", false, JSONObject.NULL)) {
            args.put("resolver", value)
            assertEquals("resolver", concordDns(unused, DNS_QUERY, args).getString("error"))
        }
    }

    @Test fun queryPreservesNegativeResponsesAndUnsignedTtl() {
        val core = rpc { method, args ->
            assertEquals("dns.query", method)
            assertEquals("example.org", args.getString("name"))
            assertEquals("AAAA", args.getString("qtype"))
            assertEquals(2, args.length())
            JSONObject("""{"rcode":3,"truncated":false,"answers":[],"additionals":[],
                "authorities":[{"name":"org.","rtype":6,"ttl":4294967295,"data":"ns.example."}]}""")
        }
        val args = JSONObject().put("name", "example.org.").put("qtype", "AAAA").put("extra", true)
        val result = concordDns(core, DNS_QUERY, args)
        assertEquals(3, result.getInt("rcode"))
        assertEquals(4294967295L, result.getJSONArray("authorities").getJSONObject(0).getLong("ttl"))
        assertEquals(3, concordDns(core, DNS_QUERY, args.put("resolver", "default")).getInt("rcode"))
    }

    @Test fun capabilitiesAndMaintenanceUseSeparateMethods() {
        val calls = mutableListOf<String>()
        val core = rpc { method, params ->
            calls += method
            if (method == "core.stats") {
                assertEquals("detail", params.getString("view"))
                JSONObject("""{"dns":{"fakeIpV6":{"used":0}}}""")
            } else {
                assertEquals(0, params.length())
                JSONObject()
            }
        }
        val caps = concordDns(core, DNS_CAPABILITIES, JSONObject())
        assertTrue(caps.getBoolean("fakeIp"))
        assertFalse(caps.has("direct"))
        for (action in listOf(DNS_CLEAR, DNS_FLUSH)) {
            assertFalse(concordDns(core, action, JSONObject()).has("error"))
        }
        assertEquals(listOf("core.stats", "dns.clearCache", "dns.flushFakeIp"), calls)
        val noPool = rpc { _, _ -> JSONObject("""{"dns":{"fakeIpV4":null}}""") }
        assertFalse(concordDns(noPool, DNS_CAPABILITIES, JSONObject()).getBoolean("fakeIp"))
    }

    @Test fun rejectsInvalidRequestsAndBoundsReply() {
        val unused = rpc { _, _ -> throw AssertionError("unexpected RPC") }
        val args = JSONObject().put("name", "example.org").put("qtype", "ANY")
        assertEquals("type", concordDns(unused, DNS_QUERY, args).getString("error"))
        assertEquals("request", concordDns(unused, "inspectDnsOther", args).getString("error"))
        args.put("qtype", "TXT")
        val large = rpc { _, _ ->
            JSONObject("""{"rcode":0,"truncated":false,"answers":[{"data":"${"x".repeat(85000)}"}],
                "authorities":[],"additionals":[]}""")
        }
        assertEquals("large", concordDns(large, DNS_QUERY, args).getString("error"))
        val broken = rpc { _, _ -> error("private upstream details") }
        assertEquals("dns", concordDns(broken, DNS_QUERY, args).getString("error"))
        for (reason in listOf("timeout", "offline", "unknown private details")) {
            val failure = rpc { _, _ -> throw CoreFailure(reason) }
            val reply = concordDns(failure, DNS_QUERY, args)
            assertEquals(1, reply.length())
            assertEquals(if (reason == "timeout") "timeout" else "dns", reply.getString("error"))
        }
    }
}
