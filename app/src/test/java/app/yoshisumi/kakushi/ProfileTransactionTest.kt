package app.yoshisumi.kakushi

import java.io.File
import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileTransactionTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }
    private val root get() = File(temp.root, "profiles")
    private val active get() = store.list().single { it.active }
    private fun latest(profile: ProfileInfo) = store.list().single { it.id == profile.id }
    private fun plan(source: ProfileInfo) = """{"sources":["${source.id}"]}"""
    private fun install(name: String, composite: String? = null, url: String? = null): ProfileInfo {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, name, url, composite = composite) }
        return active
    }

    @Test fun encryptedPreviousSurvivesCancellationThenRefreshEditUndoAndRedo() {
        val url = "https://source.invalid/"
        val original = install("Remote", url = url)
        val previous = File(root, "${original.id}.previous")
        val bytes = "age-encryption.org/v1\n".encodeToByteArray() + byteArrayOf(0, -1, 42)
        previous.writeBytes(bytes)
        var checks = 0
        assertThrows(CancellationException::class.java) {
            store.stage("mode: global".byteInputStream(), true) {
                store.refresh(original, it, url, null, "New", 15) {
                    if (++checks == 2) throw CancellationException()
                }
            }
        }
        assertEquals(listOf(original), store.list())
        assertArrayEquals(bytes, previous.readBytes())
        assertFalse(File(root, ".transaction").exists())
        store.stage("mode: global".byteInputStream(), true) {
            store.refresh(original, it, url, null, "New", 15)
        }
        val archived = store.list().single { !it.active }
        assertTrue(archived.encrypted)
        assertNull(archived.host)
        assertEquals(0, archived.minutes)
        assertFalse(archived.composited)
        assertEquals("mode: rule", previous.readText())
        store.write(active, CONFIG, "mode: direct".byteInputStream(), false)
        store.restore(active)
        assertEquals("mode: global", store.read(active, CONFIG))
        store.restore(active)
        assertEquals("mode: direct", store.read(active, CONFIG))
        assertEquals(archived, store.list().single { !it.active })
        store.openForExport(archived, CONFIG).use { assertArrayEquals(bytes, it.readBytes()) }
    }

    @Test fun editingPlaintextArchivesArmoredHistoryWithoutChangingSelection() {
        val original = install("Plain")
        val armored = "-----BEGIN AGE ENCRYPTED FILE-----\nYWdl\n-----END AGE ENCRYPTED FILE-----\n"
        File(root, "${original.id}.previous").writeText(armored)
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        assertEquals(original.id, active.id)
        val archived = store.list().single { it.encrypted }
        assertFalse(archived.active)
        store.openForExport(archived, CONFIG).use { assertArrayEquals(armored.encodeToByteArray(), it.readBytes()) }
        assertThrows(EncryptedProfile::class.java) { store.select(archived) }
        assertEquals("mode: global", store.read(active, CONFIG))
    }

    @Test fun restartBeforeMainRenameRestoresCiphertextAndRemovesOnlyProvisionalCopy() {
        val original = install("Plain")
        val archivedId = UUID.randomUUID().toString()
        val revision = UUID.randomUUID().toString()
        val bytes = "age-encryption.org/v1\nsynthetic".encodeToByteArray()
        val journal = File(root, ".transaction").apply { check(mkdir()) }
        File(journal, "incoming").writeText("mode: global")
        File(journal, "old-1").writeBytes(bytes)
        File(journal, archivedId).writeText(revision)
        File(journal, "ready").writeText("${original.id}\n1\n1\n0\n$archivedId")
        val previous = File(root, "${original.id}.previous").apply { writeText("mode: rule") }
        val provisional = File(root, archivedId).apply { check(mkdir()) }
        File(provisional, CONFIG).writeBytes(bytes)
        val metadata = File(root, "$archivedId.properties").apply { writeText("revision=$revision") }
        assertEquals(listOf(original), store.list())
        assertArrayEquals(bytes, previous.readBytes())
        assertFalse(provisional.exists())
        assertFalse(metadata.exists())
        assertFalse(journal.exists())
    }

    @Test fun failedEnumerationCannotReconcileSavedOrderToEmpty() {
        val storage = store
        assertTrue(storage.displayOrder.load().rows.isEmpty())
        val ids = listOf(install("A").id, install("B").id)
        val preference = temp.newFile()
        val order = ProfileOrder(storage, preference)
        order.save(null, ids)
        val saved = preference.readText()
        storage.snapshot {
            // Keep the snapshot lock open while making File.list() return null, even as root.
            val moved = File(temp.root, "moved")
            check(root.renameTo(moved))
            try {
                assertThrows(IllegalStateException::class.java) { order.load() }
                assertEquals(saved, preference.readText())
            } finally {
                check(moved.renameTo(root))
            }
        }
        assertEquals(ids, order.load().rows.map { it.id })
    }

    @Test fun failedDirectoryCreationAndRenameKeepTheDraftAndMetadata() {
        val before = install("Local")
        val metadata = File(root, "${before.id}.properties").readBytes()
        val tooLong = "界".repeat(86)
        for (path in listOf("missing/child", "$CONFIG/child", tooLong)) {
            assertThrows(IllegalStateException::class.java) { store.manage(before, path, mkdir = true) }
            assertEquals(before, active)
        }
        store.resolve(before, "rules").writeText("data")
        assertThrows(IllegalStateException::class.java) { store.manage(before, "rules", newName = tooLong) }
        assertArrayEquals(metadata, File(root, "${before.id}.properties").readBytes())
        assertEquals("data", store.read(before, "rules"))
    }

    @Test fun nonEmptyDirectoryRejectionKeepsDraftUntilSuccessfulRename() {
        store.manage(install("Local"), "rules", mkdir = true)
        store.write(active, "rules/a", "data".byteInputStream(), true)
        val draft = active
        assertThrows(IllegalStateException::class.java) { store.manage(draft, "rules") }
        assertEquals(draft, active)
        assertEquals("data", store.read(draft, "rules/a"))
        store.manage(draft, "rules", newName = "renamed")
        assertThrows(ProfileConflict::class.java) { store.read(draft, "renamed/a") }
        assertEquals("data", store.read(active, "renamed/a"))
    }

    @Test fun referencesUseExactSourceIdsAndRejectNestedPlans() {
        val source = install("A")
        val unrelated = install("B")
        val json = """{"sources":["${source.id}"],"target":"${unrelated.id}"}"""
        val composite = install("Plan", json)
        assertTrue(composite.composited)
        assertThrows(ProfileReferenced::class.java) { store.delete(latest(source)) }
        store.delete(latest(unrelated))
        for (invalid in listOf("{}", "bad", """{"sources":[]}""", plan(unrelated), plan(composite),
            """{"sources":["${source.id}","${source.id}"]}""")) {
            assertThrows(IllegalArgumentException::class.java) { install("Invalid", invalid) }
            assertThrows(IllegalArgumentException::class.java) {
                store.stage("mode: global".byteInputStream(), true) {
                    store.updateComposite(composite, it, "Invalid", invalid)
                }
            }
        }
        assertEquals(composite, active)
        assertFalse(store.canRestore(active))
        store.delete(active)
        store.delete(active)
        assertTrue(store.list().isEmpty())
    }

    @Test fun editInactivePlanAndToggleHistoryWithoutRollingBackRulesOrName() {
        val a = install("A")
        val b = install("B")
        val composite = install("Plan", plan(a))
        store.select(a)
        store.setExtraRules(composite, listOf("DOMAIN,one.invalid,DIRECT"))
        val original = latest(composite)
        store.stage("mode: global".byteInputStream(), true) {
            store.updateComposite(original, it, "Changed", plan(b))
        }
        val changed = latest(original)
        assertFalse(changed.active)
        assertEquals(a.id, active.id)
        assertEquals(listOf("DOMAIN,one.invalid,DIRECT"), store.extraRules(changed))
        assertThrows(ProfileReferenced::class.java) { store.delete(latest(a)) }
        assertThrows(ProfileConflict::class.java) { store.restore(original) }
        val rules = listOf("DOMAIN,two.invalid,REJECT")
        store.setExtraRules(changed, rules)
        store.restore(latest(changed))
        val restored = latest(changed)
        assertEquals(plan(a), store.composite(restored))
        assertEquals("mode: rule", store.read(restored, CONFIG))
        assertEquals("Changed", restored.name)
        assertEquals(rules, store.extraRules(restored))
        assertThrows(ProfileReferenced::class.java) { store.delete(latest(b)) }
        store.restore(restored)
        assertEquals(plan(b), store.composite(latest(changed)))
        assertEquals("mode: global", store.read(latest(changed), CONFIG))
        assertEquals(listOf(CONFIG), store.files(latest(changed), "").map { it.name })
    }

    @Test fun detachedPlanCanBeRestoredOnlyWithValidIndependentSources() {
        val source = install("A")
        val composite = install("Plan", plan(source))
        store.write(composite, CONFIG, "mode: global".byteInputStream(), false)
        val detached = active
        assertFalse(detached.composited)
        val consumer = install("Consumer", plan(detached))
        assertThrows(ProfileReferenced::class.java) { store.restore(detached) }
        store.delete(consumer)
        store.restore(latest(detached))
        assertEquals(plan(source), store.composite(latest(detached)))
        store.restore(latest(detached))
        assertNull(store.composite(latest(detached)))
        assertThrows(ProfileReferenced::class.java) { store.delete(latest(source)) }
        store.select(latest(detached))
        val before = active
        // A source could still be missing after external storage damage or an older build.
        check(File(root, source.id).renameTo(File(root, ".lost")))
        assertThrows(IllegalArgumentException::class.java) { store.restore(before) }
        assertEquals(before, active)
        assertEquals("mode: global", store.read(active, CONFIG))
        assertTrue(store.canRestore(before))
    }

    @Test fun automaticRegenerationInvalidatesStaleDraftsWithoutReplacingManualUndo() {
        val source = install("A")
        val metadata = plan(source)
        val combined = install("Plan", metadata)
        val old = "mode: global\n#" + "a".repeat(65536)
        val refreshed = old.dropLast(1) + "b"
        store.stage(old.byteInputStream(), true) { store.updateComposite(combined, it, "Revised", metadata) }
        store.setExtraRules(active, listOf("DOMAIN,example.invalid,REJECT"))
        val draft = active
        val history = File(root, "${draft.id}.previous")
        val undoPlan = File(root, "${draft.id}.previous.plan")
        val service = store
        fun regenerate(profile: ProfileInfo, yaml: String) = service.snapshot {
            service.stage(yaml.byteInputStream(), true) { service.publishSessionComposite(profile, it) }
        }
        assertThrows(IllegalStateException::class.java) { regenerate(draft, refreshed) }
        service.beginSession()
        regenerate(draft, old)
        assertEquals(draft, active)
        regenerate(draft, refreshed)
        val current = active
        assertNotEquals(draft.revision, current.revision)
        assertEquals("Revised", current.name)
        assertEquals(metadata, store.composite(current))
        assertEquals(listOf("DOMAIN,example.invalid,REJECT"), store.extraRules(current))
        assertEquals(refreshed, store.read(current, CONFIG))
        assertThrows(ProfileConflict::class.java) { store.read(draft, CONFIG) }
        assertThrows(ProfileConflict::class.java) { regenerate(draft, old) }
        assertEquals("mode: rule", history.readText())
        assertEquals(metadata, undoPlan.readText())
        assertFalse(File(root, ".transaction").exists())
    }

    @Test fun downloadStagingSurvivesConcurrentStartupCleanup() {
        store.stage("mode: direct".byteInputStream(), true) { staged ->
            ProfileStaging.cleanup(temp.root)
            assertTrue(staged.isFile)
            store.install(staged, "Local")
        }
        assertEquals("mode: direct", store.read(active, CONFIG))
        assertFalse(root.list().orEmpty().any { it.startsWith(".incoming-") })
    }

    @Test fun overwritingDetachedHistoryReleasesItsSource() {
        val source = install("A")
        val composite = install("Plan", plan(source))
        store.write(composite, CONFIG, "mode: global".byteInputStream(), false)
        assertThrows(ProfileReferenced::class.java) { store.delete(latest(source)) }
        store.write(active, CONFIG, "mode: direct".byteInputStream(), false)
        store.delete(latest(source))
        store.restore(active)
        assertEquals("mode: global", store.read(active, CONFIG))
    }

    @Test fun interruptedMergeRecoversEvenAfterScratchCleanupAndPartialRollback() {
        val existing = install("Existing")
        val scratch = temp.newFolder(".backup-${UUID.randomUUID()}")
        val journal = File(root, ".transaction").apply { check(mkdir()) }
        val ids = List(3) { UUID.randomUUID().toString() }
        ids.forEachIndexed { index, id ->
            val revision = UUID.randomUUID().toString()
            File(journal, id).writeText(revision)
            if (index < 2) File(root, "$id.properties").writeText("revision=$revision")
            if (index == 0) {
                val dir = File(root, id).apply { check(mkdir()) }
                File(dir, CONFIG).writeText("mode: global")
            }
        }
        File(journal, "ready").writeText(ids.joinToString("\n", prefix = "merge\n"))
        cleanupBackupWork(temp.root)
        assertFalse(scratch.exists())
        assertTrue(store.hasActiveConfig())
        assertTrue(File(journal, "ready").exists())
        assertEquals(existing.name, store.currentName())
        assertFalse(journal.exists())
        assertEquals(listOf(existing), store.list())
        assertTrue(ids.all { !File(root, it).exists() && !File(root, "$it.properties").exists() })
        assertEquals("mode: rule", store.read(existing, CONFIG))
    }

    @Test fun invalidMergeJournalCannotRemoveExistingProfilesOrFollowLinks() {
        val original = install("Original")
        install("Active")
        val journal = File(root, ".transaction").apply { check(mkdir()) }
        val link = UUID.randomUUID().toString()
        Files.createSymbolicLink(File(root, link).toPath(), File(root, original.id).toPath())
        val revision = UUID.randomUUID().toString()
        File(root, "$link.properties").writeText("revision=$revision")
        File(journal, link).writeText(revision)
        File(journal, original.id).writeText(UUID.randomUUID().toString())
        for (id in listOf("../mihomo", "legacy", original.id, link, "$link\n$link")) {
            File(journal, "ready").writeText("merge\n$id")
            assertThrows(IllegalStateException::class.java) { store.list() }
            assertTrue(File(root, "${original.id}.properties").isFile)
            assertEquals("mode: rule", File(root, "${original.id}/$CONFIG").readText())
        }
    }

    @Test fun committedMergeSurvivesInterruptedJournalCleanup() {
        val first = install("First")
        install("Second")
        val before = store.list()
        val journal = File(root, ".transaction").apply { check(mkdir()) }
        File(journal, first.id).writeText(first.revision)
        assertEquals(before, store.list())
        assertFalse(journal.exists())
    }

    @Test fun subscriptionUndoPreservesCurrentSourceUsageAndManualProtection() {
        val original = install("Remote", url = "https://one.invalid/")
        val url = "https://two.invalid/"
        store.stage("mode: global".byteInputStream(), true) {
            store.refresh(original, it, url, "total=42", "New", 30)
        }
        repeat(2) {
            store.restore(active)
            assertEquals(url, store.source(active))
            assertEquals(42L, active.usage?.total)
            assertEquals("New", active.name)
            assertTrue(active.edited)
            assertEquals(0, active.minutes)
        }
    }

    @Test fun cancelledWriteRechecksAfterWaitingForSnapshotBeforeStartingJournal() {
        val before = install("Local")
        val job = Job()
        val copied = CountDownLatch(1)
        val input = object : ByteArrayInputStream("content".toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it < 0) copied.countDown() }
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val attempt = store.exclusiveSnapshot {
                val result = pool.submit {
                    assertThrows(CancellationException::class.java) {
                        store.write(before, "data", input, create = true) {
                            assertFalse(File(root, ".transaction").exists())
                            job.ensureActive()
                        }
                    }
                }
                assertTrue(copied.await(3, SECONDS))
                assertThrows(TimeoutException::class.java) { result.get(150, MILLISECONDS) }
                job.cancel()
                result
            }
            attempt.get(3, SECONDS)
            assertEquals(before, active)
            assertFalse(store.resolve(before, "data").exists())
            assertFalse(checkNotNull(root.list()).any { it.startsWith(".") })
        } finally {
            job.cancel()
            pool.shutdownNow()
        }
    }

    @Test fun cancelledUpdateWaitingForBackupCannotReplaceTheSubscriptionOrItsUndo() {
        val url = "https://source.invalid/"
        val original = install("Remote", url = url)
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        val before = active
        val job = Job()
        val staged = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val attempted = store.exclusiveSnapshot {
                val result = pool.submit {
                    store.stage("mode: direct".byteInputStream(), true) {
                        job.ensureActive()
                        staged.countDown()
                        assertThrows(CancellationException::class.java) {
                            store.refresh(before, it, url, null, "Changed", 15) { job.ensureActive() }
                        }
                    }
                }
                assertTrue(staged.await(3, SECONDS))
                assertThrows(TimeoutException::class.java) { result.get(150, MILLISECONDS) }
                job.cancel()
                result
            }
            attempted.get(3, SECONDS)
            assertEquals(before, active)
            assertEquals("mode: global", store.read(active, CONFIG))
            assertFalse(File(root, ".transaction").exists())
            store.restore(before)
            assertEquals("mode: rule", store.read(active, CONFIG))
        } finally {
            job.cancel()
            pool.shutdownNow()
        }
    }

    @Test fun cancellingAtTheLastPublicationStepRollsBackInstallAndRefresh() {
        val url = "https://source.invalid/"
        val original = install("Remote", url = url)
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        val before = active
        for (create in listOf(true, false)) {
            var checks = 0
            val checkActive = { if (++checks == 2) throw CancellationException() }
            assertThrows(CancellationException::class.java) {
                store.stage("mode: direct".byteInputStream(), true) {
                    if (create) store.install(it, "New", url, checkActive = checkActive)
                    else store.refresh(before, it, url, "total=42", "Changed", 15, checkActive)
                }
            }
            assertEquals(listOf(before), store.list())
            assertEquals("mode: global", store.read(active, CONFIG))
            assertTrue(root.list().orEmpty().none { it.startsWith(".") })
        }
        store.restore(before)
        assertEquals("mode: rule", store.read(active, CONFIG))
    }

    @Test fun failedFinalRenameRestoresExactRevisionAndKeepsHistory() {
        val original = install("A")
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        val before = active
        assertThrows(IllegalStateException::class.java) {
            store.write(before, "missing/file", "content".byteInputStream(), true)
        }
        assertEquals(before, active)
        assertFalse(File(root, ".transaction").exists())
        store.restore(before)
        assertEquals("mode: rule", store.read(active, CONFIG))
    }

    @Test fun recoverInterruptedPublicationAndKeepTheOnlyPreviousPlan() {
        val source = install("A")
        val composite = install("Plan", plan(source))
        store.write(composite, CONFIG, "mode: global".byteInputStream(), false)
        val before = active
        val id = before.id
        val journal = File(root, ".transaction")
        check(journal.mkdir())
        File(journal, "incoming").writeText("mode: direct")
        File(journal, "ready").writeText("$id\n1\n1\n1")
        for ((index, suffix) in listOf("properties", "previous", "previous.plan").withIndex()) {
            val file = File(root, "$id.$suffix")
            check(file.renameTo(File(journal, "old-$index")))
            if (index != 2) file.writeText("replacement")
        }
        val cold = store
        assertTrue(cold.hasActiveConfig())
        assertTrue(File(journal, "ready").exists())
        assertEquals(before.name, cold.currentName())
        assertFalse(journal.exists())
        assertEquals(before, active)
        assertEquals("mode: global", store.read(before, CONFIG))
        store.restore(before)
        assertEquals(plan(source), store.composite(active))
        assertEquals("mode: rule", store.read(active, CONFIG))
    }

    @Test fun completedRenameWinsEvenIfKilledBeforeJournalCleanup() {
        val original = install("A")
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        val committed = active
        val journal = File(root, ".transaction")
        check(journal.mkdir())
        File(journal, "ready").writeText("${original.id}\n1\n0\n0")
        File(journal, "old-0").writeText("name=obsolete")
        assertTrue(store.hasActiveConfig())
        assertTrue(File(journal, "ready").exists())
        assertEquals(committed, store.snapshot { store.list().single() })
        assertFalse(journal.exists())
        store.restore(committed)
        assertEquals("mode: rule", store.read(active, CONFIG))
    }

    @Test fun activeConfigProbeUsesOnlySelectedRegularFileEvenWithSnapshotLocked() {
        val cold = store
        assertFalse(cold.hasActiveConfig())
        val legacy = temp.newFolder("mihomo")
        File(legacy, CONFIG).writeText("mode: rule")
        assertTrue(cold.hasActiveConfig())
        val selected = install("Selected")
        val config = cold.resolve(selected, CONFIG)
        RandomAccessFile(File(root, "snapshot.lock"), "rw").use { lease ->
            lease.channel.lock().use {
                assertTrue(cold.hasActiveConfig())
                check(config.renameTo(File(root, ".missing")))
                assertFalse(cold.hasActiveConfig())
                check(config.mkdir())
                assertFalse(cold.hasActiveConfig())
            }
        }
    }

    @Test fun backupAllowsHintsButExcludesRefreshAndStructuralWrites() {
        val url = "https://source.invalid/"
        val remote = install("Remote", url = url)
        val plan = ComposeProfilePlan(listOf(remote.id)).encode().toString()
        val composite = install("Plan", plan)
        store.stage("mode: global".byteInputStream(), true) {
            store.updateComposite(composite, it, "Updated", plan)
        }
        val selected = active
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val started = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(4)
        val archive = temp.newFile()
        try {
            val export = pool.submit {
                store.writeBackup(archive, listOf(selected), null, false) { _, commit ->
                    store.stage("mode: direct".byteInputStream(), true) {
                        assertThrows(ProfileBusy::class.java) { store.refresh(remote, it, url, null, "Remote", 0) }
                    }
                    entered.countDown()
                    assertTrue(release.await(15, SECONDS))
                    store.stage("mode: rule".byteInputStream(), true, block = commit)
                }
            }
            assertTrue(entered.await(3, SECONDS))
            val refresh = pool.submit {
                store.stage("mode: direct".byteInputStream(), true) {
                    started.countDown()
                    store.refresh(remote, it, url, null, "Remote", 0)
                }
            }
            val edit = pool.submit {
                started.countDown()
                store.edit(selected, "Edited", 0)
            }
            assertTrue(started.await(3, SECONDS))
            assertEquals("Updated", pool.submit<String?> { store.currentName() }.get(3, SECONDS))
            assertTrue(pool.submit<Boolean> { store.canRestore(selected) }.get(3, SECONDS))
            assertThrows(TimeoutException::class.java) { refresh.get(150, MILLISECONDS) }
            assertThrows(TimeoutException::class.java) { edit.get(150, MILLISECONDS) }
            release.countDown()
            export.get(3, SECONDS)
            refresh.get(3, SECONDS)
            edit.get(3, SECONDS)
            assertEquals("Edited", active.name)
            assertEquals("mode: direct", store.read(latest(remote), CONFIG))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun startupExcludesRefreshButAllowsStagingReadersAndNestedSnapshots() {
        val url = "https://one.invalid/"
        val profile = install("Remote", url = url)
        val pool = Executors.newFixedThreadPool(2)
        val staged = CountDownLatch(1)
        try {
            store.beginSession()
            val update = store.snapshot {
                assertEquals(profile, store.snapshot { active })
                assertThrows(ProfileBusy::class.java) { store.delete(profile) }
                val future = pool.submit {
                    store.stage("mode: global".byteInputStream(), true) {
                        staged.countDown()
                        store.refresh(profile, it, url, null, "New", 15)
                    }
                }
                assertTrue(staged.await(3, SECONDS))
                assertThrows(TimeoutException::class.java) { future.get(150, MILLISECONDS) }
                assertEquals("Remote", pool.submit<String?> { store.currentName() }.get(3, SECONDS))
                assertEquals(url, pool.submit<String> { store.source(profile) }.get(3, SECONDS))
                future
            }
            update.get(3, SECONDS)
            assertEquals("mode: global", store.read(active, CONFIG))
            assertThrows(ProfileBusy::class.java) { store.delete(active) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun overlappingJvmLockFailsClosedAndLeavesHistoryIntact() {
        val original = install("A")
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        val before = active
        RandomAccessFile(File(root, "snapshot.lock"), "rw").use { lease ->
            lease.channel.lock().use {
                assertThrows(ProfileBusy::class.java) { store.restore(before) }
            }
        }
        assertEquals(before, active)
        store.restore(before)
        assertEquals("mode: rule", store.read(active, CONFIG))
    }
}
