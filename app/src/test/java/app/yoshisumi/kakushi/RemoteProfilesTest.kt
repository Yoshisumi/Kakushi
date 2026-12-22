package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteProfilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val row = ProfileInfo("internal-id", "Office", "revision", true,
        "private.invalid", 60, 1L, 500L, null, false)
    private val catalog = RemoteProfileList(listOf(row), true, 4L, 7L)
    private fun target() = JSONObject().put("view", catalog.view).put("id", row.controlId())
    private fun rejected(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(DeviceControlFailure::class.java) { block() }.code)
    }

    private fun twoProfiles(): ProfileStore {
        val store = ProfileStore(temp.root) { "Legacy" }
        for (name in listOf("Other", "Current")) store.stage("mode: rule".byteInputStream(), true) {
            store.install(it, name, "https://example.invalid/source")
        }
        return store
    }

    @Test fun revocationWhileWaitingForSnapshotStopsPropertiesAndDeletion() {
        val store = twoProfiles()
        val before = store.list()
        val selected = before.single { it.active }
        val generation = ProfileStore.selectionGeneration
        val pool = Executors.newSingleThreadExecutor()
        try {
            for (delete in listOf(false, true)) {
                val job = Job()
                val started = CountDownLatch(1)
                val pending = store.snapshot {
                    val future = pool.submit {
                        assertThrows(CancellationException::class.java) {
                            job.ensureActive()
                            started.countDown()
                            if (delete) store.delete(selected) { job.ensureActive() }
                            else store.edit(selected, "Renamed", 120) { job.ensureActive() }
                        }
                    }
                    assertTrue(started.await(3, TimeUnit.SECONDS))
                    assertThrows(TimeoutException::class.java) { future.get(100, TimeUnit.MILLISECONDS) }
                    job.cancel()
                    future
                }
                pending.get(3, TimeUnit.SECONDS)
                assertEquals(before, store.list())
                assertEquals(generation, ProfileStore.selectionGeneration)
                assertFalse(temp.root.resolve("profiles/.transaction").exists())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun metadataAndSelectionCanBeVetoedAfterFsyncBeforeRename() {
        val store = twoProfiles()
        val root = temp.root.resolve("profiles")
        val before = store.list()
        val selected = before.single { it.active }
        val other = before.single { !it.active }
        val generation = ProfileStore.selectionGeneration
        fun vetoStaged() {
            if (root.listFiles()!!.any { it.name.startsWith(".write-") && it.length() > 0 })
                throw CancellationException()
        }
        assertThrows(CancellationException::class.java) { store.edit(selected, "Renamed", 120, ::vetoStaged) }
        assertThrows(CancellationException::class.java) { store.select(other, generation, ::vetoStaged) }
        assertEquals(before, store.list())
        assertEquals(generation, ProfileStore.selectionGeneration)
        assertFalse(root.list()!!.any { it.startsWith(".write-") })
        // Exercise the original Kotlin signatures as well as the Java upgrade fixture descriptors.
        assertNotNull(ProfileStore::class.java.getMethod("edit", ProfileInfo::class.java, String::class.java,
            Integer.TYPE))
        assertNotNull(ProfileStore::class.java.getMethod("delete", ProfileInfo::class.java))
        store.edit(selected, "Renamed", 120)
        store.delete(other)
        assertEquals("Renamed", store.list().single().name)
    }

    @Test fun lateDeleteVetoRollsBackSelectionHistoryAndEveryStagedFile() {
        val store = twoProfiles()
        val root = temp.root.resolve("profiles")
        val original = store.list().single { it.active }
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        val before = store.list()
        val generation = ProfileStore.selectionGeneration
        for (p in before) {
            val transaction = root.resolve(".transaction")
            assertThrows(CancellationException::class.java) {
                store.delete(p) {
                    assertEquals(generation, ProfileStore.selectionGeneration)
                    if (transaction.resolve("removed-4").exists()) {
                        assertTrue(transaction.resolve("ready").isFile)
                        if (p.active) assertEquals(before.single { !it.active }.id, root.resolve("active").readText())
                        throw CancellationException()
                    }
                }
            }
            assertEquals(before, store.list())
            assertEquals(generation, ProfileStore.selectionGeneration)
            assertTrue(store.canRestore(before.single { it.active }))
            assertEquals("mode: global", store.read(before.single { it.active }, CONFIG))
            assertFalse(transaction.exists())
        }
        store.delete(before.single { it.active }) { assertEquals(generation, ProfileStore.selectionGeneration) }
        assertEquals(generation + 1, ProfileStore.selectionGeneration)
        assertTrue(store.list().single().active)
    }

    @Test fun offlineRefreshCannotReplaceAProfileAfterSessionStartOrLateRevocation() {
        val store = twoProfiles()
        val before = store.list()
        val p = before.single { it.active }
        val url = store.source(p)
        fun refresh(checkActive: () -> Unit) {
            store.stage("mode: direct".byteInputStream(), true) {
                store.refreshOffline(p, it, url, null, checkActive)
            }
        }
        assertThrows(CancellationException::class.java) {
            refresh { if (temp.root.resolve("profiles/.transaction/ready").isFile) throw CancellationException() }
        }
        assertEquals(before, store.list())
        store.beginSession()
        assertThrows(ProfileBusy::class.java) { refresh {} }
        assertEquals(before, store.list())
        assertEquals("mode: rule", store.read(p, CONFIG))
    }

    @Test fun firstUploadOffersExplicitSelectionOnlyForACompleteIdleCatalogue() {
        fun page(rows: List<ProfileInfo>, idle: Boolean = true) =
            RemoteProfilePage(RemoteProfileList(rows, idle, 0, 0).page(0), 0, null)
        val copy = row.copy(active = false)
        assertFalse(page(emptyList()).needsSelection)
        assertFalse(page(listOf(row)).needsSelection)
        assertFalse(page(listOf(copy), false).needsSelection)
        assertFalse(page(listOf(copy.copy(encrypted = true))).needsSelection)
        assertEquals(copy.controlId(), page(listOf(copy)).onlyCandidate?.id)
        val multiple = page(listOf(copy, copy.copy(id = "second")))
        assertTrue(multiple.needsSelection)
        assertNull(multiple.onlyCandidate)
        assertFalse(page(List(REMOTE_PROFILE_PAGE + 1) { copy.copy(id = "$it") }).needsSelection)
    }

    @Test fun remoteDraftRetainsSubscriptionWarningDetachPromptAndConflictExport() {
        fun draft(p: ProfileInfo): ProfileTextDraft {
            val page = RemoteProfilePage(RemoteProfileList(listOf(p), true, 0, 0).page(0), 0, null)
            return ProfileTextDraft(page.rows.single(), CONFIG, "mode: rule").apply {
                text.edit { append("\n# change") }
            }
        }
        val subscription = draft(row)
        assertNotNull(subscription.profile.host)
        assertNotEquals(row.host, subscription.profile.host)
        assertTrue(subscription.acceptSave(false))
        subscription.markConflict()
        assertFalse(subscription.acceptSave(false))
        subscription.requestExport()
        assertTrue(subscription.confirmExport())
        val request = checkNotNull(subscription.export)
        assertTrue(request.launchOnce())
        assertTrue(request.consume())
        assertFalse(request.consume())
        subscription.finishExport(request, true)
        assertTrue(subscription.dirty)
        assertTrue(subscription.conflicted)
        assertNull(subscription.export)
        val combined = draft(row.copy(host = null, composited = true))
        assertFalse(combined.acceptSave(false))
        assertEquals(EditorPrompt.DETACH, combined.prompt)
        assertTrue(combined.acceptSave(true))
    }

    @Test fun remoteYamlEditPausesAutomaticUpdatesAndKeepsSubscriptionSource() {
        val store = twoProfiles()
        store.edit(store.list().single { it.active }, "Scheduled", 60) {}
        val p = store.list().single { it.active }
        val url = store.source(p)
        val list = RemoteProfileList(store.list(), true, ProfileStore.selectionGeneration, 1L)
        val request = RemoteProfileRequest("profiles.write",
            JSONObject().put("view", list.view).put("id", p.controlId()), temp.newFile())
        val profile = checkNotNull(request.resolve(list))
        val updated = store.write(profile, CONFIG, "mode: direct".byteInputStream(), false) {}
        assertEquals(0, updated.minutes)
        assertTrue(updated.edited)
        assertEquals(url, store.source(updated))
        rejected("stale") {
            request.resolve(RemoteProfileList(store.list(), true, ProfileStore.selectionGeneration, 1L))
        }
        assertThrows(ProfileConflict::class.java) {
            store.write(profile, CONFIG, "mode: global".byteInputStream(), false) {}
        }
        assertEquals("mode: direct", store.read(updated, CONFIG))
    }

    @Test fun exactFieldsAndTransferDirectionsOnly() {
        val input = temp.newFile()
        val cases = listOf(
            Triple("list", JSONObject(), null),
            Triple("add", JSONObject().put("name", CONFIG), input),
            Triple("subscribe", JSONObject(), input),
            Triple("properties", target().put("name", "Example").put("minutes", 15), null),
            Triple("select", target(), null),
            Triple("delete", target(), null),
            Triple("update", target(), null),
            Triple("read", target(), null),
            Triple("write", target(), input),
            Triple("backup", JSONObject().put("view", catalog.view), null),
            Triple("restore", JSONObject().put("view", catalog.view), input),
        )
        for ((action, args, body) in cases) {
            val op = "profiles.$action"
            RemoteProfileRequest(op, JSONObject(args.toString()), body).resolve(catalog)
            rejected("invalid") { RemoteProfileRequest(op, args, if (body == null) input else null) }
            for (key in listOf("path", "url", "password", "directory", "force"))
                rejected("invalid") { RemoteProfileRequest(op, JSONObject(args.toString()).put(key, JSONObject.NULL), body) }
        }
        rejected("invalid") { RemoteProfileRequest("profiles.export", target(), null) }
        rejected("invalid") { RemoteProfileRequest("profiles.read", target().put("id", row.id), null) }
        rejected("invalid") { RemoteProfileRequest("profiles.list", JSONObject().put("offset", 128), null) }
        for (invalid in listOf(-1, 1, 14, 525601, "60", 60.5, true, JSONObject.NULL))
            rejected("invalid") {
                RemoteProfileRequest("profiles.properties", target().put("name", "A").put("minutes", invalid), null)
            }
    }

    @Test fun staleViewsAndOnlineMutationsRejectedBeforeOpeningFiles() {
        val online = RemoteProfileList(listOf(row), false, 4L, 7L)
        val input = temp.newFile()
        for (op in listOf("select", "delete", "update", "write", "read")) {
            val request = RemoteProfileRequest("profiles.$op", target(), input.takeIf { op == "write" })
            rejected("busy") { request.resolve(online) }
            for (changed in listOf(
                RemoteProfileList(listOf(row.copy(revision = "new")), true, 4L, 7L),
                RemoteProfileList(listOf(row.copy(active = false)), true, 4L, 7L),
                RemoteProfileList(listOf(row), true, 5L, 7L),
                RemoteProfileList(listOf(row), true, 4L, 8L),
            )) rejected("stale") { request.resolve(changed) }
        }
        RemoteProfileRequest("profiles.subscribe", JSONObject(), input).resolve(online)
        RemoteProfileRequest("profiles.add", JSONObject().put("name", CONFIG), input).resolve(online)
        for (action in listOf("backup", "restore")) rejected("busy") {
            RemoteProfileRequest("profiles.$action", JSONObject().put("view", online.view),
                input.takeIf { action == "restore" }).resolve(online)
        }
    }

    @Test fun paginatedCatalogueDoesNotExposePrivateMetadata() {
        val profiles = List(REMOTE_PROFILE_PAGE + 1) {
            row.copy(id = "internal-id-$it", active = it == 0, name = "https://example.invalid/$it")
        }
        val list = RemoteProfileList(profiles, true, 2L, 3L)
        val first = list.page(0)
        val wire = first.toString()
        assertTrue(wire.toByteArray().size < 384 * 1024)
        for (hidden in listOf("internal-id", "revision", "example.invalid", "private.invalid"))
            assertFalse(wire.contains(hidden))
        val page = RemoteProfilePage(JSONObject(wire), 0, null)
        assertEquals(REMOTE_PROFILE_PAGE, page.rows.size)
        assertEquals(profiles.size, page.total)
        val last = RemoteProfilePage(list.page(REMOTE_PROFILE_PAGE), REMOTE_PROFILE_PAGE, page.view)
        assertEquals(profiles.last().controlId(), last.rows.single().id)
        assertThrows(IllegalArgumentException::class.java) { RemoteProfilePage(first, 0, "different") }
    }

    @Test fun editorAndImportBoundaries() {
        for (bad in listOf("", "..", "../name", "a\\b", "a\nb", "token=value", "x".repeat(101)))
            assertFalse(validRemoteProfileName(bad))
        assertTrue(validRemoteProfileName("自用.yaml"))
        assertTrue(validRemoteSubscription("https://example.invalid/profile"))
        for (bad in listOf("http://example.invalid", "file:///tmp/a", "https://a@example.invalid", " https://example.invalid"))
            assertFalse(validRemoteSubscription(bad))
        val input = temp.newFile()
        for (bad in listOf("a: \u0000b", "a: b" + "\n".repeat(EDIT_LINES), "a".repeat(EDIT_LIMIT + 1))) {
            input.writeText(bad)
            rejected("invalid") { remoteProfileText(input) }
        }
        input.writeText("mode: rule\r\n")
        assertEquals("mode: rule\r\n", remoteProfileText(input))
    }

    @Test fun liveAppendValidatesAndLeavesSelectionAndRunningBytesUntouched() {
        val store = ProfileStore(temp.root, validate = { file, _ ->
            require(file.readText() != "invalid: candidate")
        }) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Original") }
        val before = store.list().single()
        val generation = ProfileStore.selectionGeneration
        store.beginSession()
        val input = temp.newFile().apply { writeText("invalid: candidate") }
        assertThrows(IllegalArgumentException::class.java) { store.appendRemoteYaml(input, "Rejected") {} }
        input.writeText("mode: direct")
        assertThrows(CancellationException::class.java) {
            store.appendRemoteYaml(input, "Cancelled") { throw CancellationException() }
        }
        store.appendRemoteYaml(input, "New") {}
        assertEquals(generation, ProfileStore.selectionGeneration)
        assertEquals(before, store.list().single { it.active })
        assertEquals("mode: rule", store.read(before, CONFIG))
        assertEquals("New", store.list().single { !it.active }.name)
        assertTrue(input.isFile)
    }

    @Test fun remoteBackupMergeIsInactiveAndPreservesSelection() {
        val store = ProfileStore(temp.root) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) {
            store.install(it, "Original", "https://example.invalid/source")
        }
        val before = store.list().single()
        File(store.resolve(before, ""), "rules.list").writeText("DOMAIN,example.invalid")
        val payload = temp.newFile()
        store.writeBackup(payload, listOf(before), null, true)
        assertFalse(payload.readText().contains("https://example.invalid/source"))
        withBackupWork(temp.root) { dir ->
            assertEquals(BackupResult(1, null), store.mergeBackup(payload, dir))
        }
        assertEquals(before, store.list().single { it.active })
        val copy = store.list().single { !it.active }
        assertNull(copy.host)
        assertEquals("DOMAIN,example.invalid", store.read(copy, "rules.list"))
    }

    @Test fun backupSchemaRejectsMixedLegacyFieldsCoercionDuplicatesAndUnknownReferences() {
        fun args() = JSONObject().put("view", catalog.view).put("resources", false)
            .put("ids", JSONArray().put(row.controlId()))
        fun parse(value: JSONObject) = RemoteProfileRequest("profiles.backup", value, null)
        val legacy = parse(JSONObject().put("view", catalog.view))
        assertTrue(legacy.backupResources)
        assertEquals(listOf(row), legacy.backupRows(catalog))
        val modern = parse(JSONObject(args().toString()))
        assertFalse(modern.backupResources)
        assertEquals(listOf(row), modern.backupRows(catalog))
        for (key in listOf("view", "resources", "ids"))
            rejected("invalid") { parse(args().apply { remove(key) }) }
        for (extra in listOf("id", "name", "path", "password", "offset"))
            rejected("invalid") { parse(args().put(extra, JSONObject.NULL)) }
        for (bad in listOf("false", 0, 1, JSONObject.NULL, JSONArray()))
            rejected("invalid") { parse(args().put("resources", bad)) }
        for (bad in listOf(
            JSONObject.NULL, row.controlId(), true, JSONObject(), JSONArray(), JSONArray().put(JSONObject.NULL),
            JSONArray().put(false), JSONArray().put(1234), JSONArray().put(row.id),
            JSONArray().put(row.controlId()).put(row.controlId()),
            JSONArray(List(MAX_PROFILES + 1) { controlRef("too-many", it.toString()) }),
        )) rejected("invalid") { parse(args().put("ids", bad)) }
        rejected("invalid") { RemoteProfileRequest("profiles.backup", args(), temp.newFile()) }
        rejected("invalid") { RemoteProfileRequest("profiles.restore", args(), temp.newFile()) }
        rejected("stale") { parse(args().put("ids", JSONArray().put(controlRef("unknown")))).resolve(catalog) }
        rejected("stale") { modern.backupRows(RemoteProfileList(listOf(row.copy(revision = "next")), true, 4, 7)) }
        rejected("busy") { modern.backupRows(RemoteProfileList(listOf(row), false, 4, 7)) }
    }

    @Test fun selectionSpansPagesAndPickerPlanCannotChangeAfterConfirmation() {
        val profiles = List(REMOTE_PROFILE_PAGE + 2) { row.copy(id = "item-$it", active = it == 0) }
        val list = RemoteProfileList(profiles, true, 4L, 7L)
        val first = RemoteProfilePage(list.page(0), 0, null)
        val next = RemoteProfilePage(list.page(REMOTE_PROFILE_PAGE), REMOTE_PROFILE_PAGE, first.view)
        val selected = RemoteBackupSelection(first)
        assertTrue(selected.ids.isEmpty())
        selected.toggle(first, first.rows.first().id)
        selected.toggle(next, next.rows.last().id)
        selected.resources = false
        val confirmed = selected.plan()
        val stale = RemoteProfileList(profiles, true, 5L, 7L)
        val staleFirst = RemoteProfilePage(stale.page(0), 0, null)
        assertFalse(selected.accepts(staleFirst))
        selected.toggle(staleFirst, first.rows.first().id)
        selected.togglePage(staleFirst)
        assertEquals(2, selected.ids.size)
        selected.toggle(next, next.rows.last().id)
        selected.resources = true
        assertEquals(1, selected.ids.size)
        assertEquals(2, confirmed.count)
        val wire = confirmed.args()
        val request = RemoteProfileRequest("profiles.backup", wire, null)
        wire.getJSONArray("ids").put(row.controlId())
        assertEquals(2, confirmed.args().getJSONArray("ids").length())
        assertFalse(request.backupResources)
        assertEquals(listOf(profiles.first(), profiles.last()), request.backupRows(list))
        rejected("stale") { request.backupRows(stale) }
    }

    @Test fun oversizedCataloguePermitsBoundedSubsetAndNeverTruncatesSelection() {
        val profiles = List(MAX_PROFILES + 1) { row.copy(id = "entry-$it", active = false) }
        val list = RemoteProfileList(profiles, true, 0, 0)
        val first = RemoteProfilePage(list.page(0), 0, null)
        val next = RemoteProfilePage(list.page(REMOTE_PROFILE_PAGE), REMOTE_PROFILE_PAGE, first.view)
        val selected = RemoteBackupSelection(first)
        assertThrows(IllegalArgumentException::class.java) { selected.plan() }
        selected.togglePage(first)
        selected.togglePage(next)
        selected.toggle(next, next.rows.single().id)
        assertEquals(MAX_PROFILES, selected.ids.size)
        val request = RemoteProfileRequest("profiles.backup", selected.plan().args(), null)
        assertEquals(profiles.take(MAX_PROFILES), request.backupRows(list))
        rejected("invalid") {
            RemoteProfileRequest("profiles.backup", JSONObject().put("view", list.view), null).backupRows(list)
        }
        selected.togglePage(first)
        selected.togglePage(next)
        assertEquals(1, selected.plan().count)
        assertEquals(listOf(profiles.last()),
            RemoteProfileRequest("profiles.backup", selected.plan().args(), null).backupRows(list))
    }

    @Test fun subsetBackupHonorsResourceFlagSizeLimitAndGeoExclusion() {
        val store = twoProfiles()
        val profiles = store.list()
        val selected = profiles.single { !it.active }
        val list = RemoteProfileList(profiles, true, 0, 0)
        val dir = store.resolve(selected, "")
        val rules = dir.resolve("example.list").apply { writeText("DOMAIN,example.invalid") }
        dir.resolve("Country.mmdb").writeText("geo-placeholder")
        dir.resolve("GeoSite.dat").writeText("geo-placeholder")
        val large = dir.resolve("oversize.yaml")
        RandomAccessFile(large, "rw").use { it.setLength(YAML_LIMIT.toLong() + 1) }
        fun backup(resources: Boolean): File {
            val plan = RemoteBackupPlan(list.view, listOf(selected.controlId()), resources)
            val request = RemoteProfileRequest("profiles.backup", plan.args(), null)
            return temp.newFile().also {
                store.writeBackup(it, request.backupRows(list), null, request.backupResources)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { backup(true) }
        val plain = backup(false)
        assertTrue(large.delete())
        val bundled = backup(true)
        for (file in listOf(plain, bundled)) {
            val base = temp.newFolder()
            val destination = ProfileStore(base) { "Legacy" }
            withBackupWork(base) { assertEquals(1, destination.mergeBackup(file, it).count) }
            val restored = destination.list().single()
            assertEquals(selected.name, restored.name)
            assertFalse(restored.active)
            assertNull(restored.host)
            val home = destination.resolve(restored, "")
            assertEquals(file == bundled, home.resolve(rules.name).exists())
            assertFalse(home.resolve("Country.mmdb").exists())
            assertFalse(home.resolve("GeoSite.dat").exists())
        }
    }

    @Test fun saveDestinationReattachesWithoutRelaunchOrDuplicateConsumption() = runBlocking {
        val request = RemoteBackupDestination<String>()
        assertFalse(request.deliver("premature"))
        assertTrue(request.launchOnce())
        val pending = async(start = CoroutineStart.UNDISPATCHED) { request.await() }
        assertFalse(request.launchOnce())
        assertTrue(request.deliver("first"))
        assertFalse(request.deliver("duplicate"))
        assertEquals("first", pending.await())
        assertTrue(runCatching { request.await() }.exceptionOrNull() is IllegalStateException)
        val next = RemoteBackupDestination<String>()
        assertNotEquals(request.id, next.id)
        assertTrue(next.launchOnce())
        assertFalse(request.deliver("late"))
        assertTrue(next.deliver(null))
        assertNull(next.await())
        assertFalse(next.deliver("after cancel"))
    }

    @Test fun pickerFailureAndCancellationBeforeResumeCannotBeReplayed() = runBlocking {
        val failed = RemoteBackupDestination<String>()
        assertTrue(failed.launchOnce())
        assertTrue(failed.unavailable())
        assertTrue(runCatching { failed.await() }.exceptionOrNull() is BackupPickerUnavailable)
        assertFalse(failed.launchOnce())
        assertFalse(failed.deliver("late"))
        val paused = RemoteBackupDestination<String>()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { paused.await() }
        pending.cancelAndJoin()
        assertFalse(paused.launchOnce())
        assertFalse(paused.deliver("late"))
    }

    @Test fun revokedOrOversizedDownloadNeverReachesPickerAndClearsKeyAndLease() = runBlocking {
        for (stale in listOf(true, false)) {
            val key = UUID.randomUUID().toString().toCharArray()
            var ready = false
            val failure = runCatching {
                withRemoteWork(temp.root) { dir ->
                    prepareRemoteBackup(dir, key) { payload ->
                        if (stale) throw DeviceControlFailure("stale")
                        RandomAccessFile(payload, "rw").use { it.setLength(BACKUP_LIMIT.toLong() + 1) }
                    }
                    ready = true
                }
            }.exceptionOrNull()
            if (stale) assertEquals("stale", (failure as DeviceControlFailure).code)
            else assertTrue(failure is IllegalArgumentException)
            assertFalse(ready)
            assertTrue(key.all { it == '\u0000' })
            assertFalse(temp.root.listFiles()!!.any { it.isDirectory })
        }
    }

    @Test fun cancellationDuringDownloadRemovesPartialPlaintextWithoutLaunchingPicker() = runBlocking {
        val key = UUID.randomUUID().toString().toCharArray()
        val started = CompletableDeferred<File>()
        val pending = launch {
            withRemoteWork(temp.root) { dir ->
                prepareRemoteBackup(dir, key) {
                    it.writeText("partial")
                    started.complete(dir)
                    awaitCancellation()
                }
                fail("Cancelled download reached the destination step")
            }
        }
        val dir = withTimeout(5_000) { started.await() }
        pending.cancelAndJoin()
        assertFalse(dir.exists())
        assertTrue(key.all { it == '\u0000' })
    }

    @Test fun pickerWaitRetainsOnlyLeasedCiphertextUntilActivityExit() = runBlocking {
        val key = UUID.randomUUID().toString().toCharArray()
        val ready = CompletableDeferred<File>()
        val destination = RemoteBackupDestination<String>()
        val pending = launch {
            withRemoteWork(temp.root) { dir ->
                val archive = prepareRemoteBackup(dir, key) { it.writeText("synthetic profile") }
                ready.complete(archive)
                destination.await()
                fail("Cancelled picker resumed the writer")
            }
        }
        try {
            val archive = withTimeout(60_000) { ready.await() }
            val dir = requireNotNull(archive.parentFile)
            assertTrue(key.all { it == '\u0000' })
            assertEquals(setOf(".lease", archive.name), dir.list()!!.toSet())
            cleanupBackupWork(temp.root)
            assertTrue(archive.length() > 0)
            assertTrue(destination.launchOnce())
            pending.cancelAndJoin()
            assertFalse(dir.exists())
            assertFalse(destination.deliver("late result"))
        } finally {
            pending.cancelAndJoin()
        }
    }

    @Test fun finalCopyRefusesExistingOrUnknownSizeAndStopsBetweenBlocks() {
        val bytes = ByteArray(96 * 1024 + 1) { it.toByte() }
        val archive = temp.newFile().apply { writeBytes(bytes) }
        for (size in listOf(-1L, 1L, Long.MAX_VALUE)) {
            val untouched = ByteArrayOutputStream()
            assertThrows(IllegalArgumentException::class.java) { copyRemoteBackup(archive, size, untouched) {} }
            assertEquals(0, untouched.size())
        }
        val job = Job()
        val cancelled = object : ByteArrayOutputStream() {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                super.write(buffer, offset, length)
                job.cancel()
            }
        }
        assertThrows(CancellationException::class.java) {
            copyRemoteBackup(archive, 0, cancelled) { job.ensureActive() }
        }
        assertEquals(32 * 1024, cancelled.size())
        val failed = object : ByteArrayOutputStream() {
            override fun flush() { throw IOException() }
        }
        assertThrows(IOException::class.java) { copyRemoteBackup(archive, 0, failed) {} }
        val complete = ByteArrayOutputStream()
        copyRemoteBackup(archive, 0, complete) {}
        assertArrayEquals(bytes, complete.toByteArray())
    }

    @Test fun cancellingBlockedProviderSignalsIncompleteExactlyOnceAndReleasesLease() = runBlocking {
        val entered = CompletableDeferred<File>()
        val released = CountDownLatch(1)
        val errors = java.util.concurrent.atomic.AtomicInteger()
        val writer = launch(Dispatchers.IO) {
            withRemoteWork(temp.root) { dir ->
                withBackupOutput({
                    errors.incrementAndGet()
                    released.countDown()
                }) {
                    entered.complete(dir)
                    check(released.await(10, TimeUnit.SECONDS))
                    throw IOException()
                }
                fail("Cancelled writer returned success")
            }
        }
        try {
            val dir = withTimeout(5_000) { entered.await() }
            withTimeout(5_000) { writer.cancelAndJoin() }
            assertEquals(1, errors.get())
            assertFalse(dir.exists())
        } finally {
            released.countDown()
            writer.cancelAndJoin()
        }
        withBackupOutput({ errors.incrementAndGet() }) {}
        assertEquals(1, errors.get())
        val failure = runCatching { withBackupOutput({ errors.incrementAndGet() }) { throw IOException() } }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(2, errors.get())
    }
}
