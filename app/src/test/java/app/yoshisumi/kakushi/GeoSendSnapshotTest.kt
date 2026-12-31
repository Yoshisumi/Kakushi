package app.yoshisumi.kakushi

import java.io.FileInputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoSendSnapshotTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { ProfileStore(temp.root) { "Legacy" } }
    private val documents = setOf("GeoSite.dat", "ASN.mmdb")

    private fun add(name: String) {
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, name, null) }
    }

    private fun conflict(expected: GeoSendSnapshot?) {
        assertThrows(ProfileConflict::class.java) {
            withGeoSendDefaults(documents, expected, { store }) { fail("Unexpected read") }
        }
    }

    @Test fun allDocumentsSkipStoreAndDefaultsRequireApproval() {
        withGeoSendDefaults(geoFiles.toSet(), null, { error("Unexpected lookup") }) { assertTrue(it.isEmpty()) }
        conflict(null)
        conflict(store.geoSendSnapshot())
    }

    @Test fun globalOnlySelectionChecksOnlyDefaults() {
        val dir = store.globalGeoStore().directory.apply { mkdirs() }
        for (name in geoFiles) {
            dir.resolve("0-$name").writeText("old")
            dir.resolve("$name.current").writeText("0:manual")
        }
        val expected = store.geoSendSnapshot()
        assertTrue(expected.installed.getValue("Country.mmdb").global)
        dir.resolve("0-ASN.mmdb").writeText("unrelated")
        withGeoSendDefaults(documents, expected, { store }) {
            assertEquals("old", it.getValue("Country.mmdb").readBytes().decodeToString())
        }
        dir.resolve("1-Country.mmdb").writeText("replacement")
        dir.resolve("Country.mmdb.current").writeText("1:manual")
        conflict(expected)
    }

    @Test fun switchBackAndRevisionChangeInvalidateApproval() {
        add("first")
        store.current().resolve("GeoIP.MetaDB").writeText("one")
        val expected = store.geoSendSnapshot()
        add("second")
        store.select(checkNotNull(expected.profile))
        conflict(expected)
        val again = store.geoSendSnapshot()
        store.geoResources()!!.request("ASN.mmdb").install(store, temp.newFile().apply { writeText("two") })
        conflict(again)
    }

    @Test fun allDefaultsStayPinnedOutsideLockAndCloseOnCancellation() {
        add("first")
        val dir = store.current()
        for (name in geoFiles) dir.resolve(name).writeText(name)
        val expected = store.geoSendSnapshot()
        lateinit var streams: Collection<FileInputStream>
        assertThrows(CancellationException::class.java) {
            withGeoSendDefaults(emptySet(), expected, { store }) { opened ->
                streams = opened.values
                add("second")
                for (name in geoFiles) {
                    assertTrue(temp.newFile().renameTo(dir.resolve(name)))
                    assertEquals(name, opened.getValue(name).readBytes().decodeToString())
                }
                throw CancellationException()
            }
        }
        assertTrue(streams.all { !it.fd.valid() })
    }
}
