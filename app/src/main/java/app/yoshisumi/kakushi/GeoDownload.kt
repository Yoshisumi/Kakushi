package app.yoshisumi.kakushi

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val GITHUB = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"
private const val RELEASE = "/gh/MetaCubeX/meta-rules-dat@release/"
// Both mirrors are listed by the publisher. They are separate choices: the
// regular mirror must never turn into a request to another hostname on error.
internal enum class GeoSource(val id: String, val root: String?, val label: String = "") {
    GitHub("github", GITHUB, "GitHub"),
    JsDelivr("mirror", "https://cdn.jsdelivr.net$RELEASE", "jsDelivr"),
    JsDelivrCf("jsd-cf", "https://testingcf.jsdelivr.net$RELEASE", "jsDelivr (Cloudflare)"),
    Manual("manual", null)
}

internal data class GeoProgress(val name: String, val bytes: Long, val total: Long)
internal enum class GeoProblem { Dns, Timeout, Tls, Connection, Response, Install }
internal data class GeoFailure(val problem: GeoProblem, val status: Int? = null)
private class GeoHttp(val status: Int) : IOException()
private class GeoStorage : IOException()

// Do not surface exception text, response bodies or signed redirect URLs.
private fun geoFailure(error: Exception, installing: Boolean): GeoFailure {
    if (installing || error is GeoStorage) return GeoFailure(GeoProblem.Install)
    return when (error) {
        is GeoHttp -> GeoFailure(GeoProblem.Response, error.status.takeIf { it in 100..599 })
        is UnknownHostException -> GeoFailure(GeoProblem.Dns)
        is SocketTimeoutException -> GeoFailure(GeoProblem.Timeout)
        is SSLException -> GeoFailure(GeoProblem.Tls)
        is IllegalArgumentException, is EOFException, is ProtocolException -> GeoFailure(GeoProblem.Response)
        else -> GeoFailure(GeoProblem.Connection)
    }
}

private const val GEO_DOWNLOAD_LIMIT = 128 * 1024 * 1024
private const val TEMP_PREFIX = "geo-download-"
private val downloadTemp = Regex("""${TEMP_PREFIX}[0-9]{1,20}\.tmp""")

private val geoAssets = mapOf(
    "GeoSite.dat" to "geosite.dat",
    "Country.mmdb" to "geoip.metadb",
    "ASN.mmdb" to "GeoLite2-ASN.mmdb",
)

internal class GeoBatchBusy : IllegalStateException()

// A second caller shares the result unless it needs its own selection.
// Cancelling a waiter must not cancel the owner, and a stopped owner must
// release waiters without starting another run.
internal class GeoBatch {
    private var pending: CompletableDeferred<Int>? = null
    private val busy = MutableStateFlow(false)
    private val changes = MutableStateFlow(0L)
    val running = busy.asStateFlow()
    val revision = changes.asStateFlow()

    suspend fun run(exclusive: Boolean = false, download: suspend () -> Int): Int {
        currentCoroutineContext().ensureActive()
        val mine = CompletableDeferred<Int>()
        val existing = synchronized(this) {
            pending.also {
                if (it == null) {
                    pending = mine
                    busy.value = true
                }
            }
        }
        if (existing != null) {
            if (exclusive) throw GeoBatchBusy()
            return existing.await()
        }
        var result = 0
        try {
            result = withContext(Dispatchers.IO) { download() }
            return result
        } finally {
            synchronized(this) {
                changes.value++
                pending = null
                busy.value = false
            }
            mine.complete(result)
        }
    }
}

// The UI and JobService run in the main process under the same GeoBatch.
// Only its owner sweeps abandoned File.createTempFile entries before writing.
private fun cleanGeoDownloads(directory: File) {
    for (file in directory.listFiles().orEmpty()) {
        if (downloadTemp.matches(file.name) && file.isFile && file.canonicalFile == file) file.delete()
    }
}

// Invoked for every hop, including redirects.
// Loss of eligibility aborts the batch; the JobService retries on a later network.
internal fun unmeteredGeoOpener(
    isUnmetered: () -> Boolean, connect: (URL) -> HttpsURLConnection,
): (URL) -> HttpsURLConnection = { url ->
    if (!isUnmetered()) throw CancellationException()
    connect(url)
}

