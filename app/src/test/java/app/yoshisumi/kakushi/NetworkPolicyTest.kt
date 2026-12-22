package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigInteger
import java.net.InetAddress

class NetworkPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun restartOverlayLeavesBackToTheKeyboardAndPagesWithoutAReminder() {
        val overlay = RestartOverlay()
        assertFalse(overlay.handlesBack(visible = true, imeVisible = false)) // Home has no Up action.
        overlay.back = { fail("A cancelled preview must not navigate") }
        assertFalse(overlay.handlesBack(visible = false, imeVisible = false))
        assertFalse(overlay.handlesBack(visible = true, imeVisible = true))
        assertTrue(overlay.handlesBack(visible = true, imeVisible = false))
        val gesture = overlay.begin(true)
        assertTrue(overlay.end(gesture, commit = false))
        assertFalse(overlay.swiping)
        val paused = overlay.begin(true)
        overlay.cancel()
        assertFalse(overlay.end(paused, commit = true))
        assertFalse(overlay.swiping)
        overlay.heightPx = 12 // The last few pixels of the exit slide are still visible.
        assertTrue(overlay.handlesBack(visible = false, imeVisible = false))
        overlay.heightPx = 0
        assertFalse(overlay.handlesBack(visible = false, imeVisible = false))
    }

    @Test fun restartTimeoutDuringSwipeKeepsOnlyThatHandoffAndDoesNotReplay() = runBlocking {
        val state = Dashboard()
        state.servicePhase("running", 7)
        state.reminder.update(this, "applied", "changed", 0)
        val page = RestartOverlay()
        var commits = 0
        page.back = {
            assertTrue(page.pinned(state.showRestart))
            commits++
        }
        assertTrue(page.handlesBack(state.showRestart, imeVisible = false))
        val gesture = page.begin(state.showRestart)
        yield()
        assertFalse(state.showRestart)
        assertTrue(page.displayed(state.showRestart))
        assertTrue(page.handlesBack(state.showRestart, imeVisible = false))
        assertTrue(page.end(gesture, commit = true))
        assertFalse(page.end(gesture, commit = true))
        assertEquals(1, commits)
        assertFalse(page.displayed(state.showRestart))
        assertFalse(page.pinned(state.showRestart))
        state.servicePhase("checking", 7)
        state.servicePhase("running", 7)
        state.reminder.update(this, "applied", "changed", Long.MAX_VALUE)
        assertFalse(RestartOverlay().pinned(state.showRestart))
    }

    @Test fun cancelledPreviewReleasesTheBarWithoutExtendingItsTimeout() {
        val page = RestartOverlay()
        val gesture = page.begin(true)
        assertTrue(page.displayed(false))
        assertTrue(page.end(gesture, commit = false))
        assertFalse(page.displayed(false))
        page.begin(false)
        assertFalse(page.displayed(true))
        page.cancel()
        assertTrue(page.displayed(true))
    }

    @Test fun interruptedRestartPreviewConsultsOnlyTheLatestPageBackAction() {
        val page = RestartOverlay()
        page.back = { fail("Stale page action") }
        val interrupted = page.begin(true)
        val current = page.begin(true)
        assertFalse(page.end(interrupted, commit = true))
        assertTrue(page.swiping)
        var prompted = false
        page.back = { prompted = true }
        assertTrue(page.end(current, commit = true))
        assertTrue(prompted)
        assertFalse(page.swiping)
    }

    @Test fun localProxyRespectsExternalVpnDnsEvenDuringAnUplinkHandoff() {
        val vpn = Link(9, listOf("10.8.0.1:53"), vpn = true)
        val wifi = Link(1, listOf("192.0.2.53:53"))
        val cell = Link(2, listOf("[2001:db8::53]:53"), priority = 3)
        val first = chooseUplink(vpn, listOf(cell, wifi), ownTun = false)
        assertEquals(Uplink(9, vpn.dns, 1), first)
        val moved = chooseUplink(vpn, listOf(cell), ownTun = false)
        assertEquals(vpn.dns, moved.dns)
        assertTrue(moved.replaces(first))
        assertFalse(moved.copy(dns = listOf("10.8.0.2:53")).replaces(moved))
        assertFalse(chooseUplink(vpn, emptyList(), false).replaces(moved))
        assertTrue(chooseUplink(wifi, listOf(cell), false).replaces(moved))
    }

    @Test fun externalVpnKeepsLastPhysicalIdentityAcrossAnEmptyCallbackWindow() {
        val vpn = Link(9, listOf("10.8.0.1:53"), vpn = true)
        val wifi = Link(1, listOf("192.0.2.53:53"))
        val cell = Link(2, listOf("[2001:db8::53]:53"))
        var physical = listOf(wifi)
        val links = SessionUplink { chooseUplink(vpn, physical, ownTun = false) }
        val sent = mutableListOf<Pair<List<String>, Boolean>>()
        for (snapshot in listOf(listOf(wifi), emptyList(), listOf(cell), listOf(cell))) {
            physical = snapshot
            links.refresh(forceRead = true) { link, changed -> sent += link.dns to changed }
        }
        assertEquals(listOf(vpn.dns to false, vpn.dns to false, vpn.dns to true), sent)
    }

    @Test fun ownTunnelUsesOnlyPhysicalResolversAndHonorsAnActiveDefault() {
        val vpn = Link(9, listOf("$DNS4:53"), vpn = true)
        val wifi = Link(1, listOf("192.0.2.53:53"), validated = false)
        val cell = Link(2, listOf("[2001:db8::53]:53"), priority = 3)
        assertEquals(Uplink(2, cell.dns), chooseUplink(vpn, listOf(vpn, cell, wifi), true))
        assertEquals(Uplink(1, wifi.dns), chooseUplink(wifi, listOf(cell), true))
        assertEquals(Uplink(null, emptyList()), chooseUplink(vpn, listOf(vpn), true))
        assertFalse(Uplink(null, emptyList()).replaces(Uplink(2, cell.dns)))
    }

    @Test fun systemResolversRespectPlatformPrivacyAndNeverExposeFallbackServers() {
        val nameservers = listOf("192.0.2.53:53", "[2001:db8::1]:53")
        for (sdk in 24..37) {
            for (active in listOf(null, false, true)) for (server in listOf(null, "private.test")) {
                val platform = platformDns(sdk, active, server)
                // Inactive can also mean automatic DNS is still validating.
                val usePlatform = sdk >= 28
                assertEquals(usePlatform, platform != null)
                val handle = (101L shl 32) or 0xcafed00dL
                val link = Link(handle, nameservers, platform = platform)
                val field = "dnsServers"
                val msg = chooseUplink(link, emptyList(), true).dnsRequest(field)
                assertEquals(if (usePlatform) handle else 0L, msg.getLong("dnsNetwork"))
                assertEquals(if (usePlatform) 0 else 2, msg.getJSONArray(field).length())
                assertEquals(setOf(field, "dnsNetwork"), msg.keys().asSequence().toSet())
                assertFalse(msg.toString().contains("private.test"))
                val offline = Uplink(null, nameservers).dnsRequest(field)
                assertEquals(0L, offline.getLong("dnsNetwork"))
                assertEquals(0, offline.getJSONArray(field).length())
            }
        }
    }

    @Test fun platformHandleFollowsPhysicalUplinkOnlyForOurOwnTunnel() {
        val policy = PlatformDns(true, "provider.test")
        val vpn = Link(9, listOf("$DNS4:53"), vpn = true, platform = policy)
        val cell = Link(2, emptyList(), priority = 3, platform = policy)
        val wifi = Link(1, listOf("192.0.2.1:53"), validated = false, platform = policy)
        assertEquals(2L, chooseUplink(vpn, listOf(vpn, wifi, cell), true).dnsNetwork)
        assertEquals(9L, chooseUplink(vpn, listOf(cell), false).dnsNetwork)
        assertEquals(0L, chooseUplink(vpn, listOf(vpn), true).dnsNetwork)
        assertEquals(0L, chooseUplink(null, listOf(cell), true).dnsNetwork)
    }

    @Test fun independentReadersSeeNewSnapshotsAndRejectMalformedLists() {
        val file = File(temp.root, "network.properties")
        val ui = NetworkFile(file)
        val service = NetworkFile(file)
        assertTrue(service.read().routeSystemTraffic)
        val settings = NetworkSettings(mode = AccessMode.ALLOW, allowPackages = setOf("a.b", "c.d"),
            denyPackages = setOf("e.f"), showOffline = true,
            dnsHijacking = false, ipv6 = false, metered = true, reverse = true)
        ui.write(settings)
        assertEquals(settings, service.read())
        ui.write(settings.copy(allowPackages = emptySet()))
        assertTrue(service.read().packages.isEmpty())
        assertEquals(setOf("e.f"), service.read().copy(mode = AccessMode.DENY).packages)
        file.writeText(file.readLines().filterNot { it.startsWith("allowPackages=") }.joinToString("\n"))
        assertThrows(IllegalArgumentException::class.java) { service.read() }
        file.writeText("mode=ALLOW")
        assertThrows(IllegalArgumentException::class.java) { service.read() }
    }

    @Test fun legacyListsMigrateOnceAndStayIndependentAcrossModeChanges() {
        val file = File(temp.root, "network.properties")
        val store = NetworkFile(file)
        for (mode in AccessMode.entries) {
            file.writeText("""
                tun=true
                lan=true
                ipv6=false
                hijack=false
                bypass=false
                metered=true
                proxy=false
                stack=mixed
                mode=$mode
                packages=old.app
                sort=UPDATED
                reverse=true
                system=true
            """.trimIndent())
            val old = store.read()
            assertEquals(mode != AccessMode.DENY, "old.app" in old.allowPackages)
            assertEquals(mode != AccessMode.ALLOW, "old.app" in old.denyPackages)
            assertFalse(old.showOffline)
            assertEquals(AccessSort.UPDATED, old.sort)
            val edited = old.editList(AccessMode.ALLOW) { setOf("new.app") }.copy(mode = AccessMode.DENY)
            store.write(edited)
            assertEquals(old.denyPackages, store.read().packages)
            assertEquals(setOf("new.app"), store.read().copy(mode = AccessMode.ALLOW).packages)
            assertTrue(store.read().copy(mode = AccessMode.ALL).packages.isEmpty())
        }
    }

    @Test fun selfAndSharedUidNeverEnterTun() {
        val uids = mapOf("self" to 10, "shared" to 10, "other" to 20)
        for (mode in AccessMode.entries) {
            val allow = mutableListOf<String>()
            val deny = mutableListOf<String>()
            NetworkSettings(mode = mode, allowPackages = uids.keys + "missing", denyPackages = uids.keys)
                .applyAccess("self", 10, uids::get, allow::add, deny::add)
            when (mode) {
                AccessMode.ALL -> assertEquals(listOf("self"), deny)
                AccessMode.ALLOW -> assertEquals(listOf("other"), allow)
                AccessMode.DENY -> assertEquals(listOf("self", "other"), deny)
            }
            assertTrue(if (mode == AccessMode.ALLOW) deny.isEmpty() else allow.isEmpty())
        }
    }

    @Test fun emptyStaleOrRacingAllowListCannotBecomeAllowAll() {
        val uids = mapOf("shared" to 10, "removedDuringAdd" to 20)
        for (names in listOf(emptySet(), setOf("shared", "self", "missing"), setOf("removedDuringAdd"))) {
            assertThrows(EmptyAccessListException::class.java) {
                NetworkSettings(mode = AccessMode.ALLOW, allowPackages = names, denyPackages = setOf("other"))
                    .applyAccess("self", 10, uids::get, { false }, { error("mixed access modes") })
            }
        }
    }

    @Test fun systemProxyRequiresExplicitValidListenerAndTun() {
        val s = NetworkSettings(systemProxy = true)
        assertNull(NetworkSettings().proxyPort(7890))
        assertNull(s.copy(routeSystemTraffic = false).proxyPort(7890))
        for (port in listOf(-1, 0, 80, 65536)) assertNull(s.proxyPort(port))
        assertEquals(7890, s.proxyPort(7890))
    }

    private fun List<Pair<String, Int>>.routed(host: String): Boolean {
        val address = InetAddress.getByName(host).address
        return any { (ip, prefix) ->
            val network = InetAddress.getByName(ip).address
            network.size == address.size &&
                BigInteger(1, address).xor(BigInteger(1, network)).bitLength() <= address.size * 8 - prefix
        }
    }

    @Test fun bypassKeepsVirtualDnsAndPublicAddressesButSkipsPrivateRanges() {
        val routes = NetworkSettings().routes()
        for (ip in listOf(DNS4, DNS6, "172.15.255.255", "172.32.0.0", "198.18.0.1", "2001:db8::1"))
            assertTrue(ip, routes.routed(ip))
        for (ip in listOf("10.0.0.1", "127.0.0.1", "169.254.0.1", "172.16.0.0", "172.31.255.255",
            "192.168.1.1", "224.0.0.1", "fdfe:dcba:9876::3", "fe80::1", "ff02::1"))
            assertFalse(ip, routes.routed(ip))
        assertTrue(NetworkSettings(ipv6 = false).routes().none { ':' in it.first })
        assertEquals(listOf("0.0.0.0" to 0, "::" to 0), NetworkSettings(bypassLan = false).routes())
    }

    @Test fun bypassAddsOnlyTheExactFakeIpPools() {
        val pools = listOf("10.77.0.0/16", "fc00::/18", "172.31.255.128/25", "192.168.1.9/32")
        val settings = NetworkSettings(dnsHijacking = false)
        val routes = settings.routes(pools)
        assertEquals(settings.routes().size + pools.size, routes.size)
        for (ip in listOf("10.77.0.0", "10.77.255.255", "fc00::", "fc00:3fff:ffff:ffff:ffff:ffff:ffff:ffff",
            "172.31.255.128", "172.31.255.255", "192.168.1.9", DNS4, DNS6))
            assertTrue(ip, routes.routed(ip))
        for (ip in listOf("10.76.255.255", "10.78.0.0", "fc00:4000::", "fd00::1", "172.31.255.127",
            "192.168.1.8", "192.168.1.10"))
            assertFalse(ip, routes.routed(ip))
        assertEquals(routes.filter { ':' !in it.first }, settings.copy(ipv6 = false).routes(pools))
        val full = settings.copy(bypassLan = false)
        assertEquals(full.routes(), full.routes(pools))
    }

    @Test fun redundantPoolsDoNotAddRoutes() {
        val settings = NetworkSettings()
        val pools = listOf("10.77.0.0/16", "fc00::/18")
        val redundant = listOf("10.77.128.0/17", "FC00:0:0:0:0:0:0:0/18", "fc00::1/128",
            "198.18.0.0/15", "2001:db8::/32", "$DNS4/32", "$DNS6/128")
        assertEquals(settings.routes(pools), settings.routes(pools + redundant + pools))
        assertEquals(settings.routes(pools).size, settings.routes(redundant + pools).size)
    }

    @Test fun unsafeAndMalformedPoolsCannotOverrideBypass() {
        val settings = NetworkSettings()
        val rejected = listOf("0.0.0.0/0", "::/0", "0.0.0.0/1", "10.0.0.0/8", "172.16.0.0/12",
            "192.168.0.0/16", "fc00::/7", "127.1.0.0/16", "169.254.1.0/24", "fe80::/64",
            "224.1.0.0/16", "ff02::/16", "255.255.255.255/32", "::ffff:10.77.0.0/112",
            "localhost/24", "10.77.0.0.example/16", "10.77/16", "010.77.0.0/16", "10.77.0.1/16",
            "10.77.0.0/33", "10.77.0.0/-1", "10.77.0.0", "10.77.0.0/16/16", "fc00::1/18",
            "fc00::/129", "fc00::%wlan0/64", "fc00:::1/128", "fc00::1::/64", "[fc00::]/64")
        assertEquals(settings.routes(), settings.routes(rejected))
        for (route in rejected + listOf("172.19.0.0/22", "fdfe:dcba::/32")) {
            assertEquals("fake_ip_routes", assertThrows(route, CoreFailure::class.java) {
                settings.validateFakeIpRoutes(listOf(route))
            }.reason)
        }
        settings.validateFakeIpRoutes(listOf("10.77.0.0/16", "fc00::/18", "198.18.0.0/16", "28.0.0.0/8"))
        settings.copy(ipv6 = false).validateFakeIpRoutes(listOf("fc00::/7"))
        settings.copy(bypassLan = false).validateFakeIpRoutes(listOf("10.0.0.0/8"))
    }
}
