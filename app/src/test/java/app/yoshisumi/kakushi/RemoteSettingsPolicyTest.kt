package app.yoshisumi.kakushi

import java.io.File
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteSettingsPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun args(section: String, key: String, value: Any) =
        JSONObject().put("section", section).put("key", key).put("value", value)
            .put("version", "a".repeat(64)).put("confirm", true).apply {
                if (section == "ACCESS") put("offset", 0).put("search", "")
            }

    private fun edit(section: String, key: String, value: Any) =
        remoteEdit("settings.write", args(section, key, value), false)

    private fun rejected(reason: String = "invalid", action: () -> Unit) {
        val failure = assertThrows(DeviceControlFailure::class.java) { action() }
        assertEquals(reason, failure.code)
        assertNull(failure.message)
    }

    @Test fun sectionsAndKeysAreUniqueAndReadRequestsAreExact() {
        for (section in RemoteSection.entries) {
            val fields = section.fields()
            assertTrue(fields.isNotEmpty())
            assertEquals(fields.size, fields.distinctBy { it.key }.size)
            val request = JSONObject().put("section", section.name)
            if (section == RemoteSection.ACCESS) request.put("offset", 0).put("search", "")
            assertNull(remoteEdit("settings.read", request, false).field)
            rejected { remoteEdit("settings.read", request, true) }
            rejected { remoteEdit("settings.read", request.put("path", "/"), false) }
        }
    }

    @Test fun commandAndConfirmationAreRequiredWithoutCoercion() {
        fun valid() = args("NETWORK", "route", true)
        for (key in listOf("section", "key", "value", "confirm", "version")) {
            rejected { remoteEdit("settings.write", valid().apply { remove(key) }, false) }
        }
        for (value in listOf("true", false, 1, JSONObject.NULL, JSONObject()))
            rejected { remoteEdit("settings.write", valid().put("confirm", value), false) }
        for (v in listOf("a", "A".repeat(64), "0".repeat(65), "g".repeat(64), JSONObject.NULL, 1))
            rejected { remoteEdit("settings.write", valid().put("version", v), false) }
        for (op in listOf("settings.read", "settings.save", "settings.write.", "SETTINGS.WRITE", "settings.install"))
            rejected { remoteEdit(op, valid(), false) }
        rejected { remoteEdit("settings.write", valid(), true) }
        rejected { remoteEdit("settings.write", valid().put("file", "network.properties"), false) }
    }

    @Test fun securitySensitiveKeysNeverResolve() {
        for (section in RemoteSection.entries) {
            for (key in listOf("external", "control", "permission", "captureMode", "capture", "root", "su",
                "path", "controller", "secret", "yaml", "reset", "repair", "exec", "script", "privateKey",
                "dns.listen", "dns.enable.x", "sniffer.sniff.SSH.ports", "wifi_logging", "logging", "../file"))
                rejected { edit(section.name, key, true) }
        }
        rejected { edit("NETWORK", "route", JSONObject.NULL) }
        rejected { edit("LOOK", "theme", 1) }
        rejected { edit("BOOT", "boot", "true") }
        rejected { edit("CORE", "congestion", "BBR") }
        rejected { edit("GENERAL", "mode", "system") }
        rejected { edit("ACCESS", "mode", "ALLOW ") }
    }

    @Test fun scalarBoundsAndNoTypeConversions() {
        for (bad in listOf(1279, 9001, 1500.0, "1500", 1500L, true, JSONObject.NULL))
            rejected { edit("CORE", "mtu", bad) }
        for (ok in listOf(1280, 9000)) assertEquals(ok, edit("CORE", "mtu", ok).value)
        for (bad in listOf(0, 1023, 65536, "8080", 8080.0, -1)) rejected { edit("PORTS", "port", bad) }
        for (ok in listOf(1024, 65535)) assertEquals(ok, edit("PORTS", "port", ok).value)
        for (bad in listOf("false", 0, 1, "on", JSONObject(), JSONArray())) rejected { edit("DNS", "dns.enable", bad) }
        assertEquals(false, edit("DNS", "dns.enable", false).value)
        assertNull(edit("DNS", "dns.enable", JSONObject.NULL).value)
        assertEquals("JP", edit("FALLBACK", "dns.fallback-filter.geoip-code", "jp").value)
        rejected { edit("FALLBACK", "dns.fallback-filter.geoip-code", "USA") }
    }

    @Test fun compareAndSetBindsSectionSessionAndDiskGeneration() {
        val view = JSONObject().put("ipv6", true)
        val read = remoteEdit("settings.read", JSONObject().put("section", "GENERAL"), false)
        val version = read.reply(view, "17", "running").getString("version")
        val request = args("GENERAL", "ipv6", false).put("version", version)
        val change = remoteEdit("settings.write", request, false)
        change.reply(view, "17", "running")
        rejected("stale") { change.reply(view, "18", "running") }
        rejected("stale") { change.reply(view, "17", "idle") }
        rejected("stale") { change.reply(JSONObject().put("ipv6", false), "17", "running") }
        rejected("stale") {
            remoteEdit("settings.write", request.put("section", "NETWORK"), false).reply(view, "17", "running")
        }
    }

    @Test fun concealedValuesAndUnknownFieldsNeverReturn() {
        val source = JSONObject().put("yaml", "opaque").put("secret", "opaque")
            .put("hosts", JSONObject().put("opaque", "opaque"))
            .put("dns", JSONObject().put("nameserver", JSONArray().put("opaque"))
                .put("nameserver-policy", JSONObject().put("opaque", "opaque")))
            .put("sniffer", JSONObject().put("force-domain", JSONArray().put("opaque")))
        for (section in RemoteSection.entries.filter { it.isOverride }) {
            val output = section.publicOverrides(source)
            assertFalse(output.toString().contains("opaque"))
            assertFalse(output.has("yaml"))
            assertFalse(output.has("secret"))
        }
        assertTrue(RemoteSection.DNS.publicOverrides(source).getBoolean("dns.nameserver"))
        rejected("local") { RemoteSection.GENERAL.publicOverrides(source.put("mode", "opaque")) }
        rejected("local") { RemoteSection.DNS.publicOverrides(source.updatedOverride("dns.ipv6", JSONObject())) }
    }

    @Test fun preserveOtherFieldsAndDisabledSettings() {
        val old = JSONObject().put("dns", JSONObject().put("enable", false).put("nameserver", JSONArray().put("opaque")))
            .put("yaml", "opaque").put("sniffer", JSONObject().put("enable", false))
        val net = NetworkSettings()
        rejected("local") { edit("DNS", "dns.ipv6", true).mergeOverrides(old, net) }
        rejected("local") { edit("SNIFF", "sniffer.force-domain", "test").mergeOverrides(old, net) }
        val next = edit("DNS", "dns.enable", JSONObject.NULL).mergeOverrides(old, net)
        assertFalse(next.getJSONObject("dns").has("enable"))
        assertEquals(false, old.overrideValue("dns.enable"))
        assertEquals("opaque", next.getString("yaml"))
        assertEquals("opaque", next.getJSONObject("dns").getJSONArray("nameserver").getString(0))
        rejected("local") { edit("DNS", "dns.enable", true).mergeOverrides(JSONObject().put("dns", "bad"), net) }
        rejected { edit("DNS", "dns.enable", true).mergeOverrides(JSONObject().put("yaml", "a".repeat(98304)), net) }
    }

    @Test fun remoteCommunicationsFlagOnlyAppearsForConfiguredRootRouting() {
        val key = "proxyRcsVoWifi"
        assertEquals(true, edit("NETWORK", key, true).value)
        rejected { edit("NETWORK", key, "true") }
        for (mode in CaptureMode.entries) for (active in listOf(false, true)) {
            val net = NetworkSettings(captureMode = mode, routeSystemTraffic = active, proxyRcsVoWifi = true)
            val view = net.remoteNetworkView(33) { 8080 }
            assertEquals(active && mode.requiresRoot, view.has(key))
            if (mode.requiresRoot) assertFalse(view.has("route"))
            if (view.has(key)) assertTrue(view.getBoolean(key))
            val reply = JSONObject().put("restart", false).put("version", "a".repeat(64)).put("values", view)
            RemoteSection.NETWORK.checkSettingsReply(reply)
            view.remove(key)
            RemoteSection.NETWORK.checkSettingsReply(reply)
            view.put(key, 1)
            rejected { RemoteSection.NETWORK.checkSettingsReply(reply) }
        }
    }

    @Test fun remoteProxyRequiresVpnRoutingAndApi29ForBothReadsAndWrites() {
        val net = NetworkSettings(systemProxy = true)
        for ((settings, api) in listOf(
            net.copy(routeSystemTraffic = false) to 29,
            net.copy(captureMode = CaptureMode.TPROXY) to 33,
            net.copy(captureMode = CaptureMode.EBPF) to 33,
            net to 28,
        )) {
            for (saved in listOf(true, false)) {
                val current = settings.copy(systemProxy = saved)
                val view = current.remoteNetworkView(api) { 8080 }
                assertFalse(view.has("proxy"))
                assertFalse(view.showRemoteProxy())
                assertFalse(view.put("proxy", saved).showRemoteProxy())
                rejected("local") { current.remoteProxy(!saved, api, 8080) }
            }
        }
    }

    @Test fun remoteProxyPreservesDormantPreferenceAndChecksMixedPortBounds() {
        val net = NetworkSettings(systemProxy = true, metered = true)
        for (port in listOf(0, 1023, 65536)) {
            val view = net.remoteNetworkView(29) { port }
            assertFalse(view.has("proxy"))
            assertTrue(view.showRemoteProxy())
            rejected("local") { net.remoteProxy(false, 29, port) }
            rejected("local") { net.copy(systemProxy = false).remoteProxy(true, 29, port) }
        }
        for (port in listOf(1024, 65535)) {
            val view = net.remoteNetworkView(29) { port }
            assertTrue(view.showRemoteProxy())
            assertTrue(view.getBoolean("proxy"))
            val off = net.remoteProxy(false, 29, port)
            assertFalse(off.remoteNetworkView(29) { port }.getBoolean("proxy"))
            assertEquals(net, off.remoteProxy(true, 29, port))
        }
    }

    @Test fun portCollisionAndLastLocalListenerAreProtected() {
        val old = JSONObject().put("mixed-port", 8080)
        val net = NetworkSettings()
        rejected { edit("PORTS", "port", 8080).mergeOverrides(old, net) }
        val disable = edit("PORTS", "mixed-port", JSONObject.NULL)
        rejected { disable.mergeOverrides(old, net.copy(routeSystemTraffic = false)) }
        rejected { disable.mergeOverrides(old, net.copy(systemProxy = true)) }
        assertEquals(0, disable.mergeOverrides(old, net).length())
        assertEquals(8080, old.getInt("mixed-port"))
    }

    @Test fun typedListsRejectBadRangesMapsAndResolverPaths() {
        for (bad in listOf("", "[]", "\n", "file:///tmp/data", "/tmp/a", "content://provider/x", "x\u0000",
            "https://user@dns.test/x", "https:///bad", "a".repeat(32769), "字".repeat(11000), "\ud800"))
            rejected { edit("DNS", "dns.nameserver", bad) }
        val servers = edit("DNS", "dns.nameserver", "system://\n192.0.2.1\nhttps://dns.test/query\n[::1]:53")
        assertEquals(4, (servers.value as JSONArray).length())
        for (bad in listOf("a=1\na=2", "a", "=a", "a=", "a b=x", "<<=a", "a=file:///tmp/data"))
            rejected { edit("DNS", "dns.nameserver-policy", bad) }
        assertEquals(2, (edit("GENERAL", "hosts", "a=1 2\nb=3").value as JSONObject).length())
        for (bad in listOf("0", "88-80", "65536", "[]", "80-90-91"))
            rejected { edit("SNIFF", "sniffer.sniff.TLS.ports", bad) }
        assertEquals(2, (edit("SNIFF", "sniffer.sniff.TLS.ports", "443\n8443-8444").value as JSONArray).length())
        assertEquals(0, (edit("FAKE", "dns.fake-ip-filter", "[]").value as JSONArray).length())
    }

    @Test fun wifiRulesKeepLiteralSpacesAndUseExistingBounds() {
        assertEquals(listOf(" home ", "lab"), edit("WIFI", "ssids", " home \nlab").value)
        assertEquals(emptyList<String>(), edit("WIFI", "bssids", "").value)
        for (bad in listOf(" ", "<unknown ssid>", "a\n\nb", "字".repeat(11), "a\n".repeat(256) + "b"))
            rejected { edit("WIFI", "ssids", bad) }
        for (bad in listOf("02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "x"))
            rejected { edit("WIFI", "bssids", bad) }
    }

    @Test fun packageChangesFollowUidAndKeepInactiveLists() {
        val apps = listOf(AccessPackage("app.a", 10, false, true), AccessPackage("app.b", 10, true, false),
            AccessPackage("app.c", 11, false, true))
        val base = NetworkSettings(denyPackages = setOf("app.c"))
        rejected { base.remoteAccess("mode", "ALLOW", apps) }
        rejected("stale") { base.remoteAccess("ALLOW", "uninstalled", apps) }
        val allowed = base.remoteAccess("ALLOW", "app.a", apps).remoteAccess("mode", "ALLOW", apps)
        assertEquals(setOf("app.a", "app.b"), allowed.allowPackages)
        assertEquals(base.denyPackages, allowed.denyPackages)
        rejected { allowed.remoteAccess("ALLOW", "app.b", apps) }
        assertEquals(base, allowed.remoteAccess("mode", "ALL", apps).remoteAccess("ALLOW", "app.b", apps))
        for (bad in listOf("", "app.a,app.c", "app/a", "app.a\n", "a".repeat(256)))
            rejected { edit("ACCESS", "ALLOW", bad) }
    }

    @Test fun appPageRequiresBoundedSearchAndOffset() {
        fun page() = JSONObject().put("section", "ACCESS").put("search", "").put("offset", 0)
        for (bad in listOf(-1, 1, 100001, 64.0, "64", JSONObject.NULL))
            rejected { remoteEdit("settings.read", page().put("offset", bad), false) }
        for (bad in listOf("a".repeat(129), "a\n", 1, JSONObject.NULL))
            rejected { remoteEdit("settings.read", page().put("search", bad), false) }
        assertEquals(64, remoteEdit("settings.read", page().put("offset", 64), false).offset)
    }

    private fun page(offset: Int = 0, search: String = "") = remoteEdit("settings.read",
        JSONObject().put("section", "ACCESS").put("search", search).put("offset", offset), false)

    private fun JSONObject.packageNames(): List<String> = getJSONArray("apps").let { rows ->
        List(rows.length()) { rows.getJSONObject(it).getString("package") }
    }

    private fun app(
        name: String, label: String, uid: Int, system: Boolean = false, internet: Boolean = true,
        installed: Long = 1, updated: Long = 2,
    ) = RemoteAccessApp(AccessPackage(name, uid, system, internet), label, installed, updated)

    @Test fun visibilityAndMultiTermSearchMatchLocalAccess() {
        val apps = listOf(app("app.chat", "Blue Sky", 10), app("app.cloud", "Blue", 11, system = true),
            app("app.game", "Game", 12, internet = false), app("app.tools", "Tools", 13, true, false))
        val all = NetworkSettings(showOffline = true, showSystem = true, sort = AccessSort.PACKAGE)
        assertEquals(listOf("app.chat"), page().accessView(NetworkSettings(), apps).packageNames())
        assertEquals(listOf("app.chat", "app.cloud"), page().accessView(all.copy(showOffline = false), apps).packageNames())
        assertEquals(listOf("app.chat", "app.game"), page().accessView(all.copy(showSystem = false), apps).packageNames())
        assertEquals(4, page().accessView(all, apps).getInt("total"))
        assertEquals(listOf("app.chat"), page(search = "  BLUE  chAt ").accessView(all, apps).packageNames())
        assertTrue(page(search = "blue game").accessView(all, apps).packageNames().isEmpty())
    }

    @Test fun ascendingAndReverseIncludePackageTieBreakerForAllSorts() {
        val apps = listOf(app("z", "alpha", 10, installed = 1, updated = 2),
            app("b", "Alpha", 11, installed = 3, updated = 1), app("a", "Beta", 12, installed = 3, updated = 2))
        for ((sort, expected) in mapOf(
            AccessSort.NAME to listOf("b", "z", "a"), AccessSort.PACKAGE to listOf("a", "b", "z"),
            AccessSort.INSTALLED to listOf("z", "a", "b"), AccessSort.UPDATED to listOf("b", "a", "z"),
        )) {
            val settings = NetworkSettings(sort = sort)
            assertEquals(expected, page().accessView(settings, apps).packageNames())
            assertEquals(expected.reversed(), page().accessView(settings.copy(reverse = true), apps).packageNames())
        }
    }

    @Test fun paginationFollowsFilteringAndOrdering() {
        val apps = List(135) { i -> app("app.$i", "Name", i, system = i % 2 == 0, updated = i.toLong()) }
        val settings = NetworkSettings(sort = AccessSort.UPDATED, reverse = true)
        val first = page().accessView(settings, apps)
        val second = page(REMOTE_APP_PAGE).accessView(settings, apps)
        assertEquals(67, first.getInt("total"))
        assertEquals(64, first.packageNames().size)
        assertEquals(listOf("app.5", "app.3", "app.1"), second.packageNames())
        assertEquals((133 downTo 1 step 2).map { "app.$it" }, first.packageNames() + second.packageNames())
    }

    @Test fun hiddenUidPeersStaySelectedAndInvalidateOldEdits() {
        val apps = listOf(app("a", "Visible", 10), app("b", "Hidden", 10, true, false))
        val settings = NetworkSettings(allowPackages = setOf("b"))
        val view = page().accessView(settings, apps)
        assertEquals(listOf("a"), view.packageNames())
        assertTrue(view.getJSONArray("apps").getJSONObject(0).getBoolean("ALLOW"))
        assertEquals(2, view.getInt("ALLOW"))
        assertTrue(settings.remoteAccess("ALLOW", "a", apps.map { it.rule }).allowPackages.isEmpty())
        val stamp = page().reply(view, apps.accessIdentities()).getString("version")
        val edit = remoteEdit("settings.write", args("ACCESS", "ALLOW", "a").put("version", stamp), false)
        edit.reply(view, apps.reversed().accessIdentities())
        for (hidden in listOf(app("b", "Hidden", 11, true, false),
            app("b", "Hidden", 10, true, false, installed = 100))) {
            rejected("stale") { edit.reply(view, listOf(apps.first(), hidden).accessIdentities()) }
        }
    }

    @Test fun duplicatePackageKeysAreRejectedBeforeRendering() {
        val view = page().accessView(NetworkSettings(), List(2) { app("a", "Visible", 10) })
        rejected { RemoteSection.ACCESS.checkSettingsReply(page().reply(view).put("restart", false)) }
    }

    @Test fun geoOnlineHandoffKeepsLeaseUntilCancellationAndCleansUp() {
        val root = temp.newFolder().canonicalFile
        withBackupWork(root) { work ->
            val input = File(work, "input").apply { writeText("payload") }
            assertThrows(CancellationException::class.java) {
                withRemoteGeoInput<Unit>(root, input, online = true) { staged ->
                    assertEquals(root, staged.parentFile)
                    assertFalse(input.exists())
                    ProfileStaging.cleanup(root)
                    cleanupBackupWork(root)
                    assertEquals("payload", staged.readText())
                    throw CancellationException()
                }
            }
            assertFalse(root.list().orEmpty().any { it.startsWith(".composite-") })
        }
    }

    @Test fun geoOfflineUsesOriginalAndRejectsUnleasedOrLinkedPaths() {
        val root = temp.newFolder().canonicalFile
        val outside = File(root, "input").apply { writeText("outside") }
        rejected { withRemoteGeoInput(root, outside, false) { fail() } }
        withBackupWork(root) { work ->
            val input = File(work, "input")
            java.nio.file.Files.createSymbolicLink(input.toPath(), outside.toPath())
            rejected { withRemoteGeoInput(root, input, true) { fail() } }
            assertTrue(input.delete())
            assertTrue(input.createNewFile())
            rejected { withRemoteGeoInput(root, input, false) { fail() } }
            input.writeText("payload")
            withRemoteGeoInput(root, input, false) { assertEquals(input, it) }
            assertEquals("outside", outside.readText())
        }
    }

    @Test fun rulesUseLocalSubsetAndDenyFilePathsOrExecutableRules() {
        assertEquals(listOf("DOMAIN,example.org,DIRECT", "IP-CIDR,192.0.2.0/24,REJECT,no-resolve"),
            edit("RULES", "extra", "DOMAIN, example.org, DIRECT\nIP-CIDR,192.0.2.0/24,REJECT,no-resolve").value)
        assertEquals(emptyList<String>(), edit("RULES", "extra", "").value)
        for (bad in listOf("SCRIPT,x,y", "MATCH,x,DIRECT", "PROCESS-PATH,/tmp/test,REJECT",
            "DOMAIN,https://example.org,DIRECT", "DOMAIN,x,y\n".repeat(257)))
            rejected { edit("RULES", "extra", bad) }
    }

    @Test fun malformedRepliesAreRejectedBeforeUiCasts() {
        fun response(view: JSONObject) = JSONObject().put("version", "f".repeat(64))
            .put("restart", false).put("values", view)
        val core = JSONObject().put("mtu", 1500).put("close", false).put("congestion", "reno")
        RemoteSection.CORE.checkSettingsReply(response(core))
        rejected { RemoteSection.CORE.checkSettingsReply(response(core.put("mtu", "1500"))) }
        rejected { RemoteSection.ACCESS.checkSettingsReply(response(JSONObject())) }
        rejected { RemoteSection.DNS.checkSettingsReply(response(JSONObject().put("dns.nameserver", "private"))) }
        rejected { RemoteSection.GEO.checkSettingsReply(response(JSONObject().put("profile", "a"))) }
        rejected { RemoteSection.NETWORK.checkSettingsReply(response(JSONObject().put("route", JSONObject.NULL))) }
    }

    @Test fun databaseUploadRequiresExactNameAndSeparateFile() {
        fun request(name: String) = args("GEO", name, true).apply { remove("value") }
        for (name in geoFiles) {
            assertEquals(name, remoteEdit("settings.install", request(name), true).field?.key)
            rejected { remoteEdit("settings.install", request(name), false) }
            rejected { remoteEdit("settings.install", request(name).put("value", "path"), true) }
            rejected { edit("GEO", name, "path") }
        }
        for (bad in listOf("geoip.db", "../GeoSite.dat", "/ASN.mmdb", "config.yaml"))
            rejected { remoteEdit("settings.install", request(bad), true) }
    }

    private fun profileStoreWithSelection(): ProfileStore = ProfileStore(temp.root) { "Legacy" }.also { store ->
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "first", null) }
    }

    private fun readSection(name: String) = remoteEdit("settings.read", JSONObject().put("section", name), false)

    @Test fun idleRebindKeepsRuleVersionButSameCountReplacementInvalidatesIt() {
        val store = profileStoreWithSelection()
        store.setExtraRules(store.list().single(), listOf("DOMAIN,a.test,DIRECT"))
        val original = store.list().single()
        val snapshot = readSection("RULES").rulesReply(original, 1, false, 11L, 3L)
        assertFalse(snapshot.toString().contains("a.test"))
        val write = remoteEdit("settings.write", args("RULES", "extra", "DOMAIN,b.test,DIRECT")
            .put("version", snapshot.getString("version")), false)
        ProfileStore.changes.value++
        val active = store.list().single()
        write.rulesReply(active, store.extraRules(active).size, false, 11L, 3L)
        val before = ProfileStore.changes.value
        store.setExtraRules(active, listOf("DOMAIN,b.test,DIRECT")) { before == ProfileStore.changes.value }
        val updated = store.list().single()
        assertNotEquals(original.revision, updated.revision)
        assertEquals(1, store.extraRules(updated).size)
        rejected("stale") { write.rulesReply(updated, 1, false, 11L, 3L) }
    }

    @Test fun ruleSnapshotPinsSelectionActualSessionAndSettings() {
        val store = profileStoreWithSelection()
        val original = store.list().single()
        val version = readSection("RULES").rulesReply(original, 0, false, 12L, 3L).getString("version")
        val change = remoteEdit("settings.write", args("RULES", "extra", "").put("version", version), false)
        rejected("stale") { change.rulesReply(original, 0, false, 13L, 3L) }
        rejected("stale") { change.rulesReply(original, 0, true, 12L, 3L) }
        rejected("stale") { change.rulesReply(original, 0, false, 12L, 4L) }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "other", null) }
        store.select(original)
        rejected("stale") { change.rulesReply(original, 0, false, 12L, 3L) }
    }

    @Test fun geoVersionSurvivesIdleRebindAndPinsActualAlias() {
        val store = profileStoreWithSelection()
        val db = File(store.current(), "geoip.db").apply { writeText("data") }
        val kind = "Country.mmdb"
        val geo = checkNotNull(store.geoResources())
        val snapshot = readSection("GEO").geoReply(geo, false, 5L)
        assertFalse(snapshot.toString().contains(db.name))
        val install = remoteEdit("settings.install", args("GEO", kind, true).apply {
            remove("value")
            put("version", snapshot.getString("version"))
        }, true)
        ProfileStore.changes.value++
        install.geoReply(checkNotNull(store.geoResources()), false, 5L)
        rejected("stale") { install.geoReply(geo, false, 6L) }
        rejected("stale") { install.geoReply(geo.copy(generation = geo.generation + 1), false, 5L) }
        assertTrue(db.renameTo(File(store.current(), kind)))
        val changed = checkNotNull(store.geoResources())
        assertEquals(geo.installed.getValue(kind).copy(name = kind), changed.installed.getValue(kind))
        rejected("stale") { install.geoReply(changed, false, 5L) }
    }

    @Test fun phoneGeoUsesOnlySelectedDatabaseAndCanonicalKind() {
        val store = profileStoreWithSelection()
        val kind = "Country.mmdb"
        assertNull(RemoteGeoSource.selected(store, kind))
        File(store.current(), "GeoIP.MetaDB").writeText("winner")
        File(store.current(), "country.mmdb").writeText("other")
        val source = checkNotNull(RemoteGeoSource.selected(store, kind))
        rejected { RemoteGeoSource.selected(store, CONFIG) }
        rejected { RemoteGeoSource.selected(store, "GeoIP.MetaDB") }
        rejected { RemoteGeoSource.selected(store, "../Country.mmdb") }
        withBackupWork(temp.root) { dir ->
            val file = File(dir, "geo")
            rejected { source.stage(store, "ASN.mmdb", file, {}) { _, _ -> true } }
            assertFalse(file.exists())
            ProfileStore.changes.value++
            source.stage(store, kind, file, {}) { staged, operation ->
                assertEquals(kind, operation)
                assertEquals("winner", staged.readText())
                true
            }
            assertEquals("winner", file.readText())
        }
    }

    @Test fun phoneGeoRejectsReselectionAndUpdatesDuringVerification() {
        val store = profileStoreWithSelection()
        val kind = "GeoSite.dat"
        File(store.current(), kind).writeText("database")
        val original = store.list().single()
        val source = checkNotNull(RemoteGeoSource.selected(store, kind))
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "other", null) }
        store.select(original)
        withBackupWork(temp.root) { dir ->
            assertThrows(ProfileConflict::class.java) {
                source.stage(store, kind, File(dir, "old"), {}) { _, _ -> true }
            }
            val current = checkNotNull(RemoteGeoSource.selected(store, kind))
            assertThrows(ProfileConflict::class.java) {
                current.stage(store, kind, File(dir, "new"), {}) { _, _ ->
                    store.edit(original, "changed", 0)
                    true
                }
            }
        }
    }

    @Test fun phoneGeoRejectsEmptyOversizeLinksAndFailedVerification() {
        val store = profileStoreWithSelection()
        val kind = "ASN.mmdb"
        val db = File(store.current(), kind)
        assertTrue(db.createNewFile())
        rejected { RemoteGeoSource.selected(store, kind) }
        java.io.RandomAccessFile(db, "rw").use { it.setLength(REMOTE_GEO_LIMIT.toLong() + 1) }
        rejected { RemoteGeoSource.selected(store, kind) }
        db.writeText("not a database")
        val source = checkNotNull(RemoteGeoSource.selected(store, kind))
        withBackupWork(temp.root) { dir ->
            rejected { source.stage(store, kind, File(dir, "geo"), {}) { _, _ -> false } }
            assertThrows(CancellationException::class.java) {
                source.stage(store, kind, File(dir, "cancelled"), { throw CancellationException() }) { _, _ -> true }
            }
            assertFalse(File(dir, "cancelled").exists())
            assertTrue(db.delete())
            java.nio.file.Files.createSymbolicLink(db.toPath(), File(store.current(), CONFIG).toPath())
            assertThrows(IllegalArgumentException::class.java) { RemoteGeoSource.selected(store, kind) }
        }
    }
}
