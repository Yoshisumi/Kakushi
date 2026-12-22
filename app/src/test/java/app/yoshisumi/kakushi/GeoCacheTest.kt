package app.yoshisumi.kakushi

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }

    private fun addProfile(): File {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "test", null) }
        return temp.root.resolve("concord/${store.current().name}").apply { mkdirs() }
    }

    @Test fun restartAndRemoteStatusUseOnlyEffectiveGlobalDatabases() {
        addProfile()
        val name = "ASN.mmdb"
        val before = store.launchInputs()
        val dir = store.globalGeoStore().directory
        assertTrue(dir.mkdir())
        val shared = dir.resolve("0-$name").apply { writeText("global") }
        dir.resolve("$name.current").writeText("0:mirror")
        assertNotEquals(before, store.launchInputs())
        val read = remoteEdit("settings.read", JSONObject().put("section", "GEO"), false)
        val geo = store.geoResources()!!
        val reply = read.geoReply(geo, false, 2L).put("restart", false)
        RemoteSection.GEO.checkSettingsReply(reply)
        val meta = reply.getJSONObject("values").getJSONObject(name)
        assertTrue(meta.getBoolean("global"))
        assertTrue(meta.getBoolean("cached")) // Older peers must not label it as manual.
        meta.put("global", "true")
        assertThrows(DeviceControlFailure::class.java) { RemoteSection.GEO.checkSettingsReply(reply) }
        geo.request(name).install(store, temp.newFile().apply { writeText("manual") })
        val pinned = store.launchInputs()
        shared.writeText("global update")
        assertEquals(pinned, store.launchInputs())
        assertFalse(store.geoResources()!!.installed.getValue(name).global)
    }

    @Test fun concordDefaultsAreScopedToTheSelectedProfileAndNeverBecomeWriteTargets() {
        val home = addProfile()
        val files = mapOf("Country.mmdb" to "geoip.metadb", "ASN.mmdb" to "ASN.mmdb", "GeoSite.dat" to "GeoSite.dat")
        files.values.forEach { home.resolve(it).writeText(it) }
        val geo = store.geoResources()!!
        for ((kind, name) in files) {
            val file = home.resolve(name)
            assertEquals(GeoFile(name, file.length(), file.lastModified(), cached = true), geo.installed[kind])
            assertNull(geo.request(kind).target)
            assertNull(RemoteGeoSource.selected(store, kind))
        }
        val kind = "Country.mmdb"
        val request = geo.request(kind)
        home.resolve("geoip.metadb").writeText("updated")
        request.install(store, temp.newFile().apply { writeText("manual") })
        assertEquals("updated", home.resolve("geoip.metadb").readText())
        assertEquals("manual", store.current().resolve(kind).readText())
        assertFalse(store.geoResources()!!.installed.getValue(kind).cached)
        assertNotNull(RemoteGeoSource.selected(store, kind))
        addProfile()
        assertTrue(store.geoResources()!!.installed.isEmpty())
    }

    @Test fun cacheDoesNotMaskConcurrentManualImportOrAlterAliasChecks() {
        val home = addProfile()
        home.resolve("geoip.metadb").writeText("cache")
        val request = store.geoResources()!!.request("Country.mmdb")
        val alias = store.current().resolve("GeoIP.db")
        var checks = 0
        assertThrows(ProfileConflict::class.java) {
            request.install(store, temp.newFile().apply { writeText("new") }) {
                if (++checks == 2) alias.writeText("winner")
            }
        }
        assertEquals("winner", alias.readText())
        assertEquals("cache", home.resolve("geoip.metadb").readText())
        assertEquals(alias.name, store.geoResources()!!.installed.getValue("Country.mmdb").name)
    }

    @Test fun legacyUsesMihomoHomeAndOnlyConcordAliasesInRawOrder() {
        temp.newFolder("mihomo").resolve(CONFIG).writeText("mode: rule")
        val home = temp.newFolder("concord", "mihomo")
        listOf("GEOIP.MMDB", "GeoIP.dat", "geoip.db", "GEOIP.metadb", "geosite.DAT", ".staged-ASN.mmdb")
            .forEach { home.resolve(it).writeText(it) }
        home.resolve("ASN.mmdb").createNewFile()
        val files = store.geoResources()!!.installed
        assertEquals("GEOIP.metadb", files["Country.mmdb"]?.name)
        assertEquals("geosite.DAT", files["GeoSite.dat"]?.name)
        assertNull(files["ASN.mmdb"])
    }

    @Test fun removedOverrideDoesNotHideIndependentCacheOrExposeSnapshot() {
        val home = addProfile()
        home.resolve("Country.mmdb").writeText("old copy")
        home.resolve("geoip.metadb").writeText("cache")
        home.resolve(".kakushi-snapshots-v1").writeText("""{"Country.mmdb":{"Old":"owned","Next":"","Cache":""}}""")
        assertEquals("geoip.metadb", store.geoResources()!!.installed["Country.mmdb"]?.name)
        assertEquals("old copy", home.resolve("Country.mmdb").readText())
    }

    @Test fun remoteStatusPinsSourceAndDoesNotDiscloseRuntimeName() {
        val home = addProfile()
        val file = home.resolve("geoip.metadb").apply { writeText("cache") }
        val read = remoteEdit("settings.read", JSONObject().put("section", "GEO"), false)
        val geo = store.geoResources()!!
        val reply = read.geoReply(geo, false, 4L).put("restart", false)
        RemoteSection.GEO.checkSettingsReply(reply)
        val meta = reply.getJSONObject("values").getJSONObject("Country.mmdb")
        assertTrue(meta.getBoolean("cached"))
        assertEquals(file.length(), meta.getLong("size"))
        assertEquals(file.lastModified(), meta.getLong("time"))
        assertFalse(reply.toString().contains(file.name))
        val copy = geo.installed.getValue("Country.mmdb").copy(cached = false)
        val manual = read.geoReply(geo.copy(installed = mapOf("Country.mmdb" to copy)), false, 4L)
        assertNotEquals(reply.getString("version"), manual.getString("version"))
        meta.remove("cached")
        RemoteSection.GEO.checkSettingsReply(reply)
        meta.put("cached", "true")
        assertThrows(DeviceControlFailure::class.java) { RemoteSection.GEO.checkSettingsReply(reply) }
    }

    @Test fun linksAndPrivateSnapshotArtifactsAreNotCaches() {
        val home = addProfile()
        val other = temp.newFile().apply { writeText("private") }
        Files.createSymbolicLink(home.resolve("Country.mmdb").toPath(), other.toPath())
        home.resolve("geoip.metadb").writeText("fallback")
        home.resolve(".kakushi-original-ASN.mmdb").writeText("backup")
        home.resolve("GeoSite.dat").writeText("stale manual copy")
        home.resolve(".kakushi-snapshots-v1").writeText("""{"GeoSite.dat":{"Old":"","Next":"owned","Cache":""}}""")
        assertTrue(store.geoResources()!!.installed.isEmpty())
        assertEquals("private", other.readText())
    }

    @Test fun linkedHomeCannotExposeAnotherProfile() {
        val home = addProfile()
        val other = temp.newFolder().apply { resolve("GeoSite.dat").writeText("other") }
        assertTrue(home.delete())
        Files.createSymbolicLink(home.toPath(), other.toPath())
        assertTrue(store.geoResources()!!.installed.isEmpty())
    }
}