internal suspend fun downloadGeoAssets(
    base: File,
    install: (String, File, String) -> Unit,
    source: GeoSource,
    requested: Set<String> = geoFiles.toSet(),
    progress: (GeoProgress) -> Unit = {},
    failed: (String, GeoFailure) -> Unit = { _, _ -> },
    open: (URL) -> HttpsURLConnection,
): Int {
    val root = source.root ?: return 0
    val directory = base.canonicalFile
    cleanGeoDownloads(directory)
    var installed = 0
    for ((name, asset) in geoAssets) {
        if (name !in requested) continue
        currentCoroutineContext().ensureActive()
        progress(GeoProgress(name, 0, -1))
        var installing = true
        try {
            val staged = File.createTempFile(TEMP_PREFIX, ".tmp", directory)
            try {
                require(staged.canonicalFile == staged && staged.parentFile == directory)
                installing = false
                withTimeoutOrNull(120_000L) {
                    val task = currentCoroutineContext()
                    val start = URL(root + asset)
                    // A dropped connection may have left a partial response.
                    // Retry the same GET once, truncating the staging file.
                    // Both attempts share the original deadline and network gate.
                    for (attempt in 0..1) {
                        try {
                            withRemoteDownload { cancellation ->
                                fetchGeo(start, staged, cancellation, open, { bytes, total ->
                                    progress(GeoProgress(name, bytes, total))
                                }) { task.ensureActive() }
                            }
                            break
                        } catch (e: IOException) {
                            task.ensureActive()
                            val dropped = e is SocketTimeoutException || e is EOFException ||
                                e is SocketException && e !is ConnectException && e !is NoRouteToHostException
                            if (!dropped || attempt != 0) throw e
                            progress(GeoProgress(name, 0, -1))
                            delay(350)
                        }
                    }
                } ?: throw SocketTimeoutException()
                currentCoroutineContext().ensureActive()
                installing = true
                install(name, staged, source.id)
                installed++
            } finally {
                staged.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failed(name, geoFailure(e, installing))
        }
    }
    return installed
}

private fun fetchGeo(
    start: URL, staged: File, cancellation: SubscriptionCancellation,
    open: (URL) -> HttpsURLConnection, progress: (Long, Long) -> Unit, checkActive: () -> Unit,
) {
    var address = start
    repeat(4) {
        checkActive()
        require(address.protocol == "https" && address.userInfo == null &&
            (address.port == -1 || address.port == 443))
        require(address.host == start.host || (start.host == "github.com" &&
            address.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")))
        val request = open(address)
        var attached = false
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 12_000
            request.readTimeout = 20_000
            request.setRequestProperty("Accept-Encoding", "identity")
            cancellation.attach(request)
            attached = true
            checkActive()
            when (val status = request.responseCode) {
                301, 302, 303, 307, 308 ->
                    address = URL(address, requireNotNull(request.getHeaderField("Location")))
                200 -> {
                    checkActive()
                    val length = request.contentLengthLong
                    require(length == -1L || length in 1L..GEO_DOWNLOAD_LIMIT.toLong())
                    request.inputStream.use { it.stageGeo(staged, length, progress, checkActive) }
                    return
                }
                else -> throw GeoHttp(status)
            }
        } finally {
            if (!attached || cancellation.detach(request)) request.disconnectQuietly()
        }
    }
    throw IllegalArgumentException("Too many redirects")
}

private inline fun <T> geoWrite(block: () -> T): T =
    try { block() } catch (_: IOException) { throw GeoStorage() }

// Keep disk failures distinct from read failures. Android can report a short
// fixed-length response either as EOF or as a protocol error while reading.
private fun InputStream.stageGeo(
    file: File, length: Long, progress: (Long, Long) -> Unit, checkActive: () -> Unit,
) {
    val buffer = ByteArray(32768)
    var bytes = 0L
    var next = 0L
    val output = geoWrite { file.outputStream() }
    try {
        while (true) {
            checkActive()
            val n = try { read(buffer) } catch (e: ProtocolException) {
                if (bytes < length) throw EOFException()
                throw e
            }
            checkActive()
            if (n < 0) break
            bytes += n
            require(bytes <= GEO_DOWNLOAD_LIMIT && (length == -1L || bytes <= length))
            geoWrite { output.write(buffer, 0, n) }
            if (bytes >= next) {
                progress(bytes, length)
                next = bytes + 128 * 1024
            }
        }
        if (bytes < length) throw EOFException()
        require(bytes > 0)
    } finally {
        geoWrite { output.close() }
    }
    progress(bytes, length)
}
