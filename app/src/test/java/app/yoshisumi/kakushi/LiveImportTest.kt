package app.yoshisumi.kakushi

import androidx.compose.runtime.snapshots.Snapshot
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveImportTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }
    private val root get() = File(temp.root, "profiles")
    private val active get() = store.list().single { it.active }
    private val starts = LocalStarts()

    private fun add(name: String, mode: ImportMode = ImportMode.SELECT, url: String? = null) =
        store.stage("mode: rule".byteInputStream(), true, subscription = url != null) {
            store.installImport(mode, it, name, url, if (url == null) null else "download=42;total=100")
        }

    @Test fun additionsPreserveActiveCompositionAndEverySourceUnderTheSessionLease() {
        val url = "https://one.invalid/"
        add("Source", url = url)
        val sourceId = active.id
        val plan = ComposeProfilePlan(sources = listOf(sourceId)).encode().toString()
        store.stage("mode: direct".byteInputStream(), true) { store.install(it, "Plan", composite = plan) }
        val selected = active
        val source = store.list().single { it.id == sourceId }
        assertFalse(source.active)
        val session = temp.newFolder("concord", selected.id).resolve(CONFIG).apply { writeText("live") }
        val before = store.launchInputs()
        val generation = ProfileStore.selectionGeneration
        val version = ProfileStore.changes.value
        store.beginSession()
        // Even matching names and URLs are independent entries, never updates.
        add("Source", ImportMode.ADD_ONLY, url)
        add("Plan", ImportMode.ADD_ONLY)
        val rows = store.list()
        assertEquals(4, rows.size)
        assertEquals(selected, active)
        assertEquals(source, rows.single { it.id == source.id })
        assertEquals(plan, store.composite(selected))
        assertEquals("mode: direct", store.read(selected, CONFIG))
        assertEquals("mode: rule", store.read(source, CONFIG))
        assertEquals("live", session.readText())
        assertEquals(before, store.launchInputs())
        assertEquals(generation, ProfileStore.selectionGeneration)
        assertEquals(version + 2, ProfileStore.changes.value)
        val imported = rows.filter { it.id != selected.id && it.id != source.id }
        assertTrue(imported.all { !it.active && !it.composited && it.minutes == 0 && !it.edited })
        val remote = imported.single { it.host != null }
        assertEquals(url, store.source(remote))
        assertEquals(42L, remote.usage?.download)
        assertThrows(ProfileBusy::class.java) { store.select(remote) }
        assertThrows(ProfileBusy::class.java) { store.delete(source) }
        assertThrows(ProfileBusy::class.java) { store.duplicate(selected, "Copy") }
        assertThrows(ProfileBusy::class.java) { store.write(source, CONFIG, "mode: direct".byteInputStream(), false) }
        assertThrows(ProfileBusy::class.java) { add("Stale offline request") }
        assertThrows(ProfileBusy::class.java) {
            store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Other", composite = plan) }
        }
        assertEquals(rows, store.list())
    }

    @Test fun replacingTheProfileDuringAHeldStartPressInvalidatesTheDrawnControl() {
        add("Same")
        val state = Dashboard().apply {
            servicePhase("idle", 37)
            profile = active.name
        }
        val drawn = state.homeControl
        assertTrue(state.canPress(drawn))
        add("Same")
        assertEquals(state.profile, active.name)
        assertFalse(state.canPress(drawn))
        assertThrows(ProfileConflict::class.java) { store.localStart(drawn.profileVersion, 0, starts.permit) }
        val fresh = state.homeControl
        store.localStart(fresh.profileVersion, 0, starts.permit).verify(store, 0)
        store.write(active, CONFIG, "mode: direct".byteInputStream(), false)
        assertFalse(state.canPress(fresh))
        assertThrows(ProfileConflict::class.java) { store.localStart(fresh.profileVersion, 0, starts.permit) }
        state.servicePhase("running", 37)
        val stop = state.homeControl
        add("Same", ImportMode.ADD_ONLY)
        assertTrue(state.canPress(stop))
    }

    @Test fun localConsentSurvivesIdleRebindButRejectsSelectionRoundTrip() {
        add("Same")
        val first = active
        val start = LocalStart(first, ProfileStore.selectionGeneration, 15, starts.permit)
        ProfileStore.changes.value++
        start.verify(store, 15)
        add("Same")
        assertNotEquals(start.key(NetworkSettings(), 22), active.localStartKey(NetworkSettings(), 22))
        assertThrows(ProfileConflict::class.java) { start.verify(store, 15) }
        store.select(first)
        assertEquals(first, active)
        assertThrows(ProfileConflict::class.java) { start.verify(store, 15) }
    }

    @Test fun aRealInterveningSessionInvalidatesConsentEvenWithTheSameActiveProfile() {
        add("First")
        val state = Dashboard().apply {
            profile = active.name
            servicePhase("idle", 27)
        }
        val start = store.localStart(state.homeControl.profileVersion, 23, starts.permit)
        state.servicePhase("idle", 29)
        start.verify(store, 23)
        val ticket = start.key(NetworkSettings(), state.sessionId)
        assertEquals(ticket, active.localStartKey(NetworkSettings(), 29))
        assertNotEquals(ticket, active.localStartKey(NetworkSettings(), 30))
        state.servicePhase("idle", 31)
        assertThrows(ProfileConflict::class.java) { start.verify(store, 29) }
    }

    @Test fun localRootPreflightAndServiceRejectAnEditedRevision() {
        add("First")
        val start = LocalStart(active, ProfileStore.selectionGeneration, 0, starts.permit)
        val root = NetworkSettings(captureMode = CaptureMode.TPROXY)
        val ticket = start.key(root, 12)
        assertEquals(ticket, active.localStartKey(root, 12))
        assertNotEquals(ticket, active.localStartKey(NetworkSettings(), 12))
        assertNotEquals(ticket, active.localStartKey(root.copy(routeSystemTraffic = false), 12))
        store.write(active, CONFIG, "mode: direct".byteInputStream(), false)
        assertThrows(ProfileConflict::class.java) { start.verify(store, 0) }
        store.beginSession()
        store.snapshot { assertNotEquals(ticket, active.localStartKey(root, 12)) }
    }

    @Test fun localConsentIsConsumedOnceAndDoesNotSurviveProcessLoss() {
        add("First")
        val start = LocalStart(active, ProfileStore.selectionGeneration, 0, starts.permit)
        val draft = LocalConsent()
        draft.pending = start
        assertNull(LocalConsent().take())
        assertSame(start, draft.take())
        assertNull(draft.take())
    }

    @Test fun aGeoReplyBelongsOnlyToTheExactOpenRequest() = runBlocking {
        add("First")
        val consent = LocalConsent()
        val original = LocalConsent.GeoPrompt()
        consent.geoPrompt = original
        consent.finishGeo(original, true)
        assertTrue(original.result.await())
        assertNull(consent.geoPrompt)

        val cancelled = LocalConsent.GeoPrompt().apply {
            start = LocalStart(active, ProfileStore.selectionGeneration, 1, starts.permit)
        }
        consent.geoPrompt = cancelled
        consent.finishGeo(cancelled, false)
        assertFalse(cancelled.result.await())
        assertNull(consent.geoPrompt)

        val current = LocalConsent.GeoPrompt().apply {
            start = LocalStart(active, ProfileStore.selectionGeneration, 1, starts.permit)
        }
        consent.geoPrompt = current
        consent.finishGeo(cancelled, true)
        assertSame(current, consent.geoPrompt)
        assertFalse(current.result.isCompleted)
        assertNull(LocalConsent().geoPrompt)
        starts.stop()
        consent.finishGeo(current, true)
        consent.finishGeo(current, false)
        assertTrue(current.result.await())
        assertSame(current, consent.geoPrompt)
        assertThrows(ProfileConflict::class.java) { checkNotNull(current.start).verify(store, 1) }
        Unit
    }

    @Test fun restartConsentCannotRestoreAnOldServiceOrTurnIntoRootCapture() {
        val draft = LocalConsent()
        val vpn = NetworkSettings()
        draft.restart = RestartConsent(38, vpn, starts.permit)
        assertNull(LocalConsent().takeRestart())
        val original = checkNotNull(draft.takeRestart())
        assertNull(draft.takeRestart())
        assertTrue(original.matches(38, vpn.copy()))
        assertFalse(original.matches(39, vpn))
        assertFalse(original.matches(38, vpn.copy(routeSystemTraffic = false)))
        assertFalse(original.matches(38, vpn.copy(captureMode = CaptureMode.TPROXY)))
        assertFalse(original.matches(38, vpn.copy(captureMode = CaptureMode.EBPF)))
        starts.stop()
        assertFalse(original.matches(38, vpn))
    }

    @Test fun idleStopCancelsWaitingHomeAndLauncherConsentWithoutChangingTheDiskSession() {
        add("Same")
        val permit = starts.permit
        val version = ProfileStore.changes.value
        val waiting = store.localStart(version, 77, permit)
        val action = starts.offer(waiting)
        starts.stop()
        assertNull(starts.take(action))
        assertThrows(ProfileConflict::class.java) { waiting.verify(store, 77) }
        assertThrows(ProfileConflict::class.java) { waiting.checkSelection() }
        assertThrows(ProfileConflict::class.java) { store.localStart(version, 77, permit) }
        store.localStart(version, 77, starts.permit).verify(store, 77)
    }

    @Test fun shortcutPermissionHandoffIsSingleUseAndNeverRetargetsAfterProfileSwap() {
        add("First")
        val first = store.localStart(ProfileStore.changes.value, 13, starts.permit)
        val old = starts.offer(first)
        val latest = starts.offer(first)
        assertNotEquals(old, latest)
        assertNull(LocalStarts().take(latest))
        assertNull(starts.take(old))
        assertNull(starts.take(null))
        assertSame(first, starts.take(latest))
        assertNull(starts.take(latest))
        first.verify(store, 13)
        assertEquals(active.localStartKey(NetworkSettings(), 47), first.vpnKey(NetworkSettings(), 47))
        assertThrows(ProfileConflict::class.java) { first.vpnKey(NetworkSettings(), 0) }
        assertThrows(ProfileConflict::class.java) { first.vpnKey(NetworkSettings(routeSystemTraffic = false), 47) }
        assertThrows(ProfileConflict::class.java) { first.vpnKey(NetworkSettings(captureMode = CaptureMode.EBPF), 47) }
        add("First")
        assertThrows(ProfileConflict::class.java) { first.verify(store, 13) }
        assertThrows(ProfileConflict::class.java) { first.vpnKey(NetworkSettings(), 47) }
    }

    @Test fun pairedStartRequiresTheSameServiceAndProfileRevisionUnderTheStartupLock() {
        add("First")
        val first = active
        val ticket = first.pairedStartKey(42)
        assertNotEquals(ticket, first.pairedStartKey(43))
        assertEquals(ticket, store.snapshot { active.pairedStartKey(42) })
        add("Second")
        assertNotEquals(ticket, store.snapshot { active.pairedStartKey(42) })
        store.select(first)
        store.write(active, CONFIG, "mode: direct".byteInputStream(), false)
        store.beginSession()
        store.snapshot {
            assertEquals(first.id, active.id)
            assertNotEquals(ticket, active.pairedStartKey(42))
        }
    }

    @Test fun delayedDeviceSelectionCannotOverwriteLocalSelectionOrOutliveCancellation() {
        add("First")
        val first = active
        add("Second")
        val second = active
        val previous = ProfileStore.selectionGeneration
        store.select(first)
        assertThrows(ProfileConflict::class.java) { store.select(second, previous) }
        val current = ProfileStore.selectionGeneration
        assertThrows(CancellationException::class.java) {
            store.select(second, current) { throw CancellationException() }
        }
        assertEquals(first, active)
        assertEquals(current, ProfileStore.selectionGeneration)
        store.select(second, current)
        assertEquals(second, active)
    }

    @Test fun addOnlyCannotMoveAnExistingFileOrReenterAWriter() {
        add("Original")
        val original = active
        val yaml = store.resolve(original, CONFIG)
        val link = root.resolve(".incoming-${java.util.UUID.randomUUID()}.tmp")
        Files.createSymbolicLink(link.toPath(), yaml.toPath())
        for (file in listOf(yaml, root.resolve("active"), root.resolve("${original.id}.properties"), link)) {
            assertThrows(IllegalArgumentException::class.java) {
                store.installImport(ImportMode.ADD_ONLY, file, "Wrong input")
            }
            assertTrue(file.isFile)
        }
        store.stage("mode: global".byteInputStream(), true) { staged ->
            fun attempt() = assertThrows(ProfileBusy::class.java) {
                store.installImport(ImportMode.ADD_ONLY, staged, "Nested")
            }
            store.exclusiveSnapshot { attempt() }
            store.snapshot { attempt() }
            assertTrue(staged.isFile)
        }
        assertEquals(listOf(original), store.list())
        assertEquals("mode: rule", yaml.readText())
    }

    @Test fun externalCancellationAtCommitRollsBackOnlyTheUnpublishedAddition() {
        add("Original")
        val state = Dashboard().apply { servicePhase("running", 9) }
        val before = store.list()
        val names = root.list()!!.toSet()
        val version = ProfileStore.changes.value
        val request = IncomingImport()
        assertTrue(request.open(AutomationLink("https://one.invalid/", "one.invalid", "one.invalid")))
        assertNotNull(request.submit(state))
        RandomAccessFile(root.resolve("session.lock"), "rw").use { lease ->
            lease.channel.lock().use {
                assertThrows(CancellationException::class.java) {
                    store.stage("mode: global".byteInputStream(), true) { staged ->
                        store.installImport(ImportMode.ADD_ONLY, staged, "Pending", beforePublish = {
                            assertTrue(root.resolve(".transaction/ready").isFile)
                            assertTrue(request.dismiss())
                            request.beforePublish()
                        }, checkActive = request::checkActive)
                    }
                }
                assertEquals(before, store.list())
                assertEquals(names, root.list()!!.toSet())
                assertEquals(version, ProfileStore.changes.value)
                add("Next", ImportMode.ADD_ONLY)
                assertEquals(before.single(), active)
                assertEquals(2, store.list().size)
            }
        }
        add("Offline")
        assertEquals("Offline", active.name)
    }

    @Test fun cancellationWhileWaitingForStartupCannotPublishAfterTheSnapshot() {
        add("Existing")
        val before = store.list()
        val started = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val job = Job()
        store.beginSession()
        try {
            val pending = store.snapshot {
                val future = pool.submit {
                    store.stage("mode: global".byteInputStream(), true) { file ->
                        started.countDown()
                        assertThrows(CancellationException::class.java) {
                            store.installImport(ImportMode.ADD_ONLY, file, "Cancelled") { job.ensureActive() }
                        }
                    }
                }
                assertTrue(started.await(3, TimeUnit.SECONDS))
                assertThrows(TimeoutException::class.java) { future.get(100, TimeUnit.MILLISECONDS) }
                job.cancel()
                future
            }
            pending.get(3, TimeUnit.SECONDS)
            assertEquals(before, store.list())
            assertFalse(root.list()!!.any { it.startsWith(".") })
        } finally {
            job.cancel()
            pool.shutdownNow()
        }
    }

    @Test fun returningPickerReservesAcrossRebindAndOnlyIdleImportsSelect() = runBlocking {
        add("Existing")
        val state = Dashboard().apply { profile = active.name }
        for (phase in listOf("running", "idle")) {
            state.phase = "checking"
            val mode = CompletableDeferred<ImportMode>()
            state.loadProfile(this, null) { policy ->
                mode.complete(policy)
                add("Picked", policy)
            }
            assertTrue(state.importing)
            assertFalse(mode.isCompleted)
            assertFalse(state.readyForImport)
            Snapshot.withMutableSnapshot { state.servicePhase(phase, 11) }
            coroutineContext.job.children.toList().joinAll()
            assertFalse(state.importing)
            assertNull(state.error)
            assertTrue(state.readyForImport)
            assertEquals(state.idle, state.readyForProfileWrite)
            assertEquals(if (state.idle) ImportMode.SELECT else ImportMode.ADD_ONLY, withTimeout(2_000) { mode.await() })
            assertEquals(if (state.idle) "Picked" else "Existing", active.name)
            assertEquals(active.name, state.profile)
        }
        val selected = active
        state.loadProfile(this, null, addOnly = true) { add("Opened while running", it) }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(selected, active)
        assertEquals(selected.name, state.profile)
    }

    @Test fun incomingConfirmationDoesNotReplaceSelectionWhenServiceStopsDuringDownload() = runBlocking {
        add("Original")
        val state = Dashboard().apply { servicePhase("running", 12, 1); profile = active.name }
        val request = IncomingImport()
        val link = AutomationLink("https://one.invalid/", "one.invalid", "one.invalid")
        assertTrue(request.open(link))
        assertSame(link, request.submit(state))
        val release = CountDownLatch(1)
        state.loadProfile(this, request::complete) { mode ->
            assertTrue(release.await(5, TimeUnit.SECONDS))
            store.stage("mode: direct".byteInputStream(), true) {
                store.installImport(mode, it, "Incoming", link.url,
                    beforePublish = request::beforePublish, checkActive = request::checkActive)
            }
        }
        try {
            assertTrue(state.importing)
            assertNull(request.submit(state))
            state.servicePhase("idle", 13)
        } finally {
            release.countDown()
        }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(true, request.takeFeedback())
        assertEquals("Original", state.profile)
        assertEquals("Original", active.name)
        assertEquals("Incoming", store.list().single { !it.active }.name)
    }

    @Test fun qrBatchKeepsOneAddOnlyReservationAcrossServiceChanges() = runBlocking {
        add("Original")
        val state = Dashboard().apply { servicePhase("running", 21); profile = active.name }
        val draft = BatchImportDraft(this)
        draft.paste("https://one.invalid/")
        val request = checkNotNull(draft.beginQr(true, parseBatch(draft.raw)))
        draft.receiveQr(request, "https://two.invalid/")
        val batch = parseBatch(draft.raw)
        val first = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        assertTrue(draft.submit(state, batch, {}) { progress ->
            val policy = this
            assertEquals(ImportMode.ADD_ONLY, policy)
            for ((i, url) in batch.subscriptions.keys.withIndex()) {
                add("Item $i", policy, url)
                progress(i + 1)
                if (i == 0) {
                    first.complete(Unit)
                    resume.await()
                }
            }
            BatchResult(batch.count, 0)
        })
        withTimeout(3_000) { first.await() }
        try {
            assertEquals(1, draft.progress.value)
            assertTrue(state.importing)
            state.servicePhase("idle", 22)
            assertFalse(BatchImportDraft(this).continueWith(state) { fail() })
            assertFalse(state.readyForProfileWrite)
        } finally {
            resume.complete(Unit)
        }
        coroutineContext.job.children.toList().joinAll()
        assertFalse(state.importing)
        assertEquals(2, draft.feedback?.result?.added)
        assertEquals("Original", active.name)
        assertEquals(3, store.list().size)
    }
}
