package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ConcordStartupTest {
    @get:Rule val temp = TemporaryFolder()

    private fun rejected(text: String) = JSONObject().put("code", -32011).put("message", text)
        .put("data", JSONObject().put("kind", "rejected").put("fellBack", true)
            .put("issues", JSONArray().put(JSONObject().put("message", text))))

    private fun diagnosis(text: String) = concordRpcFailure("config.apply", rejected(text)).issue

    @Test fun geoFileAndLabelAreDifferentInTheWireFormats() {
        for ((file, label, prefix) in listOf(
            Triple("MMDB", "MMDB", "country"),
            Triple("GeoSite.dat", "GeoSite", "geosite"),
            Triple("ASN.mmdb", "ASN", "asn"),
        )) {
            assertEquals("${prefix}_download", diagnosis("can't download $file: 403 Forbidden")?.code)
            assertEquals("${prefix}_download", diagnosis("can't download $label database file: no data")?.code)
            assertEquals("${prefix}_missing", diagnosis("can't find $file: /private/test")?.code)
            assertEquals("${prefix}_invalid", diagnosis("invalid $label database file: test")?.code)
            assertEquals("${prefix}_invalid", diagnosis("$file invalid: test")?.code)
            assertEquals(StartupIssue.GEO_SAVE, diagnosis("can't save $label database file: test"))
        }
        val decode = "failed to decode geodata file: GeoSite.dat, base error: "
        assertEquals(StartupIssue.SITE_CATEGORY, diagnosis(
            "rules[0] [GEOSITE,missing,[group]] error: failed to decode geodata file: geosite.DAT, base error: code not found"))
        for (context in listOf(
            "rules[0] [GEOSITE,example,REJECT] error: ",
            "sub-rules[example][1] [GEOSITE,example,REJECT] error: ",
            "dns.nameserver-policy[0]: ", "dns.proxy-server-nameserver-policy[1]: ",
            "dns.fake-ip-filter[0] \"geosite:example\": ", "DNS FallbackGeosite[1] format error: ",
        )) {
            assertEquals(StartupIssue.SITE_CATEGORY, diagnosis("$context${decode}code not found"))
            assertEquals(StartupIssue.SITE_INVALID, diagnosis("$context${decode}invalid geodata file"))
        }
    }

    @Test fun untrustedNamesMessagesAndOtherMethodsCannotSelectGeoDiagnostics() {
        val text = "can't download GeoSite.dat: https://example.invalid/private"
        assertNull(diagnosis("unknown option: $text"))
        assertNull(diagnosis("open /private/GeoSite.dat: $text"))
        assertNull(diagnosis("can't download MMDB.example: failure"))
        assertEquals(StartupIssue.GROUP, diagnosis("proxy group[1]: $text"))
        assertEquals(StartupIssue.PROXY_PROVIDER, diagnosis("parse proxy provider $text error: example"))
        assertEquals(StartupIssue.RULE, diagnosis("rules[2] [MATCH,$text] error: proxy [test] not found"))
        assertEquals(StartupIssue.RULE, diagnosis("rules[2] [MATCH,] error: $text] error: bad rule"))
        assertEquals(StartupIssue.DNS, diagnosis("dns.nameserver[0]: $text"))
        assertEquals(StartupIssue.MODE, diagnosis("yaml: unmarshal errors: mode: invalid mode \"example\""))
        val error = rejected(text)
        assertNull(concordRpcFailure("provider.update", error).issue)
        error.put("message", "unrelated")
        assertNull(concordRpcFailure("config.apply", error).issue)
        assertNull(concordRpcFailure("config.apply", rejected(text).put("code", -32603)).issue)
        assertEquals("failed", assertThrows(CoreFailure::class.java) {
            JSONObject().put("error", text).checkedCoreResult()
        }.reason)
        assertEquals(R.string.startup_rule, serviceError("extra_rule"))
    }

    @Test fun profileResourceErrorsKeepOnlyExactCodesAcrossStartupAndStorage() {
        val store = ServiceFailure(temp.root)
        for ((code, message) in listOf(
            "concord_provider_file" to R.string.concord_provider_file,
            "concord_geo_file" to R.string.concord_geo_file,
            "concord_snapshot" to R.string.concord_snapshot,
        )) {
            val failure = assertThrows(CoreFailure::class.java) {
                JSONObject().put("error", code).put("message", "/private/test").checkedCoreResult()
            }
            assertEquals(code, failure.serviceReason)
            store.record(failure.serviceReason, 42)
            assertEquals("42:$code", File(temp.root, "service-failure").readText())
            assertEquals(message, store.reports().single().message)
            assertEquals("failed", assertThrows(CoreFailure::class.java) {
                JSONObject().put("error", "$code: /private/test").checkedCoreResult()
            }.reason)
        }
    }

    @Test fun startupCodesSurviveOnlyAsLocalEnums() {
        val store = ServiceFailure(temp.root)
        assertEquals(StartupIssue.entries.size, StartupIssue.byCode.size)
        for (issue in StartupIssue.entries) {
            val failure = CoreFailure("concord_rejected", issue)
            assertEquals(issue.code, failure.serviceReason)
            assertNull(failure.cause)
            store.record(failure.serviceReason, 43)
            assertEquals("43:${issue.code}", File(temp.root, "service-failure").readText())
            assertEquals(issue.message, store.reports().single().message)
        }
        store.record("geosite_download: /private/test", 44)
        assertEquals("44:failed", File(temp.root, "service-failure").readText())
    }

    @Test fun controlledWarningAndFaultFieldsOverrideDescriptiveText() {
        for ((code, expected) in listOf(
            "proxy_quarantined" to StartupIssue.NODE, "group_members_dropped" to StartupIssue.GROUP,
            "provider_emptied" to StartupIssue.PROXY_PROVIDER, "rule_unknown_script" to StartupIssue.RULE,
            "not_applied" to StartupIssue.DNS,
        )) {
            val warning = JSONObject().put("code", code).put("path", "dns.example")
                .put("message", "can't download MMDB: example")
            assertEquals(expected, assertThrows(CoreFailure::class.java) {
                checkConcordWarnings(JSONObject().put("warnings", JSONArray().put(warning)))
            }.issue)
        }
        for ((service, reason) in listOf("dns" to "concord_dns_listener", "tun" to "tun", "mixed" to "ports")) {
            val fault = JSONObject().put("service", service).put("message", "dns.example")
            assertEquals(reason, assertThrows(CoreFailure::class.java) {
                checkConcordState(JSONObject().put("state", "running").put("faults", JSONArray().put(fault)))
            }.reason)
        }
        for (state in listOf("""{"state":"failed"}""", """{"state":"running","faults":{}}""")) {
            assertFalse(JSONObject(state).runningWithoutFaults())
            assertEquals("concord_state", assertThrows(CoreFailure::class.java) {
                checkConcordState(JSONObject(state))
            }.reason)
        }
    }

    @Test fun providerFirstLoadAndTimeoutKeepControlFlowReasons() {
        val info = JSONObject().put("name", "private").put("vehicleType", "File")
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long) =
                JSONObject().put("providers", JSONArray().put(info))
        }
        for (kind in listOf("rule", "proxy")) {
            val providers = ConcordProviders(1)
            info.put("type", kind)
            val waiting = assertThrows(CoreFailure::class.java) { providers.await(rpc, 0) }
            assertEquals(StartupIssue.PROVIDER_TIMEOUT, waiting.issue)
            providers.event(JSONObject().put("type", "resourceUpdate").put("kind", "${kind}Provider")
                .put("phase", "failed").put("name", "private").put("error", "can't download MMDB: test"))
            val failed = assertThrows(CoreFailure::class.java) { providers.await(rpc, 0) }
            assertEquals("concord_${kind}_provider", failed.serviceReason)
        }
        val timeout = JSONObject("""{"code":-32015,"data":{"kind":"timeout"}}""")
        assertEquals(StartupIssue.APPLY_TIMEOUT, concordRpcFailure("config.apply", timeout).issue)
        assertEquals("timeout", concordRpcFailure("proxy.select", timeout).reason)
        assertEquals("timeout", rpcTimeout("config.patch").reason)
    }

    @Test fun androidStopRequiresConfiguredBeforeRestoringListeners() {
        val calls = mutableListOf<String>()
        var state = "running"
        val rpc = object : ConcordRpc {
            override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                calls += method
                if (method == "engine.start") state = "running"
                return JSONObject().put("snapshot", JSONObject().put("state", state))
            }
        }
        assertThrows(CoreFailure::class.java) { rpc.stopAndroidTun() }
        assertEquals(listOf("tun.stop", "engine.state"), calls)
        repeat(3) {
            calls.clear()
            state = "configured"
            rpc.stopAndroidTun()
            rpc.startCheckedEngine()
            assertEquals(listOf("tun.stop", "engine.state", "engine.start", "engine.state"), calls)
        }
    }

    @Test(timeout = 60_000) fun realApplySeparatesFailedAndInvalidLoopbackDownloads() {
        val binary = System.getenv("KAKUSHI_CONCORD_CHECK")
        assumeTrue(!binary.isNullOrBlank())
        val worker = Executors.newSingleThreadExecutor()
        try {
            for ((key, rule, prefix) in listOf(
                Triple("geosite", "GEOSITE,cn", "geosite"),
                Triple("mmdb", "GEOIP,CN", "country"),
                Triple("asn", "IP-ASN,13335", "asn"),
            )) {
                for ((status, issue) in listOf("404 Not Found" to "download", "200 OK" to "invalid")) {
                    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                        server.soTimeout = 8_000
                        val home = temp.newFolder()
                        File(home, CONFIG).writeText(
                            "geox-url:\n  $key: http://127.0.0.1:${server.localPort}/test\n" +
                                "rules: ['$rule,REJECT', 'MATCH,DIRECT']\n"
                        )
                        ConcordSession(ConcordProcessTest.ProcessFrames(requireNotNull(binary), home)).use { rpc ->
                            rpc.open(androidTun = false)
                            rpc.call("core.init", JSONObject().put("home", home.path).put("sdkInt", 37))
                            val served = worker.submit<Unit> {
                                server.accept().use { client ->
                                    client.soTimeout = 5_000
                                    val input = client.getInputStream().bufferedReader()
                                    while (requireNotNull(input.readLine()).isNotEmpty()) { /* headers */ }
                                    client.getOutputStream().write(
                                        "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: 3\r\n\r\nbad".toByteArray()
                                    )
                                }
                            }
                            val failure = assertThrows(CoreFailure::class.java) {
                                startConcord(rpc, Ports(0, 0, 0))
                            }
                            assertEquals("${prefix}_$issue", failure.serviceReason)
                            served.get(5, TimeUnit.SECONDS)
                            assertNotEquals("running", rpc.engineSnapshot().opt("state"))
                        }
                    }
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }
}
