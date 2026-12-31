package app.yoshisumi.kakushi

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GlobalGeoStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }
    private val name = "GeoSite.dat"

    private fun fixture(): File {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "test", null) }
        return temp.root.resolve("concord/${store.current().name}").apply { mkdirs() }
    }

    @Test fun sharedIsStatusOnlyAndManualWinsPerKind() {
        val home = fixture()
        home.resolve(name).writeText("cache")
        home.resolve("ASN.mmdb").writeText("asn")
        val global = store.globalGeoStore()
        assertTrue(global.directory.mkdir())
        global.directory.resolve("0-$name").writeText("shared")
        assertTrue(store.geoResources()!!.installed.getValue(name).cached)
        global.directory.resolve("$name.current").writeText("0:github")
        assertEquals("github", global.source(name))
        val geo = store.geoResources()!!
        assertTrue(geo.installed.getValue(name).global)
        assertFalse(geo.installed.getValue(name).cached)
        assertTrue(geo.installed.getValue("ASN.mmdb").cached)
        assertNull(geo.request(name).target)
        assertNull(RemoteGeoSource.selected(store, name))
        geo.request(name).install(store, temp.newFile().apply { writeText("manual") })
        assertFalse(store.geoResources()!!.installed.getValue(name).global)
        assertNotNull(RemoteGeoSource.selected(store, name))
        fixture()
        assertTrue(store.geoResources()!!.installed.getValue(name).global)
        assertEquals("cache", home.resolve(name).readText())
    }

    @Test fun rejectsAliasesAndLinks() {
        val global = store.globalGeoStore()
        val other = temp.newFile().apply { writeText("other") }
        assertThrows(IllegalArgumentException::class.java) { global.install("../$name", other, "github") }
        assertThrows(IllegalArgumentException::class.java) { global.install(name, other, "https://example.test") }
        assertTrue(global.directory.mkdir())
        val link = global.directory.resolve("0-$name")
        Files.createSymbolicLink(link.toPath(), other.toPath())
        global.directory.resolve("$name.current").writeText("0:mirror")
        assertThrows(IllegalStateException::class.java) { global.installed() }
        assertThrows(IllegalArgumentException::class.java) { global.install(name, link, "mirror") }
        assertEquals("other", other.readText())
    }

    @Test fun brokenRegularFilesOnlyDisableTheirOwnDatabase() {
        val global = store.globalGeoStore()
        val dir = global.directory
        assertTrue(dir.mkdir())
        dir.resolve("ASN.mmdb.current").writeText("1:mirror")
        dir.resolve("1-ASN.mmdb").writeText("asn")
        val marker = dir.resolve("$name.current")
        val slot = dir.resolve("0-$name")
        fun absent() {
            assertEquals(setOf("ASN.mmdb"), global.installed().keys)
            assertNull(global.source(name))
            assertEquals("mirror", global.source("ASN.mmdb"))
        }
        marker.writeText("0:github")
        absent()
        assertTrue(slot.createNewFile())
        absent()
        RandomAccessFile(slot, "rw").use { it.setLength((128L shl 20) + 1) }
        absent()
        slot.writeText("shared")
        for (bad in listOf("", "0:git", "1:github\n", "0:broken", "2:github", "0/github")) {
            marker.writeText(bad)
            absent()
        }
        assertTrue(marker.delete())
        Files.createSymbolicLink(marker.toPath(), dir.resolve("missing").toPath())
        assertThrows(IllegalStateException::class.java) { global.installed() }
    }

    @Test fun cancellationDuringCopyReleasesOnlyTheVerificationLease() {
        val global = store.globalGeoStore()
        val input = temp.newFile().apply { writeBytes(ByteArray(65536)) }
        assertThrows(CancellationException::class.java) {
            global.install(name, input, "github") {
                val leased = temp.root.listFiles()!!.firstOrNull { it.name.startsWith(".composite-") }
                if (leased != null && leased.length() > 0) {
                    ProfileStaging.cleanup(temp.root)
                    assertTrue(leased.isFile)
                    throw CancellationException()
                }
            }
        }
        assertTrue(input.isFile)
        assertTrue(global.installed().isEmpty())
        assertFalse(temp.root.list()!!.any { it.startsWith(".composite-") })
    }

    private fun site(domain: String): File {
        fun field(tag: Int, value: String) = tag.toChar().toString() + value.length.toChar() + value
        val item = "\u0008\u0002" + field(18, domain)
        return temp.newFile().apply { writeText(field(10, field(10, "CN") + field(18, item))) }
    }

    @Test fun repairsBrokenSlotsAndPreservesTimeWhenOnlyTheSourceChanges() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        fixture()
        val global = store.globalGeoStore()
        val dir = global.directory
        assertTrue(dir.mkdir())
        val marker = dir.resolve("$name.current")
        val input = site("example.test")
        marker.writeText("0:github")
        global.install(name, input, "github")
        assertEquals("1:github", marker.readText())
        dir.resolve("1-$name").writeText("")
        global.install(name, input, "mirror")
        assertEquals("0:mirror", marker.readText())
        marker.writeText("invalid")
        global.install(name, input, "github")
        val initial = global.installed()
        val launch = store.launchInputs()
        val version = ProfileStore.changes.value
        global.install(name, input, "github")
        assertEquals(version, ProfileStore.changes.value)
        global.install(name, input, "mirror")
        assertEquals("mirror", global.source(name))
        assertEquals(initial, global.installed())
        assertEquals(launch, store.launchInputs())
        global.install(name, input, GeoSource.JsDelivrCf.id)
        assertEquals("jsd-cf", global.source(name))
        assertEquals(initial, global.installed())
        assertEquals(launch, store.launchInputs())
        global.install(name, site("another.test"), "mirror")
        assertNotEquals(launch, store.launchInputs())
    }

    @Test fun cancellationBeforeMarkerCommitPreservesPreviousSlotAndMissingState() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val global = store.globalGeoStore()
        val dir = global.directory
        val original = site("example.test")
        global.install(name, original, "github")
        val update = site("changed.test")
        val active = dir.resolve("0-$name")
        val inactive = dir.resolve("1-$name")
        for (present in listOf(true, false)) {
            if (!present) assertTrue(active.delete())
            val before = ProfileStore.changes.value
            assertThrows(CancellationException::class.java) {
                global.install(name, update, "mirror") {
                    if (inactive.exists()) throw CancellationException()
                }
            }
            assertEquals(before, ProfileStore.changes.value)
            assertEquals("0:github", dir.resolve("$name.current").readText())
            assertEquals(if (present) "github" else null, global.source(name))
            if (present) assertArrayEquals(original.readBytes(), active.readBytes())
            assertFalse(inactive.exists())
            assertFalse(temp.root.list()!!.any { it.startsWith(".composite-") })
        }
    }

    @Test fun selectionCommitCanBeCancelledBeforeReplacingDataOrRelabellingTheSameBytes() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val shared = store.globalGeoStore()
        val initial = site("example.test")
        shared.install(name, initial, "github", selectSource = true)
        val before = ProfileStore.changes.value
        for ((slot, input) in listOf(0 to initial, 1 to site("different.test"))) {
            val pending = temp.root.resolve("geo-source.$slot-$name")
            assertThrows(CancellationException::class.java) {
                shared.install(name, input, "jsd-cf", selectSource = true) {
                    if (pending.isFile) {
                        assertEquals("jsd-cf", pending.readText())
                        assertEquals(GeoSource.GitHub, readGeoSource(temp.root))
                        throw CancellationException()
                    }
                }
            }
            assertEquals(before, ProfileStore.changes.value)
            assertEquals(GeoSource.GitHub, readGeoSource(temp.root))
            assertEquals("github", shared.source(name))
            assertArrayEquals(initial.readBytes(), shared.open(name).use { it.readBytes() })
            assertFalse(pending.exists())
            assertFalse(shared.directory.resolve("1-$name").exists())
        }
    }

    @Test fun processDeathOnEitherSideOfMarkerRenameIsResolvedBeforeReusingTheSlot() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val shared = store.globalGeoStore()
        val first = site("first.test")
        val second = site("second.test")
        shared.install(name, first, "github", selectSource = true)
        val saved = temp.root.resolve("geo-source")
        val pending = temp.root.resolve("geo-source.1-$name")
        // The candidate and source were staged; the marker is still old.
        second.copyTo(shared.directory.resolve("1-$name"))
        pending.writeText("mirror")
        assertEquals(GeoSource.GitHub, readGeoSource(temp.root))
        assertEquals("github", shared.source(name))
        shared.install(name, second, "mirror")
        assertFalse(pending.exists())
        assertEquals(GeoSource.GitHub, readGeoSource(temp.root))
        // Now simulate a stop after the marker changed but before finalization.
        pending.writeText("mirror")
        assertEquals("github", saved.readText())
        assertEquals(GeoSource.JsDelivr, readGeoSource(temp.root))
        assertEquals("mirror", shared.source(name))
        assertArrayEquals(second.readBytes(), shared.open(name).use { it.readBytes() })
        shared.install(name, first, "manual")
        assertFalse(pending.exists())
        assertEquals("mirror", saved.readText())
        assertEquals(GeoSource.JsDelivr, readGeoSource(temp.root))
        assertEquals("manual", shared.source(name))
        // An identical file and marker still allow a new explicit preference.
        val before = shared.installed()
        shared.install(name, first, "manual", selectSource = true)
        assertEquals(GeoSource.Manual, readGeoSource(temp.root))
        assertEquals(before, shared.installed())
    }

    @Test fun sourceIntentFailureLeavesBothSelectionsAndExistingFileIntact() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val shared = store.globalGeoStore()
        val initial = site("example.test")
        shared.install(name, initial, "github", selectSource = true)
        val update = site("different.test")
        val pending = temp.root.resolve("geo-source.1-$name")
        val slot = shared.directory.resolve("1-$name")
        assertThrows(IllegalStateException::class.java) {
            shared.install(name, update, "jsd-cf", selectSource = true) {
                // Refuse the pending-source rename after staging the other slot.
                if (slot.isFile && !pending.exists()) {
                    assertTrue(pending.mkdir())
                    pending.resolve("unrelated").writeText("keep")
                }
            }
        }
        assertEquals("keep", pending.resolve("unrelated").readText())
        assertEquals("github", temp.root.resolve("geo-source").readText())
        assertEquals("github", shared.source(name))
        assertArrayEquals(initial.readBytes(), shared.open(name).use { it.readBytes() })
        assertFalse(slot.exists())
    }

    @Test fun verifiedPublicationAndNativeStartupShareTheSameSlot() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val home = fixture()
        val shared = store.globalGeoStore()
        val before = ProfileStore.changes.value
        val inputs = mapOf("github" to site("example.test"), "mirror" to site("second.example.test"))
        val pool = Executors.newFixedThreadPool(2)
        try {
            inputs.map { (id, file) ->
                pool.submit { store.globalGeoStore().install(name, file, id) }
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        assertTrue(ProfileStore.changes.value >= before + 2)
        val id = checkNotNull(shared.source(name))
        val selected = inputs.getValue(id)
        assertThrows(IllegalArgumentException::class.java) {
            shared.install(name, temp.newFile().apply { writeText("invalid") }, "github")
        }
        assertEquals(id, shared.source(name))
        assertEquals(selected.length(), shared.installed().getValue(name).bytes)
        val result = store.snapshot {
            ProfileBridge.query("concord", JSONObject().put("directory", store.current().canonicalPath)
                .put("runtime", home.canonicalPath).put("resourceDirectory", shared.directory.path))
        }
        assertFalse(result.has("error"))
        assertArrayEquals(selected.readBytes(), home.resolve(name).readBytes())
    }
}
