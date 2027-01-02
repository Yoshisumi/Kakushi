package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OpenWrtRemoteTest {
    private val view = controlRef("router")
    private fun status() = JSONObject().put("ok", true).put("view", view).put("phase", "idle")
        .put("up", 0).put("down", 0).put("busy", false).put("paused", false)
        .put("canStart", false).put("management", true)

    @Test fun r1UsesItsSupportedOperationsWithoutReadingPhoneSettings() = runBlocking {
        val calls = mutableListOf<String>()
        val router = checkNotNull(negotiateOpenWrt(DeviceControlStatus(status())) { op, args ->
            calls += op
            assertEquals(0, args.getInt("offset"))
            throw DeviceControlFailure("local")
        })
        assertEquals(listOf("tools.groups"), calls)
        assertTrue(router.profiles)
        assertEquals(listOf(Tool.Overview, Tool.Logs, Tool.Geo), router.tools)
        assertFalse(router.kernelChange)
        assertFalse(router.pause)
        assertFalse(router.allows("settings.read"))
        assertFalse(router.allows("profiles.subscribe"))
        assertTrue(router.allows("profiles.restore"))
        assertTrue(router.allows("tools.geo"))
    }

    @Test fun platformAndLegacyFallbackCannotGrantAccess() = runBlocking {
        for (grant in listOf(false, "true", JSONObject.NULL, null)) {
            val reply = status().put("management", grant).put("platform", "openwrt")
                .put("capabilities", JSONArray().put("openwrt.kernel"))
            val failure = runCatching {
                negotiateOpenWrt(DeviceControlStatus(reply)) { _, _ -> error("probe without grant") }
            }.exceptionOrNull()
            assertEquals("denied", (failure as? DeviceControlFailure)?.code)
        }
        assertNull(negotiateOpenWrt(DeviceControlStatus(status().put("platform", "android"))) { _, _ ->
            error("explicit platform must not be probed")
        })
        assertNull(negotiateOpenWrt(DeviceControlStatus(status())) { _, _ -> JSONObject() })
        assertNull(negotiateOpenWrt(DeviceControlStatus(status())) { _, _ -> throw DeviceControlFailure("offline") })
        for (failure in listOf("denied", "busy", "timeout")) {
            val error = runCatching {
                negotiateOpenWrt(DeviceControlStatus(status())) { _, _ -> throw DeviceControlFailure(failure) }
            }.exceptionOrNull()
            assertEquals(failure, (error as? DeviceControlFailure)?.code)
        }
    }

    @Test fun r2UsesOnlyAdvertisedCapabilitiesAndSafeKernelNames() = runBlocking {
        val reply = status().put("platform", "openwrt").put("capabilities", JSONArray(listOf(
            "openwrt.kernel", "openwrt.pause", "profiles.yaml", "tools.geo", "tools.groups", "tools.nodes",
            "tools.delay", "tools.dns", "settings.write", "unknown"
        ))).put("router", JSONObject().put("kernel", "kakusu").put("runningKernel", "concord")
            .put("kernels", JSONArray(listOf("concord", "kakusu", "../fake")))
            .put("tcp", "tproxy").put("udp", "redirect").put("lan", "true").put("capture", false))
        val idle = DeviceControlStatus(reply)
        val router = checkNotNull(negotiateOpenWrt(idle) { _, _ -> error("unexpected probe") })
        assertEquals(listOf(Tool.Groups, Tool.Geo), router.tools)
        assertFalse(router.allows("tools.dns"))
        assertFalse(router.allows("settings.write"))
        assertTrue(router.allows("tools.delay"))
        assertTrue(idle.canSetKernel("concord"))
        assertFalse(idle.canSetKernel("kakusu"))
        assertFalse(idle.canSetKernel("../fake"))
        assertFalse(idle.canPauseCapture)
        assertNull(idle.router?.runningKernel)
        assertEquals("TProxy", idle.router?.tcp)
        assertNull(idle.router?.udp)
        assertNull(idle.router?.lan)
        reply.getJSONObject("router").put("capture", true)
        assertFalse(DeviceControlStatus(reply).canSetKernel("concord"))
        val live = DeviceControlStatus(reply.put("phase", "running"))
        assertEquals("concord", live.router?.runningKernel)
        assertEquals("kakusu", live.router?.kernel)
        assertFalse(live.canSetKernel("concord"))
        assertTrue(live.canPauseCapture)
        assertFalse(DeviceControlStatus(reply.put("paused", true)).canPauseCapture)
        val partial = DeviceControlStatus(reply.put("capabilities", JSONArray().put("tools.groups")))
        assertTrue(checkNotNull(partial.openWrt).tools.isEmpty())
        assertFalse(checkNotNull(partial.openWrt).profiles)
        assertFalse(DeviceControlStatus(reply.put("capabilities", JSONArray().put("openwrt.kernel").put(1)))
            .openWrt!!.kernelChange)
    }

    private fun r2(running: Boolean) = status().put("platform", "openwrt")
        .put("phase", if (running) "running" else "idle")
        .put("capabilities", JSONArray(listOf("openwrt.kernel", "openwrt.pause")))
        .put("router", JSONObject().put("kernel", "concord").put("capture", running)
            .put("kernels", JSONArray(openWrtKernels)))

    @Test fun changesBindTheConfirmedViewAndRequireAnExactReceipt() = runBlocking {
        for (running in listOf(false, true)) {
            val edit = OpenWrtChange(view, if (running) null else "kakusu")
            val live = DeviceControlStatus(r2(running))
            assertTrue(edit.allowed(live))
            for (changed in listOf(r2(!running), r2(running).put("busy", true),
                r2(running).put("view", controlRef("next")), r2(running).put("management", false),
                r2(running).put("capabilities", JSONArray()))) {
                val stale = runCatching {
                    edit.send(DeviceControlStatus(changed)) { _, _ -> error("stale write") }
                }.exceptionOrNull()
                assertEquals("stale", (stale as? DeviceControlFailure)?.code)
            }
            val receipt = if (running) JSONObject().put("paused", true) else JSONObject().put("kernel", "kakusu")
            edit.send(live) { op, args ->
                assertEquals(if (running) "openwrt.pause" else "openwrt.kernel", op)
                assertEquals(view, args.getString("view"))
                assertEquals(true, args.get("confirm"))
                assertEquals(if (running) 2 else 3, args.length())
                if (!running) assertEquals("kakusu", args.getString("kernel"))
                receipt
            }
            val wrong = runCatching { edit.send(live) { _, _ -> receipt.put("other", 1) } }.exceptionOrNull()
            assertEquals("unconfirmed", (wrong as? DeviceControlFailure)?.code)
        }
    }

    @Test fun settingsNeverLoadGroupsOrReplayAWritingCommandWhenTheRouteChanges() = runBlocking {
        val routes = MutableStateFlow("first")
        val calls = mutableListOf<String>()
        val client = DeviceControlClient { request ->
            calls += request.getString("op")
            r2(true)
        }
        val observer = launch { client.observeRoutes(routes, groups = false) }
        try {
            withTimeout(2_000) {
                while (!client.actionsEnabled) yield()
                val rendered = checkNotNull(client.status)
                client.perform(rendered) {
                    OpenWrtChange(view).send(rendered) { op, _ ->
                        calls += op
                        awaitCancellation()
                    }
                }
                assertTrue(client.pending)
                routes.value = "second"
                while (!client.actionsEnabled || client.status === rendered) yield()
                client.perform(rendered) { error("superseded status") }
                assertEquals(listOf("status", "openwrt.pause", "status"), calls)
            }
        } finally {
            observer.cancelAndJoin()
        }
    }

    @Test fun routerNamesAndBackupsFollowTheFileAndCacheLimits() {
        for (valid in listOf("demo.yaml", "测试（测试）+ 1", "字".repeat(60), "東京 [US]"))
            assertTrue(validOpenWrtName(valid))
        for (invalid in listOf("-file", ".file", "a:b", "字".repeat(61), "abc&test", "bad\uFFFD", "x/../y"))
            assertFalse(validOpenWrtName(invalid))
        val p = ProfileInfo("1", "profile", "rev", false, null, 0, 0, 123L, null, false)
        val rows = listOf(p, p.copy(id = "2", bytes = 0, host = ""), p.copy(id = "3", bytes = 34, host = ""),
            p.copy(id = "4", bytes = YAML_LIMIT.toLong() + 1, host = ""))
        val page = RemoteProfilePage(RemoteProfileList(rows, true, 0, 0).page(0), 0, null)
        val selected = RemoteBackupSelection(page, router = true)
        assertFalse(selected.resources)
        assertEquals(setOf(rows[0].controlId(), rows[2].controlId()), selected.ids)
        selected.togglePage(page)
        selected.toggle(page, rows[1].controlId())
        assertTrue(selected.ids.isEmpty())
        selected.togglePage(page)
        selected.resources = true
        assertFalse(selected.plan().args().getBoolean("resources"))
        assertTrue(RemoteBackupSelection(page).resources)
    }

    @Test fun routerBackupCountsRecordHeadersAcrossPages() {
        val rows = List(REMOTE_PROFILE_PAGE + 1) {
            ProfileInfo("$it", "测试 $it", "rev", false, null, 0, 0, 9L shl 20, null, false)
        }
        val list = RemoteProfileList(rows, true, 0, 0)
        val first = RemoteProfilePage(list.page(0), 0, null)
        val last = RemoteProfilePage(list.page(REMOTE_PROFILE_PAGE), REMOTE_PROFILE_PAGE, first.view)
        val selection = RemoteBackupSelection(first, router = true)
        selection.toggle(first, first.rows.first().id)
        assertTrue(selection.canSave)
        selection.togglePage(last)
        assertTrue(selection.overLimit)
        assertThrows(IllegalArgumentException::class.java) { selection.plan() }
        selection.togglePage(last)
        assertEquals(1, selection.plan().count)
    }

    @Test fun automaticGroupActionHasItsOwnReferenceAndUsesTheNormalSelectionProtocol() {
        val request = DeviceControlRequest("nodes", view, controlRef("group"))
        val auto = DeviceControlRow(controlRef("auto"), "Automatic", false, true, automatic = true)
        val member = DeviceControlRow(controlRef("node"), "Automatic", true, true)
        val wire = DeviceControlPage(listOf(auto, member), 0, 2, controlRef("membership")).json()
        val page = DeviceControlPage.read(wire, request)
        assertEquals(listOf(auto, member), page.rows)
        val choice = checkNotNull(DeviceControlList(request, page).choice(page.rows.first()))
        assertEquals("select", choice.op)
        assertEquals(auto.id, choice.target)
        assertEquals(choice, DeviceControlRequest.parse(choice.json()))
        assertFalse(choice.json().has("automatic"))
    }
}
