package app.yoshisumi.kakushi

import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoUpdatesTest {
    @Test fun scheduledUpdatesRequireUnpausedSameSessionAndDuePeriod() {
        val active = HomeControl(42L, "running", 0L, false)
        assertTrue(active.allowsGeoUpdate(42))
        assertFalse(active.allowsGeoUpdate(43))
        assertFalse(active.copy(pause = 1L).allowsGeoUpdate(42))
        for (phase in listOf("checking", "starting", "idle", "stopping"))
            assertFalse(active.copy(phase = phase).allowsGeoUpdate(42))
        assertFalse(geoDue(0, 0, 42))
        assertTrue(geoDue(7, 0, 42))
        assertFalse(geoDue(7, 1, geoPeriodMillis(7)))
        assertTrue(geoDue(7, 1, geoPeriodMillis(7) + 1))
    }

    @Test fun explicitSourceSurvivesRestartAndLocalNeverDownloads() = runBlocking {
        assertNull(readGeoSource(folder.root))
        for (choice in GeoSource.entries) {
            saveGeoSource(folder.root, choice)
            assertEquals(choice, readGeoSource(folder.root))
        }
        assertEquals(0, downloadGeoAssets(folder.root, { _, _, _ -> fail() }, GeoSource.Manual) { error("network") })
    }

    @Test fun onlyRequestedFileIsFetchedAndProgressIsReal() = runBlocking {
        val events = mutableListOf<GeoProgress>()
        val count = downloadGeoAssets(folder.root, { name, _, origin ->
            assertEquals("Country.mmdb", name)
            assertEquals("mirror", origin)
        }, GeoSource.JsDelivr, setOf("Country.mmdb"), { events.add(it) }) {
            assertEquals("cdn.jsdelivr.net", it.host)
            assertTrue(it.path.endsWith("/geoip.metadb"))
            Response(it, length = 4)
        }
        assertEquals(1, count)
        assertEquals(GeoProgress("Country.mmdb", 4, 4), events.last())
    }

    @Test fun geoInvitationIsLocalOnlyAndDistinctFromPairing() {
        val target = PairTarget.issue(PairAddress.local("192.168.1.10", 41000), "e".repeat(64))
        val link = target.geoLink()
        assertTrue(parseGeoLink(link)?.geoLink() == link)
        assertNull(PairTarget.parse(link))
        assertNull(parseGeoLink(target.link()))
        assertNull(parseGeoLink(link.replace(target.endpoint.text, "https://example.org")))
        assertNull(parseGeoLink(link + "x"))
        assertTrue(PairTarget.issue(target.endpoint, target.pin).geoLink() != link)
    }

    @Test fun databaseStreamRejectsOversizeAndTruncation() {
        for (size in listOf(-1, 0, 1, (128 shl 20) + 1)) {
            val input = java.io.DataInputStream(java.nio.ByteBuffer.allocate(4).putInt(size).array().inputStream())
            assertThrows(Exception::class.java) { input.readDatabase(java.io.ByteArrayOutputStream()) {} }
        }
    }
    @get:Rule val folder = TemporaryFolder()

    private open class Response(
        url: URL, val status: Int = 200, val location: String? = null, val length: Long = -1,
    ) : HttpsURLConnection(url) {
        var closed = false
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertFalse(useCaches)
            assertEquals("identity", getRequestProperty("Accept-Encoding"))
            return status
        }
        override fun getHeaderField(name: String): String? = location.takeIf { name == "Location" }
        override fun getContentLengthLong() = length
        override fun getInputStream(): InputStream = "data".byteInputStream()
        override fun disconnect() { closed = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates() = emptyArray<Certificate>()
    }

    @Test fun onlySupportedPeriodsAndMonthDoesNotOverflow() {
        assertEquals(0L, geoPeriodMillis(0))
        assertEquals(86_400_000L, geoPeriodMillis(1))
        assertEquals(604_800_000L, geoPeriodMillis(7))
        assertEquals(2_592_000_000L, geoPeriodMillis(30))
        for (invalid in listOf(-1, 2, 31, Int.MAX_VALUE))
            assertThrows(IllegalArgumentException::class.java) { geoPeriodMillis(invalid) }
    }

    @Test fun githubRedirectButNeverSwitchOnNetworkOrValidationFailure() = runBlocking {
        val directory = folder.root.canonicalFile
        val requests = mutableListOf<Response>()
        val installed = mutableListOf<Pair<String, String>>()
        val count = downloadGeoAssets(directory, { name, file, source ->
            assertEquals(directory, file.parentFile)
            assertEquals(file, file.canonicalFile)
            assertEquals("data", file.readText())
            if (name == "ASN.mmdb" && source == "github") throw IllegalArgumentException()
            installed += name to source
        }, GeoSource.GitHub) { url ->
            assertEquals("https", url.protocol)
            when {
                url.host == "release-assets.githubusercontent.com" -> Response(url, length = 4)
                url.host == "cdn.jsdelivr.net" -> {
                    assertTrue(url.path.startsWith("/gh/MetaCubeX/meta-rules-dat@release/"))
                    Response(url)
                }
                else -> {
                    assertEquals("github.com", url.host)
                    assertTrue(url.path.startsWith("/MetaCubeX/meta-rules-dat/releases/download/latest/"))
                    when (url.path.substringAfterLast('/')) {
                        "geosite.dat" -> Response(url, 302, "https://release-assets.githubusercontent.com/asset")
                        "geoip.metadb" -> Response(url, 503)
                        "GeoLite2-ASN.mmdb" -> Response(url)
                        else -> throw AssertionError()
                    }
                }
            }.also { requests += it }
        }
        assertEquals(1, count)
        assertEquals(listOf("GeoSite.dat" to "github"), installed)
        assertEquals(4, requests.size)
        assertTrue(requests.all { it.closed })
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun rejectsUntrustedRedirectsAndInvalidLengthsWithoutStoppingOtherFiles() = runBlocking {
        val attempts = mutableListOf<String>()
        val count = downloadGeoAssets(folder.root, { name, _, source ->
            assertEquals("ASN.mmdb", name)
            assertEquals("mirror", source)
        }, GeoSource.JsDelivr) { url ->
            assertEquals("cdn.jsdelivr.net", url.host)
            assertEquals("https", url.protocol)
            attempts += url.path.substringAfterLast('/')
            when (attempts.size) {
                1 -> Response(url, 302, "http://github.com/download")
                2 -> Response(url, length = 5)
                else -> Response(url)
            }
        }
        assertEquals(1, count)
        assertEquals(listOf("geosite.dat", "geoip.metadb", "GeoLite2-ASN.mmdb"), attempts)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun jobRechecksTheBoundNetworkBeforeRedirectsAndMirrors() = runBlocking {
        for (status in listOf(302, 503)) {
            val opened = mutableListOf<String>()
            var checks = 0
            val open = unmeteredGeoOpener({ ++checks == 1 }) { url ->
                opened += url.host
                Response(url, status, "https://release-assets.githubusercontent.com/asset")
            }
            try {
                downloadGeoAssets(folder.root, { _, _, _ -> throw AssertionError() }, GeoSource.GitHub, open = open)
                fail("A lost network must stop the batch")
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            assertEquals(2, checks)
            assertEquals(listOf("github.com"), opened)
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun nextBatchCleansOnlyRegularDownloadTemps() = runBlocking {
        val directory = folder.root.canonicalFile
        val stale = directory.resolve("geo-download-123456.tmp").apply { writeText("partial") }
        val keep = listOf("geo-123.tmp", "geo-download-other.tmp", "geo-download-456.tmp.bak",
            ".global-geo-123.tmp").map { directory.resolve(it).apply { writeText("keep") } }
        val subdir = directory.resolve("geo-download-789.tmp").apply { mkdir() }
        val nested = subdir.resolve(stale.name).apply { writeText("keep") }
        val link = Files.createSymbolicLink(directory.resolve("geo-download-567.tmp").toPath(), keep.first().toPath())
        val count = GeoBatch().run {
            downloadGeoAssets(directory, { _, _, _ -> throw AssertionError() }, GeoSource.GitHub) {
                assertFalse(stale.exists())
                Response(it, 503)
            }
        }
        assertEquals(0, count)
        assertFalse(stale.exists())
        assertTrue(Files.isSymbolicLink(link))
        for (file in keep + nested) assertEquals("keep", file.readText())
        assertEquals(keep.size + 2, directory.listFiles()!!.size)
    }

    @Test(timeout = 15_000) fun stopInterruptsBlockedReadWithoutRetryOrPublication() = runBlocking {
        val reading = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val batch = GeoBatch()
        var requests = 0
        val owner = launch(Dispatchers.IO) {
            batch.run {
                downloadGeoAssets(folder.root, { _, _, _ -> throw AssertionError() }, GeoSource.GitHub) { url ->
                    requests++
                    object : Response(url) {
                        override fun getInputStream() = object : InputStream() {
                            override fun read(): Int {
                                reading.countDown()
                                check(disconnected.await(10, TimeUnit.SECONDS))
                                throw IOException()
                            }
                        }
                        override fun disconnect() { disconnected.countDown() }
                    }
                }
            }
        }
        try {
            assertTrue(reading.await(4, TimeUnit.SECONDS))
            assertTrue(batch.running.value)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { batch.run { throw AssertionError() } }
            owner.cancel()
            assertTrue(disconnected.await(3, TimeUnit.SECONDS))
            owner.join()
            assertEquals(0, waiter.await())
            assertEquals(1, requests)
            assertEquals(1L, batch.revision.value)
            assertFalse(batch.running.value)
            assertTrue(folder.root.listFiles()!!.isEmpty())
        } finally {
            disconnected.countDown()
            owner.cancel()
        }
    }

    @Test(timeout = 10_000) fun concurrentCallersShareOneResultAndOnlyOneRevision() = runBlocking {
        val batch = GeoBatch()
        val done = CompletableDeferred<Int>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { batch.run { done.await() } }
        val other = async(start = CoroutineStart.UNDISPATCHED) { batch.run { throw AssertionError() } }
        val leaving = async(start = CoroutineStart.UNDISPATCHED) { batch.run { throw AssertionError() } }
        leaving.cancelAndJoin()
        assertTrue(batch.running.value)
        assertEquals(0L, batch.revision.value)
        done.complete(2)
        assertEquals(2, first.await())
        assertEquals(2, other.await())
        assertFalse(batch.running.value)
        assertEquals(1L, batch.revision.value)
        assertEquals(3, batch.run { 3 })
        assertEquals(2L, batch.revision.value)
    }
}
