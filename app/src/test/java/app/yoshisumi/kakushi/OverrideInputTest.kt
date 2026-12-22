package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class OverrideInputTest {
    @Test fun portBoundsAndCollisions() {
        val taken = setOf(7890)
        for (bad in listOf("7890", "1", "65536", "0x400", "1e4", "1.5", "-1"))
            assertNull(overridePort(bad, taken))
        for (port in listOf(0, 1024, 65535)) assertEquals(port, overridePort(port.toString(), taken))
        assertTrue(validSniffPort("8080-8880"))
        assertFalse(validSniffPort("443-80"))
        assertFalse(validSniffPort("80-65536"))
    }

    @Test fun mappingsKeepUrlParametersAndIPv6() {
        val pairs = overridePairs(listOf("a.test = 192.0.2.4 2001:db8::1", "b.test = https://dns.test/query#x=y"))
        assertEquals(listOf("192.0.2.4", "2001:db8::1"), pairs["a.test"])
        assertEquals("https://dns.test/query#x=y", pairs["b.test"]?.single())
        assertThrows(IllegalArgumentException::class.java) { overridePairs(listOf("a=1", "a=2")) }
    }

    @Test fun rejectPastedListenerSettings() {
        assertTrue(validOverrideHeader("dns:\n  nameserver: [192.0.2.1]\nunified-delay: true"))
        assertFalse(validOverrideHeader("dns:\n  listen: ':53'"))
        assertFalse(validOverrideHeader("mixed-port: 7890"))
        assertFalse(validOverrideHeader("ipv6: true\nipv6: false"))
    }

    @Test fun searchUsesTranslatedLabelsSectionAndKeyButNotPrivateValues() {
        val current = JSONObject("""{"dns":{"nameserver":["private.example"]}}""")
        fun match(q: String?) = OverrideFilter(current, q, false)
            .matches("dns.nameserver", "DNS", "域名服务器")
        assertTrue(match("dNs 域名 nameserver"))
        assertTrue(match("DNS.NAMESERVER"))
        assertFalse(match("dns 私有"))
        assertFalse(match("private.example"))
        assertFalse(OverrideFilter(current, "", false).matches("reset", "高级", "重置覆写"))
        assertTrue(OverrideFilter(current, null, true).matches("reset", "高级", "重置覆写"))
    }

    @Test fun changedOnlyIncludesFalseAndEmptyListsWithoutExposingDormantFields() {
        val current = JSONObject("""{"dns":{"enable":false,"nameserver":["private.example"]},
            "sniffer":{"enable":false,"force-domain":[]},"geodata-mode":true,"ipv6":false}""")
        val filter = OverrideFilter(current, "", true)
        for (path in listOf("dns.enable", "sniffer.enable", "ipv6")) assertTrue(filter.matches(path, "", ""))
        for (path in listOf("dns.nameserver", "geodata-mode", "mode", "sniffer.force-domain"))
            assertFalse(filter.matches(path, "", ""))
        val active = OverrideFilter(current.updatedOverride("sniffer.enable", true), "", true)
        assertTrue(active.matches("sniffer.force-domain", "", ""))
        assertFalse(active.matches("geodata-mode", "", ""))
    }
}
