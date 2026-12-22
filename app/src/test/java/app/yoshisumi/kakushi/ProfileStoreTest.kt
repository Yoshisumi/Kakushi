package app.yoshisumi.kakushi

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }

    private fun install(name: String, url: String? = null) {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, name, url) }
    }

    private fun incoming() = IncomingImport().apply {
        assertTrue(open(AutomationLink("https://example.org/a", "example.org", "example.org")))
        assertNotNull(submit(Dashboard().apply { phase = "idle" }))
    }

    @Test fun leavingExternalImportBeforePublicationRollsBackTheStagedProfile() {
        install("Existing")
        val original = store.list().single()
        val request = incoming()
        assertThrows(CancellationException::class.java) {
            store.stage("mode: global".byteInputStream(), true) { staged ->
                store.install(staged, "Incoming", beforePublish = {
                    assertTrue(request.dismiss())
                    request.beforePublish()
                }, checkActive = request::checkActive)
            }
        }
        assertEquals(original.id, store.list().single().id)
        assertEquals("Existing", store.currentName())
        assertTrue(File(temp.root, "profiles").list()!!.none { it.startsWith(".incoming-") })
    }

    @Test fun backCannotDismissAnExternalImportBetweenPublicationAndItsResult() {
        val request = incoming()
        store.stage("mode: rule".byteInputStream(), true) { staged ->
            store.install(staged, "Incoming", beforePublish = {
                request.beforePublish()
                assertFalse(request.dismiss())
            }, checkActive = request::checkActive)
        }
        assertFalse(request.dismiss())
        request.complete(true)
        assertEquals("Incoming", store.currentName())
        assertEquals(R.string.automation_imported, request.message)
        assertTrue(request.dismiss())
    }

    @Test fun cancellationDuringDownloadStopsBeforeNativeParsingAndCleansStaging() {
        val request = incoming()
        val stream = object : java.io.ByteArrayInputStream(ByteArray(128 * 1024)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertTrue(request.dismiss())
                return super.read(b, off, len)
            }
        }
        assertThrows(CancellationException::class.java) {
            store.stageLinks(stream, true, request::checkActive) { fail("must not install") }
        }
        assertTrue(stream.available() > 0)
        assertTrue(store.list().isEmpty())
        assertTrue(File(temp.root, "profiles").list()!!.none { it.startsWith(".incoming-") })
    }

    @Test fun legacyAndNewProfilesStayIndependentAcrossReaders() {
        val old = temp.newFolder("mihomo")
        File(old, CONFIG).writeText("mode: global")
        val reader = store
        assertEquals("Legacy", reader.currentName())
        install("New")
        assertEquals("New", reader.currentName())
        assertNotEquals(old, reader.current())
        store.select(store.list().single { it.name == "Legacy" })
        assertEquals(old, reader.current())
        assertEquals("mode: global", File(old, CONFIG).readText())
        store.delete(store.list().single { it.active })
        assertEquals("New", reader.currentName())
        store.delete(store.list().single())
        assertNull(reader.currentName())
    }

    @Test fun pendingUpdateCannotReplaceAnEditedSubscription() {
        install("Online", "https://example.org/remote")
        store.edit(store.list().single(), "Online", 15)
        val snapshot = store.list().single()
        assertFalse(snapshot.due(snapshot.updated + 899999))
        assertTrue(snapshot.due(snapshot.updated + 900000))
        store.write(snapshot, CONFIG, "mode: direct".byteInputStream(), false)
        assertThrows(ProfileConflict::class.java) {
            store.stage("mode: global".byteInputStream(), true) {
                store.refresh(snapshot, it, "https://example.org", null, "Online", 15)
            }
        }
        val latest = store.list().single()
        assertEquals("mode: direct", store.read(latest, CONFIG))
        assertTrue(latest.edited)
        assertEquals(0, latest.minutes)
    }

    @Test fun fileManagementDoesNotEscapeOrOverwrite() {
        install("Files")
        val profile = store.list().single()
        for (path in listOf("../active", "/etc/passwd", "a/../../x", "cache.db", "..\\active"))
            assertThrows(IllegalArgumentException::class.java) { store.resolve(profile, path) }
        Files.createSymbolicLink(File(store.current(), "link").toPath(), temp.root.toPath())
        assertThrows(IllegalArgumentException::class.java) { store.resolve(profile, "link/secret") }
        assertThrows(IllegalArgumentException::class.java) {
            store.write(profile, CONFIG, "mode: global".byteInputStream(), true)
        }
        assertEquals("mode: rule", store.read(profile, CONFIG))
    }

    @Test fun localCopyIncludesResourcesWithoutSubscriptionOrCache() {
        install("Source", "https://example.org")
        File(store.current(), "cache.db").writeText("cache")
        File(store.current(), "rules").mkdir()
        File(store.current(), "rules/extra.txt").writeText("extra")
        store.duplicate(store.list().single(), "Copy")
        val copy = store.list().single { !it.active }
        assertNull(copy.host)
        assertEquals("extra", store.read(copy, "rules/extra.txt"))
        store.select(copy)
        assertFalse(File(store.current(), "cache.db").exists())
    }

    @Test fun upgradeFrom032KeepsEncryptedSubscriptionExportableAndRejectsRefresh() {
        install("Old", "https://example.org/sub")
        val original = File(store.current(), CONFIG)
        for (bytes in listOf(
            "-----BEGIN AGE ENCRYPTED FILE-----\nYWdl\n-----END AGE ENCRYPTED FILE-----\n".encodeToByteArray(),
            "age-encryption.org/v1\n".encodeToByteArray() + byteArrayOf(0, -1),
        )) {
            original.writeBytes(bytes)
            val profile = store.list().single()
            assertTrue(profile.active)
            assertTrue(profile.encrypted)
            assertFalse(profile.batchEligible)
            assertFalse(profile.copy(minutes = 15).due(Long.MAX_VALUE))
            val blocked = assertThrows(EncryptedProfile::class.java) { store.read(profile, CONFIG) }
            assertEquals(R.string.concord_encrypted, profileError(blocked))
            assertEquals(R.string.concord_encrypted, serviceError("concord_encrypted"))
            assertThrows(EncryptedProfile::class.java) {
                store.write(profile, CONFIG, "mode: direct".byteInputStream(), false)
            }
            val preview = store.previewProfile(profile, { _, _ -> fail() }) { error("encrypted") }
            assertEquals("concord_encrypted", preview.getString("error"))
            assertThrows(EncryptedProfile::class.java) {
                store.stage("mode: global".byteInputStream(), true, subscription = true) {
                    store.refresh(profile, it, store.source(profile), null, "New", 15)
                }
            }
            assertEquals(profile, store.list().single())
            assertFalse(store.canRestore(profile))
            store.openForExport(profile, CONFIG).use { assertArrayEquals(bytes, it.readBytes()) }
        }
    }

    @Test fun rejectsErrorBodiesAndEncryptedProfiles() {
        val header = "-----BEGIN AGE ENCRYPTED FILE-----"
        val end = "-----END AGE ENCRYPTED FILE-----"
        for (data in listOf("$header\r\nYWdl\r\n$end\r\n", "", "invalid", "<html>Error: expired</html>", "$header\nYWdl", "$header\n$end",
            "$header\nYWdl\n$end\nmode: rule", "mode: \u0000")) {
            assertThrows(IllegalArgumentException::class.java) {
                store.stage(data.byteInputStream(), true) { fail() }
            }
        }
    }

    @Test fun subscriptionReplacesOnlyValidatedSnapshotsAndCanRollBack() {
        install("Live", "https://example.org/sub")
        val saved = store.list().single()
        val parsing = ProfileStore(temp.root, validate = { file, remote ->
            assertTrue(remote.subscription)
            require(!file.readText().endsWith("["))
        }) { "Old" }
        assertThrows(IllegalArgumentException::class.java) {
            parsing.stage("proxies: [".byteInputStream(), true, subscription = true) { fail() }
        }
        assertFalse(store.canRestore(saved))
        val url = store.source(saved)
        // Stand in for an active :concord holding the lease on structural edits.
        java.io.RandomAccessFile(File(temp.root, "profiles/session.lock"), "rw").use { lease ->
            lease.channel.lock().use {
                parsing.stage("mode: global".byteInputStream(), true, subscription = true) { file ->
                    parsing.refresh(saved, file, url, null, "Live", 15)
                }
            }
        }
        val next = store.list().single()
        assertTrue(store.canRestore(next))
        assertEquals("mode: global", store.read(next, CONFIG))
        store.restore(next)
        val restored = store.list().single()
        assertEquals("mode: rule", store.read(restored, CONFIG))
        assertTrue(restored.edited)
        assertEquals(0, restored.minutes)
    }

    @Test fun geoOnlyReplacesAllowedNamesAndRespectsCase() {
        install("Geo")
        val profile = store.list().single()
        val old = File(store.current(), "geosite.DAT").apply { writeText("previous") }
        val staged = temp.newFile().apply { writeText("new") }
        assertThrows(IllegalArgumentException::class.java) { store.installGeo(profile, CONFIG, staged) }
        assertThrows(IllegalArgumentException::class.java) { store.installGeo(profile, "../GeoSite.dat", staged) }
        store.installGeo(profile, "GeoSite.dat", staged)
        assertEquals("new", old.readText())
        assertThrows(ProfileConflict::class.java) {
            store.write(profile, "geosite.DAT", "stale draft".byteInputStream(), false)
        }
        store.installGeo(store.list().single(), "geoip.metadb", temp.newFile().apply { writeText("db") })
        assertEquals("db", File(store.current(), "geoip.metadb").readText())
    }

    @Test fun activeRulePreviewAndSaveWorkUnderTheLeaseWithoutChangingYamlOrSessionFiles() {
        install("Other")
        install("Selected", "https://example.org/sub")
        val active = store.list().single { it.active }
        val other = store.list().single { !it.active }
        val live = temp.newFolder("concord", active.id).resolve(CONFIG).apply { writeText("live") }
        val state = Dashboard().apply { servicePhase("running", 42L) }
        val edit = ProfileEditSession.capture(state)!!
        val draft = ProfileEffectsDraft().apply { loaded(active, "") }
        val inactive = ProfileEffectsDraft().apply { loaded(other, "") }
        assertTrue(draft.editable(state))
        assertFalse(inactive.editable(state))
        store.beginSession()
        val text = "DOMAIN,example.invalid,REJECT"
        val rules = extraRuleLines(text)
        val version = ProfileStore.changes.value
        val preview = ExtraRulePreview(text, version, overrideQueue.snapshot.value,
            summary = store.previewProfile(active, { _, _ -> fail() }) { directory ->
                assertEquals(store.current(), directory)
                JSONObject()
            })
        assertTrue(preview.accepts(text))
        assertThrows(ProfileBusy::class.java) { store.setExtraRules(active, rules) }
        assertThrows(ProfileBusy::class.java) { store.select(other) }
        assertThrows(ProfileBusy::class.java) { store.delete(active) }
        assertThrows(ProfileConflict::class.java) { store.setExtraRules(other, rules, edit, preview::current) }
        store.setExtraRules(active, rules, edit, preview::current)
        val next = store.list().single { it.active }
        assertEquals(version + 1, ProfileStore.changes.value)
        assertFalse(preview.current())
        assertNotEquals(active.revision, next.revision)
        assertEquals(rules, store.extraRules(next))
        assertEquals("mode: rule", store.read(next, CONFIG))
        assertFalse(store.canRestore(next))
        assertEquals("live", live.readText())
        assertTrue(store.extraRules(other).isEmpty())
        store.setExtraRules(next, emptyList(), edit) { true }
        assertTrue(store.extraRules(store.list().single { it.active }).isEmpty())
    }

    @Test fun onlineWritesCannotReenterABackupOrPublishStaleRulesAfterSync() {
        install("Selected")
        val state = Dashboard().apply { servicePhase("running", 9L) }
        val edit = ProfileEditSession.capture(state)!!
        val geo = store.geoResources()!!
        val rules = listOf("DOMAIN,example.invalid,REJECT")
        val staged = temp.newFile().apply { writeText("new") }
        store.exclusiveSnapshot {
            assertThrows(ProfileBusy::class.java) { store.setExtraRules(geo.profile, rules, edit) { true } }
            assertThrows(ProfileBusy::class.java) { geo.request("GeoSite.dat", edit).install(store, staged) }
        }
        assertTrue(staged.isFile)
        val version = ProfileStore.changes.value
        var checks = 0
        assertThrows(ProfileConflict::class.java) {
            store.setExtraRules(geo.profile, rules, edit) { ++checks == 1 }
        }
        checks = 0
        assertThrows(ProfileConflict::class.java) {
            store.setExtraRules(geo.profile, rules, edit) {
                if (++checks == 2) state.servicePhase("running", 10L)
                true
            }
        }
        assertEquals(version, ProfileStore.changes.value)
        assertEquals(geo.profile, store.list().single())
        assertTrue(store.extraRules(geo.profile).isEmpty())
        assertFalse(store.current().resolve("GeoSite.dat").exists())
        assertFalse(temp.root.resolve("profiles").list()!!.any { it.startsWith(".write-") })
    }

    @Test fun onlineRulesAndGeoWaitForStartupAndOnlyOneCanPublishTheSameRevision() {
        install("Selected")
        val geo = store.geoResources()!!
        val state = Dashboard().apply { servicePhase("running", 77L) }
        val edit = ProfileEditSession.capture(state)!!
        val request = geo.request("GeoSite.dat", edit)
        val staged = temp.newFile().apply { writeText("database") }
        val rules = listOf("DOMAIN,example.invalid,DIRECT")
        val version = ProfileStore.changes.value
        val started = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        fun submit(write: () -> Unit) = pool.submit<Boolean> {
            started.countDown()
            try { write(); true } catch (_: ProfileConflict) { false }
        }
        store.beginSession()
        try {
            val attempts = store.snapshot {
                val attempts = listOf(
                    submit { request.install(store, staged) },
                    submit { store.setExtraRules(geo.profile, rules, edit) { true } },
                )
                assertTrue(started.await(3, TimeUnit.SECONDS))
                attempts.forEach { assertThrows(TimeoutException::class.java) { it.get(100, TimeUnit.MILLISECONDS) } }
                assertEquals(version, ProfileStore.changes.value)
                attempts
            }
            val results = attempts.map { it.get(3, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it })
            assertEquals(version + 1, ProfileStore.changes.value)
            val latest = store.list().single()
            assertEquals(results[0], store.current().resolve("GeoSite.dat").isFile)
            assertEquals(results[1], store.extraRules(latest) == rules)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun exportRejectsStaleSelectionsAndPinsTheOpenedFileWithoutBlockingUpdates() {
        install("Source")
        val profile = store.list().single()
        store.openForExport(profile, CONFIG).use { stream ->
            store.write(profile, CONFIG, "mode: global".byteInputStream(), false)
            assertEquals("mode: rule", stream.readBytes().decodeToString())
        }
        assertThrows(ProfileConflict::class.java) { store.openForExport(profile, CONFIG).close() }
        store.openForExport(store.list().single(), CONFIG).use {
            assertEquals("mode: global", it.readBytes().decodeToString())
        }
    }

    @Test fun reusingAFileNameNeverReauthorizesThePreviousEditor() {
        install("Files")
        fun latest() = store.list().single()
        store.manage(latest(), "rules", mkdir = true)
        store.write(latest(), "rules/a", "old".byteInputStream(), true)
        val original = latest()
        store.manage(original, "rules/a", newName = "b")
        store.write(latest(), "rules/a", "new".byteInputStream(), true)
        assertThrows(ProfileConflict::class.java) {
            store.write(original, "rules/a", "wrong".byteInputStream(), false)
        }
        assertEquals("old", store.read(latest(), "rules/b"))
        assertEquals("new", store.read(latest(), "rules/a"))
        val beforeRemove = latest()
        store.manage(beforeRemove, "rules/a")
        assertThrows(ProfileConflict::class.java) { store.manage(beforeRemove, "rules/b") }
        assertEquals("old", store.read(latest(), "rules/b"))
    }
}
