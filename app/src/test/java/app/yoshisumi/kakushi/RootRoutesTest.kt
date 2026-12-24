package app.yoshisumi.kakushi

import java.io.*
import java.net.BindException
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootRoutesTest {
    @get:Rule val temp = TemporaryFolder()
    private val name = "kakushi-" + "abcd".repeat(8)
    private fun plan(
        ebpf: Boolean = true, v6: Boolean = true, access: AccessMode = AccessMode.ALLOW,
        apps: Set<Int> = setOf(12345), pools: List<String> = listOf("10.80.0.0/16", "fd10::/32"),
    ) = RoutePlan(10001, name, ebpf, v6, true, 39000, 39001, access, apps, pools)

    @Test fun onlyValidatedAppPathsCanEnterSuCommand() {
        assertTrue(RouteHost.validApk("/data/app/~~AB758==/app.yoshisumi.kakushi-a-_==/base.apk"))
        for (path in listOf("/data/app/../base.apk", "/data/app/a';exit/base.apk", "/sdcard/input/base.apk",
                "/data/app/a\nb/base.apk", "/data/app/a/base.apk\n")) assertFalse(RouteHost.validApk(path))
    }

    @Test fun rootPortsExcludeLocalListenersAndBusyUdpWithoutLeakingTcp() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { busy ->
            val blocked = busy.localPort
            val reserved = chooseRootPort(false, setOf(blocked))
            val candidates = listOf(blocked, reserved, 0).iterator()
            val selected = chooseRootPort(false, setOf(reserved)) { if (candidates.hasNext()) candidates.next() else 0 }
            assertFalse(candidates.hasNext())
            assertTrue(selected !in setOf(blocked, reserved))
            var attempts = 0
            assertThrows(BindException::class.java) {
                chooseRootPort(false, emptySet()) { attempts++; blocked }
            }
            assertEquals(8, attempts)
        }
    }

    @Test fun typedRoundTripHasSeparateChainsAndUidExemptionBeforeAppLists() {
        val bytes = ByteArrayOutputStream()
        plan().write(DataOutputStream(bytes))
        val changes = RoutePlan.read(DataInputStream(bytes.toByteArray().inputStream())).transactions()
        assertEquals(6, changes.size)
        for ((i, family) in changes.chunked(3).withIndex()) {
            val mark = family[2].apply.input
            assertTrue(mark.indexOf("--uid-owner 10001 -j RETURN") in 0 until mark.indexOf("--uid-owner 12345"))
            assertFalse(mark.contains("-F OUTPUT"))
            assertFalse(mark.contains("-F PREROUTING"))
            assertFalse(mark.contains("addrtype"))
            assertTrue(mark.startsWith("*mangle\n"))
            for (proto in listOf("tcp", "udp")) {
                val pre = mark.lines().filter { it.startsWith("-I PREROUTING -i lo -p $proto ") }
                assertEquals(2, pre.size)
                assertTrue(pre.first().contains("--on-port 39000 "))
                assertTrue(pre.last().contains("--dport 53 -j TPROXY") && pre.last().contains("--on-port 39001 "))
            }
            assertTrue(mark.contains("TPROXY --on-ip ${if (i == 0) "127.0.0.1" else "::1"} --on-port 39000"))
            assertFalse(mark.contains("-m bpf"))
            assertTrue(mark.indexOf("--set-xmark 0/0x1fe00000") in 0 until mark.indexOf("--uid-owner 10001"))
            assertTrue(mark.indexOf("-o lo -j RETURN") in 0 until mark.indexOf("--uid-owner 10001"))
            assertTrue(mark.contains("--uid-owner 0 -j RETURN"))
            assertFalse(mark.contains("--dport 53 -m owner --uid-owner 0 -j KKS"))
            assertTrue(mark.contains(if (i == 0) "-d 10.80.0.0/16" else "-d fd10::/32"))
            val remove = family[2].undo.input
            for (line in mark.lines().filter { it.startsWith("-I ") })
                assertTrue(remove.contains(line.replaceFirst("-I ", "-D ")))
        }
    }

    @Test fun plainTproxyDoesNotRequireBpfOrIPv6AndRespectsDeny() {
        val commands = plan(false, false, AccessMode.DENY).transactions()
        assertEquals(3, commands.size)
        val mark = commands.last().apply.input
        assertFalse(mark.contains("bpf"))
        assertFalse(mark.contains("::"))
        assertTrue(mark.contains("--uid-owner 12345 -j RETURN"))
    }

    @Test fun sharedTablesCanBeReloadedWithoutAccessToPrivateBpfPrograms() {
        for (ipv6 in listOf(false, true)) for (access in AccessMode.entries) {
            val changes = plan(ebpf = true, v6 = ipv6, access = access).transactions(12346)
            for (change in changes) for (cmd in listOf(change.apply, change.undo)) {
                // Even --noflush revalidates the whole table in netd's SELinux
                // domain. No domain can be required to reopen an app program.
                for (token in listOf("-m bpf", "object-pinned", "/sys/fs/bpf", "--bytecode", "setenforce"))
                    assertFalse(token, cmd.input.contains(token) || cmd.args.any { token in it })
            }
        }
    }

    @Test fun allSessionTagsKeepTheAndroidBitsAndMatchBothRouteFamilies() {
        val tags = mutableSetOf<Int>()
        for (suffix in 0..255) {
            val socket = name.dropLast(2) + suffix.toString(16).padStart(2, '0')
            val tag = captureTag(socket)
            assertNotEquals(0, tag)
            assertEquals(tag, tag and CAPTURE_MASK)
            tags.add(tag)
            val match = "0x${tag.toString(16)}/0x1fe00000"
            val plan = RoutePlan(10001, socket, true, true, true, 39000, 39001,
                AccessMode.ALL, emptySet(), emptyList())
            for (family in plan.transactions().chunked(3)) {
                assertTrue(match in family[1].apply.args)
                assertTrue(family[2].apply.input.contains("--set-xmark $match"))
                assertTrue(family[2].apply.input.contains("--tproxy-mark $match"))
            }
        }
        assertEquals(255, tags.size)
    }

    @Test fun neitherModeGuessesTheOriginOfSharedResolverSockets() {
        for (ebpf in listOf(false, true)) for (access in AccessMode.entries) {
            val rules = plan(ebpf = ebpf, access = access).transactions().last().apply.input
            for (uid in listOf(0, 1051)) {
                assertFalse(rules.contains("--dport 53 -m owner --uid-owner $uid -j KKS"))
                assertTrue(rules.contains("--uid-owner $uid -j RETURN"))
            }
            for (proto in listOf("tcp", "udp"))
                assertTrue(rules.contains("-p $proto --dport 53 -j MARK --set-xmark"))
        }
    }

    @Test fun wifiValidationStaysOnItsSelectedNetworkBeforeAnyCaptureDecision() {
        for (bpf in listOf(false, true)) for (mode in AccessMode.entries) for (resolver in listOf(0, 39001)) {
            val plan = RoutePlan(10001, name, bpf, true, false, 39000, resolver, mode,
                setOf(1000, 1073, 12345), emptyList())
            val tables = plan.transactions(portal = 12346).map { it.apply.input }.filter { it.startsWith("*mangle") }
            assertEquals(2, tables.size)
            for (table in tables) {
                val firstCapture = table.lines().indexOfFirst { it.endsWith(" -j KKS${name.takeLast(12)}R") }
                assertTrue(firstCapture > 0)
                val guards = table.lines().take(firstCapture)
                for (uid in listOf(1010, 1014, 1073, 12346))
                    assertTrue(guards.any { it.endsWith("-m owner --uid-owner $uid -j RETURN") })
                for (bit in listOf("0x10000", "0x20000"))
                    assertTrue(guards.any { it.endsWith("--uid-owner 1000 -m mark --mark $bit/$bit -j RETURN") })
                for (proto in listOf("tcp", "udp")) {
                    assertTrue(guards.any { it.endsWith("-p $proto -m multiport --dports 53,853 -m owner --uid-owner 1000 -j RETURN") })
                    assertTrue(guards.any { it.endsWith("-p $proto -m multiport --dports 80,443,853 -m mark --mark 0xf0000/0xf0000 -j RETURN") })
                }
            }
        }
    }

    // Replay OUTPUT decisions for a non-loopback route. test-route-host.py
    // covers admission at the socket after the destination chain.
    private fun replay(table: String): (Int, Int, Int, String) -> Boolean {
        val chain = "KKS${name.takeLast(12)}"
        val rules = table.lines().filter { it.startsWith("-A $chain ") }.map { it.split(' ') }
        return fun(owner: Int, mark: Int, port: Int, proto: String): Boolean {
            for (rule in rules) {
                fun arg(flag: String) = rule.indexOf(flag).takeIf { it >= 0 }?.let { rule[it + 1] }
                if (arg("-o") == "lo" || arg("-j") == "MARK") continue
                if (arg("--uid-owner")?.toInt()?.let { it != owner } == true) continue
                if (arg("-p")?.let { it != proto } == true) continue
                val ports = arg("--dports") ?: arg("--dport")
                if (ports != null && port.toString() !in ports.split(',')) continue
                val mask = arg("--mark")
                if (mask != null) {
                    val (bits, selected) = mask.split('/').map { Integer.decode(it) }
                    if (mark and selected != bits) continue
                }
                return when (arg("-j") ?: arg("-g")) {
                    "${chain}R" -> true
                    "RETURN" -> false
                    else -> error("unexpected action")
                }
            }
            return false
        }
    }

    @Test fun systemAndAppPacketsFollowDifferentPathsBeforeSocketClassification() {
        val plan = plan(access = AccessMode.ALL)
        for (table in plan.transactions(portal = 12346).map { it.apply.input }.filter { it.startsWith("*mangle") }) {
            val reachesClassifier = replay(table)
            for (proto in listOf("tcp", "udp")) {
                for (port in listOf(53, 80, 443, 853, 8080)) {
                    for (mark in listOf(0x10067, 0x50067, 0xe0067, 0xf0067, 0x1f0067)) {
                        for (owner in listOf(1000, 1010, 1014, 1073, 12346))
                            assertFalse(reachesClassifier(owner, mark, port, proto))
                        val protectedProbe = mark and 0xf0000 == 0xf0000 && port in listOf(80, 443, 853)
                        assertEquals(!protectedProbe, reachesClassifier(12345, mark, port, proto))
                    }
                }
                for (netd in listOf(0, 1051))
                    assertFalse(reachesClassifier(netd, 0xf0067, 53, proto))
                assertTrue(reachesClassifier(1000, 0xc0067, 8080, proto))
            }
        }
        for (bad in listOf(-1, 9999, 10001))
            assertThrows(IllegalArgumentException::class.java) { plan.transactions(portal = bad) }
    }

    @Test fun communicationExceptionsAreOptInAndRespectAppListsAndSystemProbes() {
        val sms = 12345
        for (bpf in listOf(false, true)) for (mode in AccessMode.entries)
            for (listed in listOf(setOf(12347), setOf(sms), setOf(1000), setOf(sms, 1000)))
                for (enabled in listOf(false, true)) {
                    val plan = RoutePlan(10001, name, bpf, true, true, 39000, 39001, mode, listed,
                        emptyList(), enabled, if (enabled) sms else 0)
                    val buf = ByteArrayOutputStream()
                    plan.write(DataOutputStream(buf))
                    val copy = RoutePlan.read(DataInputStream(buf.toByteArray().inputStream()))
                    val changes = copy.transactions(portal = 12346)
                    assertEquals(6, changes.size)
                    fun included(uid: Int) = mode == AccessMode.ALL ||
                        ((uid in listed) == (mode == AccessMode.ALLOW))
                    for (family in changes.chunked(3)) {
                        val rules = family.last().apply.input
                        val takes = replay(rules)
                        for (mark in listOf(0xf0087, 0xf0098, 0x1f0067)) {
                            assertEquals(enabled && included(sms), takes(sms, mark, 443, "udp"))
                            assertEquals(included(sms), takes(sms, 0xc0087, 443, "tcp"))
                            for (owner in listOf(1000, 1010, 1014, 1073, 12346, 12347, 10001))
                                assertFalse(takes(owner, mark, 443, "udp"))
                            for (port in listOf(80, 443, 853)) {
                                assertFalse(takes(sms, mark, port, "tcp"))
                                if (port != 443) assertFalse(takes(sms, mark, port, "udp"))
                            }
                            for (port in listOf(500, 4500)) {
                                assertEquals(enabled && included(1000), takes(1000, mark, port, "udp"))
                                assertFalse(takes(1000, mark, port, "tcp"))
                                assertFalse(takes(12346, mark, port, "udp"))
                            }
                            assertFalse(takes(1000, mark, 53, "udp"))
                        }
                        val exceptions = rules.lines().filter { " -g " in it }
                        val expected = listOf(sms, 1000).filter { enabled && included(it) }
                        assertEquals(expected.size, exceptions.size)
                        for (owner in expected) assertTrue(exceptions.single { " --uid-owner $owner " in it }
                            .endsWith(" -g KKS${name.takeLast(12)}R"))
                    }
                }
    }

    @Test fun missingSmsRoleDoesNotWidenTheException() {
        fun rules(sms: Int, enabled: Boolean = true) = RoutePlan(10001, name, true, true, false, 39000, 0,
            AccessMode.ALL, emptySet(), emptyList(), enabled, sms).transactions(portal = 12346).last().apply.input
        for (sms in listOf(0, 12346)) {
            val takes = replay(rules(sms))
            assertFalse(takes(12345, 0xf0087, 443, "udp"))
            assertFalse(takes(12346, 0xf0087, 443, "udp"))
            assertTrue(takes(1000, 0x10087, 4500, "udp"))
        }
        for (bad in listOf(-1, 1000, 9999, 10001, 65534))
            assertThrows(IllegalArgumentException::class.java) { rules(bad) }
        assertThrows(IllegalArgumentException::class.java) { rules(12345, false) }
    }

    @Test fun emptyAllowAndMalformedRangesNeverGenerateRules() {
        assertThrows(IllegalArgumentException::class.java) { plan(apps = emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { plan(apps = setOf(10001)) }
        assertThrows(CoreFailure::class.java) { plan(pools = listOf("10.0.0.0/8\nCOMMIT")) }
        assertThrows(CoreFailure::class.java) { plan(pools = listOf("127.0.0.0/8")) }
    }

    @Test fun rollbackAtEveryStageOnlyUndoesWhatWasInstalled() {
        val changes = plan().transactions()
        for (fail in changes.indices) {
            val called = mutableListOf<RouteCommand>()
            val lease = RouteLease(changes) { called.add(it); it !== changes[fail].apply }
            assertThrows(IllegalStateException::class.java) { lease.enable() }
            lease.close()
            assertEquals(changes.take(fail + 1).map { it.apply } + changes.take(fail).reversed().map { it.undo }, called)
        }
    }

    @Test fun roamingTransitionsAndTeardownAreIdempotent() {
        val changes = plan().transactions()
        val called = mutableListOf<RouteCommand>()
        val lease = RouteLease(changes) { called.add(it) }
        repeat(3) { lease.enable(); lease.enable(); lease.close(); lease.close() }
        assertEquals(6 * changes.size, called.size)
    }

    @Test fun retryOnlyTheFailedUndo() {
        val changes = plan().transactions()
        val counts = mutableMapOf<RouteCommand, Int>()
        val retry = changes.last().undo
        val lease = RouteLease(changes) {
            counts[it] = (counts[it] ?: 0) + 1
            it !== retry || counts[it] == 2
        }
        lease.enable()
        lease.close()
        assertEquals(2, counts.remove(retry))
        assertTrue(counts.values.all { it == 1 })
    }

    @Test fun invalidRestartDoesNotPassPreflight() {
        fun settings(n: NetworkSettings, ports: JSONObject = JSONObject()) =
            ConnectionSettings(n, CoreOptions(), ports, null, false)
        val allow = NetworkSettings(mode = AccessMode.ALLOW, allowPackages = setOf("gone", "self"))
        assertEquals("empty_access", assertThrows(CoreFailure::class.java) {
            settings(allow).checkBeforeStop(10001) { if (it == "self") 10001 else null }
        }.reason)
        settings(allow).checkBeforeStop(10001) { 10002 }
        val local = allow.copy(routeSystemTraffic = false)
        assertEquals("local", assertThrows(CoreFailure::class.java) {
            settings(local).checkBeforeStop(10001) { null }
        }.reason)
        settings(local, JSONObject().put("mixed-port", 7890)).checkBeforeStop(10001) { null }
    }

    @Test fun restartRequiresCleanHandoffAndExplicitStopAlwaysWins() = runBlocking {
        val failed = RestartTicket(11)
        failed.complete(10, true)
        failed.complete(11, false)
        failed.complete(11, true)
        assertFalse(failed.confirmed())
        val stopped = RestartTicket(12)
        stopped.cancel()
        stopped.complete(12, true)
        assertFalse(stopped.confirmed())
        val ready = RestartTicket(13)
        ready.complete(13, true)
        assertTrue(ready.confirmed())
        ready.cancel()
        assertFalse(ready.confirmed())
    }

    @Test fun delayedTargetedStopCannotCancelANewerRestart() = runBlocking {
        val ticket = RestartTicket(43)
        ticket.cancel(42)
        assertFalse(ticket.cancelled)
        ticket.complete(43, true)
        assertTrue(ticket.confirmed())
        ticket.cancel(43)
        assertFalse(ticket.confirmed())
    }

    @Test fun activityHandoffAndRebindDoNotResetOrReplayReminderTimeout() = runBlocking {
        val state = Dashboard()
        state.servicePhase("running", 7)
        val bar = state.reminder
        // The first timer is due on the next turn of the event loop. A
        // second page observing the same settings must not extend it.
        bar.update(this, "a", "b", 0)
        state.phase = "checking"
        assertTrue(bar.visible)
        state.servicePhase("running", 7)
        bar.update(this, "a", "b", Long.MAX_VALUE)
        assertTrue(bar.visible)
        yield()
        assertFalse(bar.visible)
        bar.update(this, "a", "b", Long.MAX_VALUE)
        assertFalse(bar.visible)
        bar.update(this, "a", "c", Long.MAX_VALUE)
        assertTrue(bar.visible)
        state.servicePhase("running", 8)
        assertFalse(bar.visible)
        bar.update(this, "a", "c", Long.MAX_VALUE)
        assertTrue(bar.visible)
        state.servicePhase("idle", 8)
        assertFalse(bar.visible)
    }

    @Test fun changedSettingsReplaceTimerAndRevertingDismissesImmediately() = runBlocking {
        val bar = RestartReminder()
        bar.update(this, "original", "first", 0)
        bar.update(this, "original", "second", Long.MAX_VALUE)
        yield()
        assertTrue(bar.visible)
        bar.update(this, "original", "original", Long.MAX_VALUE)
        assertFalse(bar.visible)
        bar.update(this, "original", "second", Long.MAX_VALUE)
        assertTrue(bar.visible)
        bar.clear()
        assertFalse(bar.visible)
    }

    @Test fun identicalRefreshAndRevertedRulesDoNotRequireRestart() {
        val store = ProfileStore(temp.root) { "Local" }
        val url = "https://example.org/sample"
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "test", url) }
        val initial = store.launchInputs()
        val old = store.list().single()
        store.stage("mode: rule".byteInputStream(), true) { store.refresh(old, it, url, null, "renamed", 60) }
        assertNotEquals(old.revision, store.list().single().revision)
        assertEquals(initial, store.launchInputs())
        store.setExtraRules(store.list().single(), listOf("DOMAIN,example.org,REJECT"))
        assertNotEquals(initial, store.launchInputs())
        store.setExtraRules(store.list().single(), emptyList())
        assertEquals(initial, store.launchInputs())
    }

    @Test fun identityUsesOnlyTheCurrentWifiAndPreservesWhitespaceAndPunctuation() {
        val value = "SSID: \"  x, BSSID: x  \", BSSID: AA:bb:cc:00:11:22, MAC: other"
        for (prefix in listOf("WifiInfo: ", "mWifiInfo ", "mWifiInfo: ")) {
            assertEquals("  x, BSSID: x  " to "AA:bb:cc:00:11:22", currentWifi(prefix + value))
        }
        assertNull(currentWifi("Cached $value"))
        assertEquals(null to null, currentWifi("WifiInfo: SSID: <unknown ssid>, BSSID: null, MAC: other"))
    }

    @Test fun onlyActiveSettingsChangeTheLaunchStamp() {
        val settings = NetworkSettings()
        val wifi = WifiPolicy(enabled = true, ssids = listOf("one"))
        fun stamp(n: NetworkSettings, w: WifiPolicy = wifi, mtu: Int = 1500, speeds: Boolean = false) =
            ConnectionSettings(n, CoreOptions(mtu = mtu), JSONObject(), w, speeds).stamp("rev", 37)
        assertEquals(stamp(settings), stamp(settings.copy(reverse = true, showSystem = true, denyPackages = setOf("a"))))
        assertNotEquals(stamp(settings), stamp(settings, wifi.copy(enabled = false)))
        assertNotEquals(stamp(settings), stamp(settings, wifi.copy(ssids = listOf("two"))))
        assertEquals(stamp(settings.copy(routeSystemTraffic = false)),
            stamp(settings.copy(routeSystemTraffic = false), wifi.copy(enabled = false)))
        assertNotEquals(stamp(settings), stamp(settings, speeds = true))
        assertNotEquals(stamp(settings), stamp(settings, mtu = 1370))
        val root = settings.copy(captureMode = CaptureMode.TPROXY)
        assertNotEquals(stamp(root), stamp(settings))
        assertNotEquals(stamp(root), stamp(root, wifi.copy(ssids = listOf("two"))))
        assertEquals(stamp(root, wifi.copy(bssids = listOf("11:22:33:44:55:AA"))),
            stamp(root, wifi.copy(bssids = listOf("11:22:33:44:55:aa"))))
        assertEquals(stamp(root), stamp(root.copy(allowBypass = true, metered = true), mtu = 1370))
        assertNotEquals(stamp(root), stamp(root.copy(proxyRcsVoWifi = true)))
        assertEquals(stamp(settings), stamp(settings.copy(proxyRcsVoWifi = true)))
        val local = root.copy(routeSystemTraffic = false)
        assertEquals(stamp(local), stamp(local.copy(proxyRcsVoWifi = true)))
        assertEquals(stamp(local), stamp(local.copy(captureMode = CaptureMode.VPN, ipv6 = false)))
    }

    @Test fun communicationsPreferenceDefaultsOffAndRejectsMalformedValues() {
        val file = temp.newFile()
        val network = NetworkFile(file)
        network.write(NetworkSettings(proxyRcsVoWifi = true))
        assertTrue(network.read().proxyRcsVoWifi)
        file.writeText(file.readLines().filterNot { it.startsWith("proxyRcsVoWifi=") }.joinToString("\n") + "\n")
        assertFalse(network.read().proxyRcsVoWifi)
        file.appendText("proxyRcsVoWifi=unknown\n")
        assertThrows(InvalidNetworkSettings::class.java) { network.read() }
    }

    @Test fun legacyFilesDefaultToVpnAndUnknownCaptureNeverFallsBack() {
        val file = temp.newFile()
        val network = NetworkFile(file)
        for (mode in CaptureMode.entries) {
            network.write(NetworkSettings(captureMode = mode))
            assertEquals(mode, network.read().captureMode)
            assertEquals(!mode.requiresRoot, network.read().useVpn)
        }
        file.writeText(file.readLines().filterNot { it.startsWith("capture=") }.joinToString("\n") + "\n")
        assertEquals(CaptureMode.VPN, network.read().captureMode)
        file.appendText("capture=other\n")
        assertThrows(InvalidNetworkSettings::class.java) { network.read() }
    }
}
