package app.yoshisumi.kakushi

import androidx.compose.runtime.snapshots.Snapshot
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoResourcesTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }

    private fun add(name: String) {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, name, null) }
    }

    private fun staged() = temp.newFile().apply { writeText("new database") }

    @Test fun pickerCommitsAllDatabasesThroughAnAliasedPrivateDirectory() {
        val alias = File(temp.root, "alias")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), temp.newFolder().toPath())
        val local = ProfileStore(alias) { "Legacy" }
        local.stage("mode: rule".byteInputStream(), true) { local.install(it, "first", null) }
        for (phase in listOf("idle", "running")) for (name in geoFiles) {
            val state = Dashboard().apply { servicePhase(phase, 1) }
            val edit = checkNotNull(ProfileEditSession.capture(state))
            val request = local.geoResources()!!.request(name, edit)
            val file = local.createGeoStaging().apply { writeText("$phase:$name") }
            request.install(local, file)
            assertFalse(file.exists())
            assertEquals("$phase:$name", File(local.current(), name).readText())
        }
    }

    @Test fun pickerStillRejectsASymlinkInPlaceOfTheStagedFile() {
        add("first")
        val source = staged()
        val link = File(temp.root, "geo-link.tmp")
        java.nio.file.Files.createSymbolicLink(link.toPath(), source.toPath())
        val request = store.geoResources()!!.request("ASN.mmdb")
        assertThrows(IllegalArgumentException::class.java) { request.install(store, link) }
        assertEquals("new database", source.readText())
        assertFalse(File(store.current(), "ASN.mmdb").exists())
    }

    @Test fun metadataAndInstallUseSameAliasAndKeepCase() {
        assertNull(store.geoResources())
        add("first")
        val db = File(store.current(), "GeoIP.MetaDB").apply { writeText("old") }
        File(store.current(), "ASN.mmdb").mkdir()
        val geo = store.geoResources()!!
        assertEquals(mapOf("Country.mmdb" to GeoFile(db.name, 3, db.lastModified())), geo.installed)
        geo.request("Country.mmdb").install(store, staged())
        assertEquals("new database", db.readText())
        assertFalse(File(store.current(), "Country.mmdb").exists())
        assertEquals(db.length(), store.geoResources()!!.installed.getValue("Country.mmdb").bytes)
        add("second")
        assertTrue(store.geoResources()!!.installed.isEmpty())
    }

    @Test fun firstRawNameWinsAcrossAllAliasesAndCaseVariants() {
        add("first")
        val dir = store.current()
        val rows = mapOf(
            "Country.mmdb" to listOf("GEOIP.metadb", "GeoIP.db", "GeoIP.mmdb", "country.MMDB"),
            "GeoSite.dat" to listOf("GEOSITE.dat", "geoSite.DAT"),
            "ASN.mmdb" to listOf("Asn.mmdb", "asn.MMDB"),
        )
        assertTrue(File(dir, "ASN.mmdb").mkdir())
        for ((name, variants) in rows) {
            variants.reversed().forEach { File(dir, it).writeText(it) }
            val geo = store.geoResources()!!
            assertEquals(variants.first(), geo.installed.getValue(name).name)
            geo.request(name).install(store, staged())
            assertEquals("new database", File(dir, variants.first()).readText())
            variants.drop(1).forEach { assertEquals(it, File(dir, it).readText()) }
        }
        assertThrows(IllegalArgumentException::class.java) { store.geoResources()!!.request(CONFIG) }
    }

    @Test fun legacyGeoIpDataIsIgnoredAndPreserved() {
        add("first")
        val old = File(store.current(), "GeoIP.dat").apply { writeText("legacy") }
        val geo = store.geoResources()!!
        assertTrue(geo.installed.isEmpty())
        assertNull(geoKind("GEOIP.DAT"))
        assertEquals("Country.mmdb", geoKind("GeoIP.mmdb"))
        assertThrows(IllegalArgumentException::class.java) { geo.request(old.name) }
        geo.request("Country.mmdb").install(store, staged())
        assertEquals("legacy", old.readText())
    }

    @Test fun changedWinnerWithoutRevisionChangeRejectsCommit() {
        add("first")
        val old = File(store.current(), "country.mmdb").apply { writeText("old") }
        val request = store.geoResources()!!.request("Country.mmdb")
        request.resolve(store)
        val winner = File(store.current(), "GeoIP.db").apply { writeText("other") }
        assertThrows(ProfileConflict::class.java) { request.install(store, staged()) }
        assertEquals("old", old.readText())
        assertEquals("other", winner.readText())
    }

    @Test fun databaseAppearingAtFinalCancellationCheckIsNotOverwritten() {
        add("first")
        val request = store.geoResources()!!.request("Country.mmdb")
        val db = File(store.current(), "Country.mmdb")
        var checks = 0
        assertThrows(ProfileConflict::class.java) {
            request.install(store, staged()) { if (++checks == 2) db.writeText("other") }
        }
        assertEquals("other", db.readText())
        assertNotNull(request.resolve(store))
    }

    @Test fun winningLinkCannotRedirectOrFallThroughToAnotherAlias() {
        add("first")
        val profile = store.list().single()
        val other = staged()
        val db = File(store.current(), "country.mmdb").apply { writeText("old") }
        val link = File(store.current(), "GeoIP.db")
        java.nio.file.Files.createSymbolicLink(link.toPath(), other.toPath())
        assertThrows(IllegalArgumentException::class.java) { store.geoResources() }
        assertThrows(IllegalArgumentException::class.java) { store.installGeo(profile, "Country.mmdb", staged()) }
        assertEquals("old", db.readText())
        assertTrue(other.delete())
        assertThrows(IllegalArgumentException::class.java) { store.installGeo(profile, "GeoIP.db", staged()) }
        assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
    }

    @Test fun staleRevisionIsRejectedEvenWithCurrentGeneration() {
        add("first")
        val before = store.geoResources()!!
        store.edit(before.profile, "renamed", 0)
        val request = before.copy(generation = ProfileStore.selectionGeneration).request("Country.mmdb")
        assertThrows(ProfileConflict::class.java) { request.resolve(store) }
    }

    @Test fun returningToUneditedProfileInvalidatesPicker() {
        add("first")
        val geo = store.geoResources()!!
        val request = geo.request("GeoSite.dat")
        add("second")
        assertThrows(ProfileConflict::class.java) { request.resolve(store) }
        store.select(geo.profile)
        assertEquals(geo.profile.revision, store.geoResources()!!.profile.revision)
        assertThrows(ProfileConflict::class.java) { request.install(store, staged()) }
        assertFalse(File(store.current(), "GeoSite.dat").exists())
    }

    @Test fun serviceRebindWhilePickingDoesNotInvalidateAnUnchangedTarget() {
        add("first")
        val request = store.geoResources()!!.request("Country.mmdb")
        // ProxyClient also invalidates list caches when the idle service is recreated.
        ProfileStore.changes.value++
        request.install(store, staged())
        assertEquals("new database", File(store.current(), "Country.mmdb").readText())
    }

    @Test fun switchingAfterPreflightStillFailsInsideTheCommitLock() {
        add("first")
        val request = store.geoResources()!!.request("GeoSite.dat")
        val checked = request.resolve(store)
        add("second")
        assertThrows(ProfileConflict::class.java) { store.installGeo(checked, "GeoSite.dat", staged()) }
        val previous = ProfileStore.selectionGeneration
        store.select(checked)
        assertThrows(ProfileConflict::class.java) { store.installGeo(checked, "GeoSite.dat", staged(), previous) }
        assertFalse(store.resolve(checked, "GeoSite.dat").exists())
    }

    @Test fun unrelatedSettingsAndListInvalidationsDoNotDiscardAFile() {
        add("first")
        val request = store.geoResources()!!.request("GeoSite.dat")
        store.exclusive { Unit }
        request.install(store, staged())
        assertTrue(File(store.current(), "GeoSite.dat").isFile)
    }

    @Test fun cancelledVerificationCannotCommitTheStagedDatabase() {
        add("first")
        val request = store.geoResources()!!.request("GeoSite.dat")
        var checks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            request.install(store, staged()) { if (++checks > 1) throw java.util.concurrent.CancellationException() }
        }
        assertFalse(File(store.current(), "GeoSite.dat").exists())
        assertNotNull(request.resolve(store))
    }

    @Test fun concurrentReplacementDuringVerificationWins() {
        add("first")
        val request = store.geoResources()!!.request("Country.mmdb")
        val profile = request.resolve(store)
        store.installGeo(profile, "Country.mmdb", staged().apply { writeText("other") })
        assertThrows(ProfileConflict::class.java) { request.install(store, staged()) }
        assertEquals("other", File(store.current(), "Country.mmdb").readText())
    }

    @Test fun sessionStartedWhilePickingBlocksInstall() {
        add("first")
        val request = store.geoResources()!!.request("ASN.mmdb")
        RandomAccessFile(File(temp.root, "profiles/session.lock"), "rw").use { lease ->
            lease.channel.lock().use {
                assertThrows(ProfileBusy::class.java) { request.install(store, staged()) }
            }
        }
        assertFalse(File(store.current(), "ASN.mmdb").exists())
    }

    @Test fun onlyTheExplicitRunningPickerCanReplaceTheSavedDatabase() {
        add("first")
        val alias = File(store.current(), "GeoIP.db").apply { writeText("old") }
        val live = temp.newFolder("concord", store.current().name).resolve(alias.name).apply { writeText("live") }
        val state = Dashboard().apply { servicePhase("running", 41L) }
        store.beginSession()
        val geo = store.geoResources()!!
        val request = geo.request("Country.mmdb", ProfileEditSession.capture(state)!!)
        val staleIdle = Dashboard().apply { servicePhase("idle", 40L) }
        val offline = geo.request("Country.mmdb", ProfileEditSession.capture(staleIdle)!!)
        assertThrows(ProfileBusy::class.java) { offline.install(store, staged()) }
        assertThrows(ProfileBusy::class.java) { geo.request("Country.mmdb").install(store, staged()) }
        assertThrows(ProfileBusy::class.java) { store.installGeo(geo.profile, "Country.mmdb", staged()) }
        assertThrows(IllegalArgumentException::class.java) { request.install(store, live) }
        state.phase = "checking"
        assertThrows(ProfileConflict::class.java) { request.resolve(store) }
        state.servicePhase("running", 41L)
        val version = ProfileStore.changes.value
        request.install(store, staged())
        assertEquals(version + 1, ProfileStore.changes.value)
        assertNotEquals(geo.profile.revision, store.geoResources()!!.profile.revision)
        assertEquals("new database", alias.readText())
        assertEquals("live", live.readText())
        assertThrows(ProfileConflict::class.java) { request.install(store, staged()) }
    }

    @Test fun pickerCannotAcquireAnOnlineSessionAfterLaunchOrFollowAReconnect() {
        add("first")
        val geo = store.geoResources()!!
        val state = Dashboard()
        for (phase in listOf("checking", "starting", "stopping", "running")) {
            state.servicePhase(phase, 0L)
            assertNull(ProfileEditSession.capture(state))
        }
        state.servicePhase("idle", 1L)
        val offline = geo.request("GeoSite.dat", ProfileEditSession.capture(state)!!)
        state.servicePhase("running", 1L)
        assertThrows(ProfileConflict::class.java) { offline.install(store, staged()) }
        val online = geo.request("GeoSite.dat", ProfileEditSession.capture(state)!!)
        state.preparing = true
        assertNull(ProfileEditSession.capture(state))
        assertThrows(ProfileConflict::class.java) { online.resolve(store) }
        state.preparing = false
        state.importing = true
        assertNull(ProfileEditSession.capture(state))
        assertThrows(ProfileConflict::class.java) { online.resolve(store) }
        state.importing = false
        state.servicePhase("idle", 1L)
        assertThrows(ProfileConflict::class.java) { online.install(store, staged()) }
        state.servicePhase("running", 2L)
        assertThrows(ProfileConflict::class.java) { online.install(store, staged()) }
        assertFalse(store.current().resolve("GeoSite.dat").exists())
    }

    @Test fun pickerWaitsForThePageAndServiceToRebindBeforeAcceptingTheResult() = runBlocking {
        val state = Dashboard().apply { servicePhase("running", 7L) }
        val tasks = ResourceTasks(this)
        val ready = async(start = CoroutineStart.UNDISPATCHED) { tasks.awaitPicker(state) }
        assertFalse(ready.isCompleted)
        Snapshot.withMutableSnapshot {
            state.phase = "checking"
            tasks.started = true
        }
        yield()
        assertFalse(ready.isCompleted)
        Snapshot.withMutableSnapshot { state.servicePhase("running", 7L) }
        ready.await()
    }

    @Test fun finalSessionChangeOrCancellationRollsBackMetadataAndLeavesTheOldDatabase() {
        add("first")
        val old = store.current().resolve("ASN.mmdb").apply { writeText("old") }
        val geo = store.geoResources()!!
        val state = Dashboard().apply { servicePhase("running", 12L) }
        val request = geo.request("ASN.mmdb", ProfileEditSession.capture(state)!!)
        store.beginSession()
        val version = ProfileStore.changes.value
        var checks = 0
        assertThrows(CancellationException::class.java) {
            request.install(store, staged()) { if (++checks == 2) throw CancellationException() }
        }
        checks = 0
        assertThrows(ProfileConflict::class.java) {
            request.install(store, staged()) { if (++checks == 2) state.servicePhase("running", 13L) }
        }
        assertEquals(version, ProfileStore.changes.value)
        assertEquals(geo.profile, store.list().single())
        assertEquals("old", old.readText())
        assertFalse(temp.root.resolve("profiles/.transaction").exists())
    }

    @Test fun onlinePickerRejectsAnAliasChangeOrRoundTripThroughAnotherProfile() {
        add("first")
        val geo = store.geoResources()!!
        val state = Dashboard().apply { servicePhase("running", 3L) }
        val edit = ProfileEditSession.capture(state)!!
        val request = geo.request("Country.mmdb", edit)
        val second = geo.request("ASN.mmdb", edit)
        val alias = File(store.current(), "GeoIP.db")
        var checks = 0
        assertThrows(ProfileConflict::class.java) {
            request.install(store, staged()) { if (++checks == 2) alias.writeText("winner") }
        }
        assertEquals("winner", alias.readText())
        add("second")
        store.select(geo.profile)
        assertThrows(ProfileConflict::class.java) { second.install(store, staged()) }
        assertFalse(store.current().resolve("ASN.mmdb").exists())
    }
}
