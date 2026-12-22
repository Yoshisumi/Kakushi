package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvCoreSettingsTest {
    @Test fun localOnlyAndSystemProxyKeepTheirLastRequiredPort() = runBlocking {
        val queue = SettingsQueue()
        val editor = OverrideQueue(queue)
        var disk = JSONObject().put("mixed-port", 7890).put("port", 7891)
        val local = NetworkSettings(routeSystemTraffic = false)
        val proxy = NetworkSettings(systemProxy = true)
        fun disable(settings: NetworkSettings) = editor.submitChecked("mixed-port", null, { disk }, { disk = it }) {
            settings.tvPortIssue(it) == null
        }
        assertFalse(disable(proxy).await())
        assertTrue(disk.has("mixed-port"))
        assertTrue(disable(local).await())
        assertFalse(disk.has("mixed-port"))
        assertEquals(R.string.net_port, proxy.tvPortIssue(disk))
        assertFalse(editor.resetChecked(editor.state.value, { disk }, { disk = it }) {
            local.tvPortIssue(it) == null
        }.await())
        assertEquals(7891, disk.getInt("port"))
        queue.flush()
    }

    @Test fun accessChecksIgnoreUninstalledAndOwnUidOnlyWhenAllowIsActive() {
        val allow = NetworkSettings(mode = AccessMode.ALLOW, allowPackages = setOf("own", "gone"))
        assertTrue(allow.tvEmptyAccess(77) { if (it == "own") 77 else null })
        assertFalse(allow.tvEmptyAccess(77) { 85 })
        assertFalse(allow.copy(mode = AccessMode.DENY).tvEmptyAccess(77) { null })
        assertFalse(allow.copy(routeSystemTraffic = false).tvEmptyAccess(77) { null })
    }

    private fun fields(values: JSONObject = JSONObject(), changedOnly: Boolean = false) =
        tvOverrideGroups(values, changedOnly).flatMap { it.fields }

    @Test fun remoteControlsShareThePhoneChoicesAndNeverOpenFreeText() {
        val groups = tvOverrideGroups(JSONObject())
        assertEquals(6, groups.map { it.id }.toSet().size)
        val all = fields()
        val expected = overrideSections.flatMap { it.second }.filter {
            it.kind in setOf(OverrideKind.Toggle, OverrideKind.Select, OverrideKind.Port, OverrideKind.Country)
        }
        assertEquals(expected, all)
        assertEquals(30, all.map { it.path }.toSet().size)
        assertEquals(setOf("mixed-port", "port", "socks-port"),
            all.filter { it.kind == OverrideKind.Port }.map { it.path }.toSet())
        assertEquals(listOf(null, "error", "warning", "debug", "silent"),
            all.single { it.path == "log-level" }.values)
        for (field in all.filter { it.kind == OverrideKind.Toggle }) {
            assertEquals(listOf(null, true, false), field.values)
        }
        for (protocol in listOf("HTTP", "TLS", "QUIC")) {
            assertEquals(protocol, all.single { it.path == "sniffer.sniff.$protocol.override-destination" }.protocol)
        }
    }

    @Test fun disabledDnsAndSniffingHideButKeepTheirOptions() {
        val values = JSONObject("""{
            "dns":{"enable":false,"ipv6":true,"fallback-filter":{"geoip-code":"CN"}},
            "clash-for-android":{"append-system-dns":true},
            "sniffer":{"enable":false,"sniff":{"QUIC":{"override-destination":false}}},
            "ipv6":false,"hosts":{"private.example":"127.0.0.1"},"yaml":"custom"
        }""")
        assertEquals(setOf("dns.enable", "sniffer.enable", "ipv6", "hosts", "yaml"),
            fields(values, true).map { it.path }.toSet())
        val restored = values.updatedOverride("dns.enable", null).updatedOverride("sniffer.enable", true)
        assertEquals(setOf("ipv6", "dns.ipv6", "dns.fallback-filter.geoip-code", "hosts", "yaml",
            "clash-for-android.append-system-dns", "sniffer.enable", "sniffer.sniff.QUIC.override-destination"),
            fields(restored, true).map { it.path }.toSet())
        assertTrue(fields(JSONObject(), true).isEmpty())
    }

    @Test fun changedListsMappingsAndYamlOnlyHaveReadOnlySummaries() {
        val values = JSONObject("""{"dns":{"nameserver":["private.example"]},"hosts":{},"yaml":"custom"}""")
        val listed = fields(values, true)
        assertEquals(setOf("dns.nameserver", "hosts", "yaml"), listed.map { it.path }.toSet())
        for (field in listed) {
            assertFalse(field.tvEditable)
            assertTrue(field.tvKnownValue(values.overrideValue(field.path)))
        }
        assertFalse(listed.single { it.path == "dns.nameserver" }.tvKnownValue("private.example"))
    }

    @Test fun keypadOnlyAcceptsBoundedAsciiValues() {
        for (mtu in listOf(1280, 1500, 9000)) assertEquals(mtu, TvCoreInput.Mtu.parse("$mtu"))
        for (bad in listOf("0", "01280", "1279", "9001", "1500 ", "+1500", "１２８０"))
            assertNull(TvCoreInput.Mtu.parse(bad))
        for (port in listOf(0, 1024, 7890, 65535)) assertEquals(port, TvCoreInput.Port.parse("$port"))
        for (bad in listOf("", "1", "1023", "65536", "-1", "1e4", " 1024", "000000"))
            assertNull(TvCoreInput.Port.parse(bad))
        assertEquals("CA", TvCoreInput.Country.parse("CA"))
        for (bad in listOf("", "U", "USA", "U1", "us", "İA")) assertNull(TvCoreInput.Country.parse(bad))
    }

    @Test fun summariesOnlyAcceptTheKnownShapeForTheirOwnField() {
        for (field in fields()) {
            assertTrue(field.tvKnownValue(null))
            for (value in field.values) assertTrue(field.tvKnownValue(value))
            assertFalse(field.tvKnownValue("private.example"))
            assertFalse(field.tvKnownValue(JSONObject().put("key", "value")))
        }
        val port = fields().single { it.path == "mixed-port" }
        assertTrue(port.tvKnownValue(7890))
        assertFalse(port.tvKnownValue("7890"))
        assertFalse(port.tvKnownValue(1023))
        assertTrue(fields().single { it.kind == OverrideKind.Country }.tvKnownValue("JP"))
    }

    @Test fun queuedPortEditsProtectOtherOverridesAndInvalidateOldReset() = runBlocking {
        val queue = SettingsQueue()
        val editor = OverrideQueue(queue)
        var disk = JSONObject("""{"port":7890,"yaml":"custom","dns":{"ipv6":false}}""")
        editor.refresh { disk }.await()
        val old = editor.state.value
        val field = fields().single { it.path == "mixed-port" }
        fun save(text: String) = editor.submit(field.path, TvCoreInput.Port.parse(text), { disk }) { disk = it }
        assertFalse(save("7890").await())
        assertTrue(save("7891").await())
        assertFalse(editor.reset(old, { disk }) { fail("stale reset") }.await())
        assertEquals("custom", disk.getString("yaml"))
        assertEquals(false, disk.overrideValue("dns.ipv6"))
        assertEquals(7891, disk.getInt(field.path))
        assertTrue(queue.changes.value > 0)
        queue.flush()
    }
}
