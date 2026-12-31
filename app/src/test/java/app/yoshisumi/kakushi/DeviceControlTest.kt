package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class DeviceControlTest {
    private val view = controlRef("test view")
    private val group = Group("Z", "first")
    private val membership = controlRef("test members")
    private val target = controlRef("test target")

    private fun profile(id: String, name: String, active: Boolean = false) =
        ProfileInfo(id, name, "revision", active, "synthetic.invalid", 60, 123, 456, null, false)

    private fun parse(json: JSONObject) = DeviceControlRequest.parse(JSONObject(json.toString()))

    @Test fun requestsHaveAnExactSchemaAndRoundTripAcrossTheWire() {
        val allowed = listOf(
            DeviceControlRequest("status"),
            DeviceControlRequest("start", view),
            DeviceControlRequest("stop", view),
            DeviceControlRequest("resume", view),
            DeviceControlRequest("profiles", view),
            DeviceControlRequest("profile", view, target = target),
            DeviceControlRequest("groups", view, offset = 64, membership = membership),
            DeviceControlRequest("nodes", view, group.controlId()),
            DeviceControlRequest("select", view, group.controlId(), target, membership = membership),
        ) + deviceControlModes.map { DeviceControlRequest("mode", view, mode = it) }
        for (command in allowed) {
            assertEquals(command, parse(command.json()))
            assertNull(parse(command.json().put("action", "inspectCloseAll")))
            assertNull(parse(command.json().put("argument", JSONObject.NULL)))
            assertEquals(command.op in listOf("groups", "nodes", "select"), command.needsGroups)
        }
        assertEquals(DeviceControlRequest("profiles", view),
            parse(DeviceControlRequest("profiles", view).json().put("offset", 0)))
    }

    @Test fun noArbitraryActionPathModeOrImplicitCoercion() {
        for (op in listOf("toggle", "inspect", "inspectNodes", "inspectCloseAll", "SELECT", "import", "read", "write"))
            assertNull(parse(DeviceControlRequest(op, view).json()))
        for (op in listOf("start", "stop", "resume", "profiles", "groups"))
            assertNull(parse(DeviceControlRequest(op).json()))
        assertNull(parse(DeviceControlRequest("mode", view, mode = "GLOBAL").json()))
        assertNull(parse(DeviceControlRequest("profile", view, target = "../config.yaml").json()))
        assertNull(parse(DeviceControlRequest("nodes", view, group.title).json()))
        assertNull(parse(DeviceControlRequest("select", view, group.controlId(), target).json()))
        assertNull(parse(DeviceControlRequest("groups", view, offset = 1).json()))
        assertNull(parse(DeviceControlRequest("stop", view).json().put("offset", 0)))
        for (offset in listOf(-1, "0", 0.5, 1L shl 35, true, JSONArray(), JSONObject.NULL)) {
            assertNull(parse(DeviceControlRequest("nodes", view, group.controlId(), membership = membership)
                .json().put("offset", offset)))
        }
    }

    @Test fun staleSessionPauseAndIdleRevisionHaveSeparateLifetimes() {
        val idle = HomeControl(7, "idle", 0, false)
        val active = profile("A", "profile", active = true)
        val before = idle.controlView(active, 3)
        assertEquals(before, idle.copy(session = 8).controlView(active, 3))
        assertNotEquals(before, idle.copy(session = 9).controlView(active, 3, lastLive = 8))
        assertNotEquals(before, idle.controlView(active.copy(revision = "new"), 3))
        assertNotEquals(before, idle.controlView(active, 4))
        assertNotEquals(before, idle.controlView(null, 3))
        val running = idle.copy(phase = "running")
        val paused = running.copy(pause = 1)
        assertNotEquals(running.controlView(null, 3), running.copy(session = 8).controlView(null, 3))
        assertNotEquals(running.controlView(null, 3), paused.controlView(null, 3))
        assertNotEquals(paused.controlView(null, 3), paused.copy(pause = 2).controlView(null, 3))
        for (op in listOf("profile", "profiles", "start")) {
            assertTrue(idle.acceptsDeviceAction(op))
            for (phase in listOf("checking", "starting", "running", "stopping"))
                assertFalse(idle.copy(phase = phase).acceptsDeviceAction(op))
        }
        for (op in listOf("mode", "select", "groups", "nodes")) {
            assertTrue(running.acceptsDeviceAction(op))
            assertFalse(idle.acceptsDeviceAction(op))
            assertFalse(running.copy(phase = "starting").acceptsDeviceAction(op))
        }
        assertFalse(running.acceptsDeviceAction("resume"))
        assertTrue(paused.acceptsDeviceAction("resume"))
        assertTrue(paused.acceptsDeviceAction("stop"))
        assertFalse(idle.acceptsDeviceAction("stop"))
        assertFalse(paused.acceptsDeviceAction("toggle"))
    }

    @Test fun responsesOnlyContainRedactedLabelsAndOpaqueReferences() {
        val unsafe = listOf("https://synthetic.invalid/example", "demo@synthetic.invalid", "demo?example",
            "password: placeholder", "token=placeholder", "Bearer example", "user\nexample", "x".repeat(80),
            "https%3A%2F%2Fsynthetic.invalid", "A\u202eB", "a\u0000b")
        val profiles = unsafe.mapIndexed { i, name -> profile("private-id-$i", name, i == 0) }
        val request = DeviceControlRequest("profiles", view)
        val payload = request.profiles(profiles).json()
        val text = payload.toString()
        for (field in listOf("synthetic", "revision", "host", "private-id", "usage", "placeholder", "minutes"))
            assertFalse(text.contains(field))
        val page = DeviceControlPage.read(payload, request)
        assertTrue(page.rows.all { it.name == "[…]" })
        assertEquals(profiles.size, page.rows.map { it.id }.distinct().size)
        assertTrue(page.rows.first().checked)
        val raw = Group(unsafe[0], unsafe[1])
        val groups = DeviceControlRequest("groups", view).groups(listOf(raw)).json()
        assertFalse(groups.toString().contains("synthetic"))
        assertEquals("[…]", groups.getJSONArray("rows").getJSONObject(0).getString("detail"))
        assertEquals("日本 01 · 東京", controlLabel("日本 01 · 東京"))
        assertNotEquals(controlRef("A", "BC"), controlRef("AB", "C"))
    }

    @Test fun groupSeparatorsSurviveBothEndsWithoutChangingTheSelectionReference() {
        val names = listOf("Music & Video", "音樂/影片", "RCS / VoWiFi", "\uD83D\uDE80 TV&Radio", "路線 #2",
            "Disney+ & Hulu", "香港 / 日本 · 自动")
        val groups = names.map { Group(it, "DIRECT") }
        val request = DeviceControlRequest("groups", view)
        val payload = request.groups(groups).json()
        val page = DeviceControlPage.read(JSONObject(payload.toString()), request)
        assertEquals(names, page.rows.map { it.name })
        assertEquals(groups.map { it.controlId() }, page.rows.map { it.id })
        assertTrue(page.rows.all { it.detail == "DIRECT" })
        assertEquals(GroupLabel("\uD83D\uDE80", "TV&Radio"), groupLabel(page.rows[3].name))
        for (name in names) assertEquals("[…]", controlLabel(name))
    }

    @Test fun combinedMediaGroupRetainsOriginalTitleAtAnyPosition() {
        val titles = listOf("爱奇艺&哔哩哔哩", "愛奇藝　&　嗶哩嗶哩", "iQIYI\u00a0/\u00a0Bilibili",
            "爱奇艺（国际） & 哔哩哔哩", "\uD83D\uDCFA 爱奇艺 & \uD83C\uDFAC 哔哩哔哩",
            "\uD83D\uDCFA 愛奇藝 / \uD83C\uDFAC 嗶哩嗶哩 #2", "\u203C\uFE0F 爱奇艺 & 哔哩哔哩")
        val request = DeviceControlRequest("groups", view)
        for (title in titles) {
            val entry = Group(title, "DIRECT")
            val others = List(3) { Group("Group $it", "DIRECT") }
            for (groups in listOf(others + entry, listOf(entry) + others)) {
                val payload = request.groups(groups).json()
                val index = groups.indexOf(entry)
                val row = DeviceControlPage.read(JSONObject(payload.toString()), request).rows[index]
                assertEquals(title, groupDisplayName(row.name, index) { "Proxy 群組 $it" })
                assertEquals(entry.controlId(), row.id)
                assertEquals("DIRECT", row.detail)
                // 0.8.5 used the strict non-group filter before sending any name.
                payload.inspectRows()[index].put("name", controlLabel(title))
                val old = DeviceControlPage.read(payload, request).rows[index]
                assertEquals("Proxy 群組 ${index + 1}", groupDisplayName(old.name, index) { "Proxy 群組 $it" })
                assertEquals(row.id, old.id)
            }
        }
    }

    @Test fun decoratedGroupPartsCannotHideSensitiveFieldsOrPaths() {
        assertHiddenGroups(listOf("爱奇艺 & \uD83C\uDFAC accessToken", "iQIYI\u00a0&\u00a0client_secret",
            "爱奇艺（国际） & https://example.invalid/list", "爱奇艺 / \uD83D\uDCFA ../file",
            "爱奇艺 & \uD83C\uDFAC", "爱奇艺 & \uD83C\uDFAC /demo", "video & Ｔｏｋｅｎ", "video＆clientSecret",
            "example.invalid／path", "a／b／c", "a / b / c", "a & /b", "a & pass\u200Bword",
            "\u2139password & Video", "爱奇艺 & \u200F哔哩哔哩", "爱奇艺 & \uD83C\uDFAC\u200E哔哩哔哩"))
    }

    @Test fun groupSeparatorsDoNotExemptUrlsPathsOrSecretsOnEitherPeer() {
        val names = listOf("https://example.invalid/a", "example.invalid/path", "//example", "/etc/file",
            "../file", "a/b/c", "a#fragment", "a&key=value", "A&token", "A / Bearer example", "A & a@b",
            "a\u202E&b", "a/\nb", "a&" + "x".repeat(32), "a/" + "字".repeat(128))
        assertHiddenGroups(names)
    }

    @Test fun groupTitlesStillMaskCompoundCredentialFieldsAndInvisibleNames() {
        assertHiddenGroups(listOf("access_token/demo", "client_secret/demo", "accessToken/demo", "clientSecret & demo",
            "refresh_token #1", "app_password/test", "\u200B\uFEFF"))
    }

    private fun assertHiddenGroups(titles: List<String>) {
        val request = DeviceControlRequest("groups", view)
        val payload = request.groups(titles.map { Group(it, "DIRECT") }).json()
        payload.inspectRows().forEachIndexed { index, row ->
            assertEquals("[…]", row.getString("name"))
            row.put("name", titles[index])
        }
        assertTrue(DeviceControlPage.read(payload, request).rows.all { it.name == "[…]" })
    }

    @Test fun profileSelectionResolvesDuplicateLabelsByRevisionAndDisablesEncryptedFiles() {
        val first = profile("first-id", "same", active = true)
        val second = profile("second-id", "same")
        val profiles = listOf(first, second, profile("third-id", "hidden").copy(encrypted = true))
        val request = DeviceControlRequest("profiles", view)
        val page = DeviceControlPage.read(request.profiles(profiles).json(), request)
        val list = DeviceControlList(request, page)
        assertNull(list.choice(page.rows[0]))
        assertNull(list.choice(page.rows[2]))
        val selected = checkNotNull(list.choice(page.rows[1]))
        assertEquals(second.controlId(), selected.target)
        assertNotEquals(second.copy(revision = "replaced").controlId(), selected.target)
        assertFalse(selected.json().toString().contains("second-id"))
    }

    @Test fun groupsKeepDeclarationOrderAndRejectReorderedPages() {
        val groups = (150 downTo 1).map { Group("g$it", "node", selectable = it != 150) } + Group("GLOBAL", "Z")
        val request = DeviceControlRequest("groups", view)
        val first = request.groups(groups)
        assertFalse(first.rows.first().enabled)
        val next = checkNotNull(DeviceControlList(request, first).adjacent(true))
        assertThrows(DeviceControlFailure::class.java) { next.groups(groups.reversed()) }
        val second = next.groups(groups.map { it.copy(selected = "new") })
        val last = checkNotNull(DeviceControlList(next, second).adjacent(true)).groups(groups)
        assertEquals(groups.map { it.title }, (first.rows + second.rows + last.rows).map { it.name })
        assertEquals(groups.size, last.next)
        assertEquals("GLOBAL", last.rows.last().name)
        assertTrue(second.rows.all { it.detail == "new" })
    }

    private fun nodes(names: List<String>, total: Int = names.size, offset: Int = 0) = JSONObject()
        .put("total", total).put("next", offset + names.size)
        .put("rows", JSONArray(names.map { JSONObject().put("name", it).put("type", "Example")
            .put("ignored", "never forward raw rows") }))
        .also { if (offset > 0 || names.size < total) it.put("membership", membership) }

    @Test fun nodePagesUseActualBinderOffsetsAndMembershipForSelection() {
        val request = DeviceControlRequest("nodes", view, group.controlId())
        val first = request.nodes(group, nodes(listOf("first", "z"), total = 5))
        val list = DeviceControlList(request, first)
        assertNull(list.choice(first.rows[0]))
        assertNull(list.adjacent(false))
        val next = checkNotNull(list.adjacent(true))
        assertEquals(2, next.offset)
        val rest = nodes(listOf("B", "A", "B"), total = 5, offset = 2)
        val page = next.nodes(group, rest)
        val second = DeviceControlList(next, DeviceControlPage.read(page.json(), next), listOf(0))
        assertNull(second.adjacent(true))
        assertEquals(0, second.adjacent(false)?.offset)
        assertEquals(listOf("B", "A", "B"), second.page.rows.map { it.name })
        assertNotEquals(second.page.rows[0].id, second.page.rows[2].id)
        val selection = checkNotNull(second.choice(second.page.rows[1]))
        assertEquals("select", selection.op)
        assertEquals(selection, parse(selection.json()))
        assertEquals("A", selection.nodes(group, rest).rows.single { it.id == selection.target }.name)
        assertFalse(page.json().toString().contains("never forward"))
        assertThrows(DeviceControlFailure::class.java) {
            selection.nodes(group, rest.put("membership", controlRef("provider swapped")))
        }
    }

    @Test fun concurrentSelectionInvalidatesSingleAndMultiPagePickers() {
        for (count in listOf(3, 258)) {
            // In the paginated case both selections are outside the first page.
            val names = List(count) { "node$it" }
            val selector = JSONObject().put("name", "Pick").put("type", "Selector")
                .put("all", JSONArray(names)).put("now", names.last())
            val records = JSONArray(names.map { JSONObject().put("name", it).put("type", "Http") })
            val inspect = ConcordInspect(object : ConcordRpc {
                override fun call(method: String, params: JSONObject, timeoutMs: Long) = when (method) {
                    "route.watch" -> JSONObject("""{"snapshot":{"epoch":1,"version":1}}""")
                    "proxy.groups" -> JSONObject().put("groups", JSONArray().put(selector)).put("nodes", records)
                    "proxy.states" -> JSONObject().put("proxies", JSONArray())
                    else -> error(method)
                }
            })
            fun current() = Group(inspect.query("inspectGroups", JSONObject()).getJSONArray("rows").getJSONObject(0))
            fun members(offset: Int) = inspect.query("inspectNodes", JSONObject().put("kind", "Group")
                .put("name", "Pick").put("offset", offset).put("refresh", true))
            val original = current()
            val request = DeviceControlRequest("nodes", view, original.controlId())
            val data = members(0)
            val page = DeviceControlPage.read(request.nodes(original, data).json(), request)
            val list = DeviceControlList(request, page)
            val choice = checkNotNull(list.choice(page.rows.first()))
            val select = checkNotNull(parse(choice.json()))
            assertEquals(page.membership, select.nodes(original, data).membership)
            selector.put("now", names[count - 2])
            val changed = current()
            val latest = members(0)
            assertNotEquals(original.selectedMember, changed.selectedMember)
            assertEquals(original.controlId(), changed.controlId())
            assertEquals(data.opt("membership"), latest.opt("membership"))
            assertEquals("stale", assertThrows(DeviceControlFailure::class.java) {
                select.nodes(changed, latest)
            }.code)
            if (count > 256) {
                val next = checkNotNull(list.adjacent(true))
                assertEquals("stale", assertThrows(DeviceControlFailure::class.java) {
                    next.nodes(changed, members(next.offset))
                }.code)
            }
            val reopened = request.nodes(changed, latest)
            assertNotEquals(page.membership, reopened.membership)
            val fresh = checkNotNull(DeviceControlList(request, reopened).choice(reopened.rows.first()))
            assertEquals(reopened.membership, fresh.nodes(changed, latest).membership)
        }
    }

    @Test fun missingSelectionIsDistinctFromTheGuardNameAndAnEmptyMember() {
        val request = DeviceControlRequest("nodes", view, group.controlId())
        val data = nodes(listOf("REJECT", "next"))
        val missing = group.copy(selected = "REJECT", selectionMissing = true)
        val page = request.nodes(missing, data)
        assertFalse(page.rows.any { it.checked })
        val choice = checkNotNull(DeviceControlList(request, page).choice(page.rows.last()))
        for (selected in listOf("REJECT", "")) {
            assertEquals("stale", assertThrows(DeviceControlFailure::class.java) {
                choice.nodes(group.copy(selected = selected), data)
            }.code)
        }
    }

    @Test fun invalidNodePagesAndReadOnlyGroupsAreRejected() {
        val request = DeviceControlRequest("nodes", view, group.controlId())
        val rows = nodes(listOf("first", "next"))
        val page = request.nodes(group, rows)
        val select = checkNotNull(DeviceControlList(request, page).choice(page.rows.last()))
        assertThrows(DeviceControlFailure::class.java) { select.nodes(group, nodes(listOf("new", "next"))) }
        assertThrows(DeviceControlFailure::class.java) { select.nodes(group.copy(selectable = false), rows) }
        assertThrows(DeviceControlFailure::class.java) { select.nodes(group.copy(title = "other"), rows) }
        assertThrows(DeviceControlFailure::class.java) { request.nodes(group, rows.put("next", 8)) }
        assertThrows(DeviceControlFailure::class.java) { request.nodes(group, nodes(emptyList(), 1)) }
        assertThrows(DeviceControlFailure::class.java) {
            request.nodes(group, nodes(listOf("one"), 2).also { it.remove("membership") })
        }
        assertThrows(DeviceControlFailure::class.java) { request.nodes(group, nodes(List(257) { "a" })) }
    }

    @Test fun pagesFitTransportEvenWithEscapedOrMultibyteLabels() {
        val request = DeviceControlRequest("nodes", view, group.controlId())
        for (name in listOf("界", "\"", "\u200b")) {
            val label = name.repeat(128)
            val page = request.nodes(group, nodes(List(256) { label }))
            val stream = ByteArrayOutputStream()
            DataOutputStream(stream).deviceFrame(page.json())
            assertTrue(stream.size() <= DEVICE_FRAME + 4)
            val frame = DataInputStream(stream.toByteArray().inputStream()).deviceFrame()
            assertEquals(256, DeviceControlPage.read(frame, request).next)
            val groups = DeviceControlRequest("groups", view).groups(List(96) { Group(label, label) })
            assertTrue(groups.json().toString().encodeToByteArray().size < 256 * 1024)
        }
    }

    @Test fun coldIpcWaitDoesNotDependOnAComposeWindowAndHonorsCancellation() = runBlocking {
        val state = Dashboard()
        val checking = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitDeviceControlState { state.phase != "checking" }
        }
        assertTrue(checking.isActive)
        state.servicePhase("idle", 12)
        withTimeout(2_000) { checking.join() }
        assertFalse(checking.isCancelled)
        assertNull(withTimeoutOrNull(100) { awaitDeviceControlState { state.running } })
    }

    @Test fun lastGroupConsumerDropsBothSnapshotsAndFailuresWithoutLosingStatus() {
        val state = Dashboard()
        state.servicePhase("running", 42)
        state.mode = "rule"
        state.up = 123
        val pages = PageVisibility(state::clearGroups)
        pages.start(false) // A settings window retains the binding.
        pages.start(true)
        state.groups = listOf(group)
        state.groupsLoaded = true
        pages.start(true) // Remote inspection overlaps a local group page.
        pages.stop(true)
        assertTrue(state.groupsLoaded)
        assertEquals(listOf(group), state.groups)
        pages.stop(true)
        assertTrue(pages.visible)
        assertFalse(state.groupsLoaded)
        assertTrue(state.groups.isEmpty())
        pages.start(true)
        state.groupsFailed = true
        pages.stop(true)
        pages.start(true)
        assertFalse(state.groupsFailed)
        assertTrue(state.running)
        assertEquals("rule", state.mode)
        assertEquals(123L, state.up)
        pages.stop(false)
        state.groups = listOf(group)
        state.groupsLoaded = true
        pages.stop(true)
        assertFalse(pages.visible)
        assertTrue(state.groups.isEmpty())
        assertFalse(state.groupsLoaded)
    }

    private fun status() = JSONObject().put("ok", true).put("phase", "idle").put("view", view)
        .put("paused", false).put("busy", false).put("canStart", true).put("up", 0).put("down", 0)

    @Test fun stopDuringStartupCanReturnDirectlyToIdleWithoutAnInferredFailure() = runBlocking {
        for (accepted in listOf(true, false)) {
            val operations = mutableListOf<String>()
            val client = DeviceControlClient { request ->
                operations.add(request.getString("op"))
                when (operations.size) {
                    1 -> status().put("phase", "starting")
                    2 -> if (accepted) JSONObject().put("ok", true)
                        else JSONObject().put("ok", false).put("error", "stale")
                    else -> status().put("view", controlRef("idle"))
                }
            }
            val screen = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
            try {
                client.apply(DeviceControlRequest("stop", view))
                assertEquals(listOf("status", "stop", "status"), operations)
                assertTrue(checkNotNull(client.status).idle)
                if (accepted) assertNull(client.message)
                else assertEquals(R.string.device_control_changed, client.message)
            } finally {
                screen.cancelAndJoin()
            }
        }
    }

    @Test fun delayedIdleAfterStopIsQuietOnManualRefresh() = runBlocking {
        checkDelayedStop(null)
    }

    @Test fun delayedIdleAfterStopIsQuietOnAutomaticRefresh() = runBlocking {
        checkDelayedStop(RemoteCommands(this), automatic = true)
    }

    @Test fun delayedIdleAfterStopIsQuietAfterObserverReplacement() = runBlocking {
        checkDelayedStop(RemoteCommands(this), replace = true)
    }

    private suspend fun CoroutineScope.checkDelayedStop(
        commands: RemoteCommands?, automatic: Boolean = false, replace: Boolean = false,
    ) {
        val calls = mutableListOf<String>()
        var phase = "starting"
        val send: suspend (JSONObject) -> JSONObject = { request ->
            val op = request.getString("op")
            calls += op
            when (op) {
                "status" -> status().put("phase", phase)
                "stop", "start" -> JSONObject().put("ok", true)
                else -> error("Unexpected request")
            }
        }
        val tick = CompletableDeferred<Unit>()
        val refreshed = CompletableDeferred<Unit>()
        var client = DeviceControlClient(commands, send)
        var window = launch(start = CoroutineStart.UNDISPATCHED) {
            client.observe {
                if (!tick.isCompleted) tick.await() else {
                    refreshed.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        try {
            client.apply(DeviceControlRequest("stop", view))
            assertEquals(listOf("status", "stop", "status"), calls)
            assertEquals("starting", client.status?.phase)
            assertNull(client.message)
            phase = "idle"
            when {
                replace -> {
                    window.cancelAndJoin()
                    client = checkNotNull(commands).client(send)
                    window = launch(start = CoroutineStart.UNDISPATCHED) { client.observe { awaitCancellation() } }
                }
                automatic -> {
                    tick.complete(Unit)
                    withTimeout(2_000) { refreshed.await() }
                }
                else -> checkNotNull(client.refresh()).join()
            }
            assertEquals(listOf("status", "stop", "status", "status"), calls)
            assertTrue(checkNotNull(client.status).idle)
            assertNull(client.message)

            // A new accepted start must still be checked after the stop settled.
            phase = "starting"
            client.apply(DeviceControlRequest("start", view))
            assertEquals("starting", client.status?.phase)
            assertNull(client.message)
            phase = "idle"
            checkNotNull(client.refresh()).join()
            assertEquals(listOf("start", "status", "status"), calls.drop(4))
            assertEquals(R.string.device_control_failed, client.message)
        } finally {
            window.cancelAndJoin()
        }
    }

    @Test fun stopSurvivesRepeatedStartingReadsAndTemporaryDisconnect() = runBlocking {
        for (commands in listOf(null, RemoteCommands(this))) {
            var reads = 0
            var stops = 0
            val client = DeviceControlClient(commands) { request ->
                when (request.getString("op")) {
                    "stop" -> JSONObject().put("ok", true).also { stops++ }
                    "status" -> when (++reads) {
                        4 -> throw java.io.IOException()
                        6, 8 -> status()
                        else -> status().put("phase", "starting")
                    }
                    else -> error("Unexpected request")
                }
            }
            val window = launch(start = CoroutineStart.UNDISPATCHED) { client.observe { awaitCancellation() } }
            try {
                client.apply(DeviceControlRequest("stop", view))
                assertEquals("starting", client.status?.phase)
                checkNotNull(client.refresh()).join()
                assertEquals("starting", client.status?.phase)
                checkNotNull(client.refresh()).join()
                assertNull(client.status)
                assertEquals(R.string.device_control_offline, client.message)
                checkNotNull(client.refresh()).join()
                assertEquals("starting", client.status?.phase)
                checkNotNull(client.refresh()).join()
                assertTrue(checkNotNull(client.status).idle)
                assertNull(client.message)

                // A later startup observed without a local command is independent.
                checkNotNull(client.refresh()).join()
                checkNotNull(client.refresh()).join()
                assertEquals(R.string.device_control_failed, client.message)
                assertEquals(8, reads)
                assertEquals(1, stops)
            } finally {
                window.cancelAndJoin()
            }
        }
    }

    @Test fun acceptedStartSupersedesStopBeforeIdleIsObserved() = runBlocking {
        for (commands in listOf(null, RemoteCommands(this))) {
            val calls = mutableListOf<String>()
            val client = DeviceControlClient(commands) { request ->
                calls += request.getString("op")
                if (calls.last() != "status") JSONObject().put("ok", true)
                else if (calls.size <= 3) status().put("phase", "starting") else status()
            }
            val window = launch(start = CoroutineStart.UNDISPATCHED) { client.observe { awaitCancellation() } }
            try {
                client.apply(DeviceControlRequest("stop", view))
                assertEquals("starting", client.status?.phase)
                client.apply(DeviceControlRequest("start", view))
                assertEquals(listOf("status", "stop", "status", "start", "status"), calls)
                assertEquals(R.string.device_control_failed, client.message)
            } finally {
                window.cancelAndJoin()
            }
        }
    }

    @Test fun observedStartupWithoutStopStillReportsFailureOnIdle() = runBlocking {
        for (commands in listOf(null, RemoteCommands(this))) {
            var reads = 0
            val client = DeviceControlClient(commands) { request ->
                assertEquals("status", request.getString("op"))
                if (++reads == 1) status().put("phase", "starting") else status()
            }
            val window = launch(start = CoroutineStart.UNDISPATCHED) { client.observe { awaitCancellation() } }
            try {
                checkNotNull(client.refresh()).join()
                assertEquals(R.string.device_control_failed, client.message)
                checkNotNull(client.refresh()).join()
                assertNull(client.message)
                assertEquals(3, reads)
            } finally {
                window.cancelAndJoin()
            }
        }
    }

    @Test fun idleAfterStartStillReportsFailureWithOrWithoutAnIntermediateStartingStatus() = runBlocking {
        for (intermediate in listOf(true, false)) {
            var reads = 0
            val client = DeviceControlClient { request ->
                when (request.getString("op")) {
                    "start" -> JSONObject().put("ok", true)
                    "status" -> if (++reads == 2 && intermediate) status().put("phase", "starting") else status()
                    else -> error("Unexpected request")
                }
            }
            val screen = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
            try {
                client.apply(DeviceControlRequest("start", view))
                if (intermediate) {
                    assertNull(client.message)
                    checkNotNull(client.refresh()).join()
                }
                assertTrue(checkNotNull(client.status).idle)
                assertEquals(R.string.device_control_failed, client.message)
            } finally {
                screen.cancelAndJoin()
            }
        }
    }

    @Test fun acceptedStartIsCheckedOnceAfterObserverReplacementEvenWhenTheFirstReadFails() = runBlocking {
        val commands = RemoteCommands(this)
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val old = commands.client { request ->
            val op = request.getString("op")
            calls += op
            if (op == "start") release.await()
            status()
        }
        val window = launch(start = CoroutineStart.UNDISPATCHED) { old.observe() }
        old.apply(DeviceControlRequest("start", view))
        window.cancelAndJoin()
        val next = commands.client { request ->
            calls += request.getString("op")
            if (calls.size == 3) throw java.io.IOException()
            status()
        }
        val read = launch(start = CoroutineStart.UNDISPATCHED) { next.observe() }
        try {
            assertEquals(listOf("status", "start"), calls)
            release.complete(Unit)
            withTimeout(2000) { while (next.message == null) yield() }
            assertNull(next.status)
            checkNotNull(next.refresh()).join()
            assertEquals(R.string.device_control_failed, next.message)
            checkNotNull(next.refresh()).join()
            assertNull(next.message)
            assertEquals(listOf("status", "start", "status", "status", "status"), calls)
        } finally {
            read.cancelAndJoin()
        }
    }

    @Test fun stopSupersedesStartupAcrossWindowsAndClearsTheExpectation() = runBlocking {
        val commands = RemoteCommands(this)
        val client = commands.client { status().put("phase", "starting") }
        val old = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
        old.cancelAndJoin()
        assertTrue(commands.startup.expectingStart)
        val calls = mutableListOf<String>()
        val next = commands.client { request ->
            calls += request.getString("op")
            if (calls.size == 1) status().put("phase", "starting") else status()
        }
        val window = launch(start = CoroutineStart.UNDISPATCHED) { next.observe() }
        try {
            next.apply(DeviceControlRequest("stop", view))
            assertEquals(listOf("status", "stop", "status"), calls)
            assertFalse(commands.startup.expectingStart)
            assertNull(next.message)
        } finally {
            window.cancelAndJoin()
        }
    }

    @Test fun offlineStatusRetriesBackOffAndResetAfterRecovery() = runBlocking {
        val waits = mutableListOf<Long>()
        val client = DeviceControlClient { request ->
            assertEquals("status", request.getString("op"))
            if (waits.size == 6 || waits.size == 8) status() else throw java.io.IOException()
        }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) {
            client.observe { ms ->
                waits.add(ms)
                if (waits.size >= 9) awaitCancellation()
            }
        }
        try {
            assertEquals(listOf(2_000L, 4_000L, 8_000L, 8_000L, 8_000L, 8_000L, 8_000L, 2_000L, 8_000L), waits)
            assertTrue(checkNotNull(client.status).canStart)
            assertNull(client.message)
            assertFalse(client.pending)
        } finally {
            screen.cancelAndJoin()
        }
    }

    @Test fun networkReplacementCancelsStaleCommandAndImmediatelyReadsStatusWithoutReplay() = runBlocking {
        val routes = MutableStateFlow("wifi")
        val commands = mutableListOf<String>()
        var released = false
        val client = DeviceControlClient { request ->
            commands.add(request.getString("op"))
            when (commands.size) {
                1 -> status()
                2 -> try { awaitCancellation() } finally { released = true }
                3 -> { assertTrue(released); throw java.io.IOException() }
                4 -> status().put("view", controlRef("new"))
                else -> error("unexpected replay")
            }
        }
        val screen = launch { client.observeRoutes(routes) }
        try {
            withTimeout(1_500) {
                while (!client.actionsEnabled) yield()
                client.apply(DeviceControlRequest("start", view))
                assertTrue(client.pending)
                routes.value = "offline"
                while (commands.size < 3) yield()
                assertNull(client.status)
                routes.value = "ethernet"
                while (!client.actionsEnabled) yield()
                assertEquals(controlRef("new"), client.status?.view)
                assertEquals(listOf("status", "start", "status", "status"), commands)
            }
        } finally {
            screen.cancelAndJoin()
        }
    }

    @Test fun lostMutationReplyOnlyRechecksStatusAfterReconnect() = runBlocking {
        val operations = mutableListOf<String>()
        val nextPoll = CompletableDeferred<Unit>()
        val recovered = CompletableDeferred<Unit>()
        var waits = 0
        val client = DeviceControlClient { request ->
            operations.add(request.getString("op"))
            if (operations.size in 2..3) throw java.io.IOException()
            status()
        }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) {
            client.observe {
                check(++waits <= 3)
                if (operations.size == 1) nextPoll.await()
                if (operations.size >= 4) {
                    recovered.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        try {
            client.apply(DeviceControlRequest("start", view))
            assertNull(client.status)
            assertFalse(client.pending)
            client.apply(DeviceControlRequest("start", view))
            nextPoll.complete(Unit)
            withTimeout(2_000) { recovered.await() }
            assertEquals(listOf("status", "start", "status", "status"), operations)
            assertNotNull(client.status)
            assertNull(client.message)
        } finally {
            screen.cancelAndJoin()
        }
    }

    @Test fun dismissingPickerCancelsPendingPageWithoutDroppingStatus() = runBlocking {
        val request = DeviceControlRequest("profiles", view)
        val page = request.profiles(List(70) { profile("p$it", "Profile $it") }).json()
        val operations = mutableListOf<String>()
        val cancelled = CompletableDeferred<Unit>()
        val client = DeviceControlClient { input ->
            operations.add(input.getString("op"))
            when {
                operations.last() == "status" -> status()
                input.optInt("offset") == 0 -> page
                else -> try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
        try {
            val current = checkNotNull(client.status)
            client.open(current)
            withTimeout(2_000) { while (client.pending) yield() }
            val list = checkNotNull(client.picker)
            assertNull(client.refresh())
            client.move(list, forward = true)
            assertTrue(client.pending)
            client.move(list, forward = true)
            client.dismissPicker()
            withTimeout(2_000) {
                cancelled.await()
                while (client.pending) yield()
            }
            assertSame(current, client.status)
            assertNull(client.picker)
            assertNull(client.message)
            assertEquals(listOf("status", "profiles", "profiles"), operations)
        } finally {
            screen.cancelAndJoin()
        }
    }

    @Test fun busyPeerDisablesActionsButCanRefreshItsRedactedStatus() = runBlocking {
        val operations = mutableListOf<String>()
        val client = DeviceControlClient { input ->
            operations.add(input.getString("op"))
            status().put("busy", operations.size == 1).put("profile", "https://synthetic.invalid/profile")
        }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
        try {
            val rendered = checkNotNull(client.status)
            assertEquals("[…]", rendered.profile)
            assertFalse(client.actionsEnabled)
            client.apply(DeviceControlRequest("start", view))
            client.open(rendered)
            checkNotNull(client.refresh()).join()
            assertTrue(client.actionsEnabled)
            client.open(rendered)
            assertEquals(listOf("status", "status"), operations)
        } finally {
            screen.cancelAndJoin()
        }
    }

    @Test fun clientDropsConflictsAndCancelsPendingWorkOnPause() = runBlocking {
        val operations = mutableListOf<String>()
        val pending = CompletableDeferred<Unit>()
        val client = DeviceControlClient { request ->
            val op = request.getString("op")
            operations.add(op)
            if (op == "start") {
                pending.complete(Unit)
                awaitCancellation()
            }
            status()
        }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
        try {
            assertTrue(checkNotNull(client.status).canStart)
            client.apply(DeviceControlRequest("start", controlRef("old")))
            client.apply(DeviceControlRequest("start", view))
            withTimeout(2_000) { pending.await() }
            client.apply(DeviceControlRequest("start", view))
            assertNull(client.refresh())
            assertTrue(client.pending)
        } finally {
            screen.cancelAndJoin()
        }
        assertNull(client.status)
        assertFalse(client.pending)
        assertNull(client.refresh())
        assertEquals(listOf("status", "start"), operations)
    }

    @Test fun failedMutationOnlyRefreshesStatusAndNeverReplays() = runBlocking {
        val operations = mutableListOf<String>()
        val client = DeviceControlClient { request ->
            operations.add(request.getString("op"))
            if (operations.last() == "start") JSONObject().put("ok", false).put("error", "local")
            else status()
        }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { client.observe() }
        try {
            client.apply(DeviceControlRequest("start", view))
            assertEquals(listOf("status", "start", "status"), operations)
            assertEquals(R.string.device_control_local, client.message)
        } finally {
            screen.cancelAndJoin()
        }
    }
}
