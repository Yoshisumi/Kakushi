package app.yoshisumi.kakushi

import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val GITHUB = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"
private const val MIRROR = "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/"
internal enum class GeoSource(val id: String, val root: String?) {
    GitHub("github", GITHUB), JsDelivr("mirror", MIRROR), Manual("manual", null)
}

// The service is a separate process. Publish only the fixed identifier.
internal fun readGeoSource(base: File): GeoSource? {
    val file = base.resolve("geo-source")
    if (!file.isFile || file.length() != 6L) return null
    val id = file.readText()
    return GeoSource.entries.singleOrNull { it.id == id }
}

internal fun saveGeoSource(base: File, source: GeoSource) {
    val tmp = File.createTempFile("geo-source-", ".tmp", base)
    try {
        tmp.outputStream().use { it.write(source.id.encodeToByteArray()); it.fd.sync() }
        check(tmp.renameTo(base.resolve("geo-source")))
    } finally {
        tmp.delete()
    }
}

internal data class GeoProgress(val name: String, val bytes: Long, val total: Long)
private const val GEO_DOWNLOAD_LIMIT = 128 * 1024 * 1024
private const val TEMP_PREFIX = "geo-download-"
private val downloadTemp = Regex("""${TEMP_PREFIX}[0-9]{1,20}\.tmp""")

private val geoAssets = mapOf(
    "GeoSite.dat" to "geosite.dat",
    "Country.mmdb" to "geoip.metadb",
    "ASN.mmdb" to "GeoLite2-ASN.mmdb",
)

// A second caller shares the result. Cancelling a waiter must not cancel the
// owner, and a stopped owner must release waiters without starting another run.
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
            check(!exclusive)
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
        try {
            val staged = File.createTempFile(TEMP_PREFIX, ".tmp", directory)
            try {
                require(staged.canonicalFile == staged && staged.parentFile == directory)
                withTimeoutOrNull(120_000L) {
                    val task = currentCoroutineContext()
                    withRemoteDownload { cancellation ->
                        fetchGeo(URL(root + asset), staged, cancellation, open, { bytes, total ->
                            progress(GeoProgress(name, bytes, total))
                        }) { task.ensureActive() }
                    }
                } ?: continue
                currentCoroutineContext().ensureActive()
                install(name, staged, source.id)
                installed++
            } finally {
                staged.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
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
            when (request.responseCode) {
                301, 302, 303, 307, 308 ->
                    address = URL(address, requireNotNull(request.getHeaderField("Location")))
                200 -> {
                    checkActive()
                    val length = request.contentLengthLong
                    require(length == -1L || length in 1L..GEO_DOWNLOAD_LIMIT.toLong())
                    request.inputStream.use { input ->
                        staged.outputStream().use { output ->
                            var next = 0L
                            input.copyBounded(output, GEO_DOWNLOAD_LIMIT) {
                                checkActive()
                                if (output.channel.position() >= next) {
                                    val bytes = output.channel.position()
                                    progress(bytes, length)
                                    next = bytes + 128 * 1024
                                }
                            }
                            progress(output.channel.position(), length)
                        }
                    }
                    require(length == -1L || length == staged.length())
                    return
                }
                else -> error("Geo download failed")
            }
        } finally {
            if (!attached || cancellation.detach(request)) request.disconnectQuietly()
        }
    }
    error("Too many redirects")
}
