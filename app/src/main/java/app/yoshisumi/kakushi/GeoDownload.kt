package app.yoshisumi.kakushi

import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val GITHUB = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"
private const val MIRROR = "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/"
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

    suspend fun run(download: suspend () -> Int): Int {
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
        if (existing != null) return existing.await()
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

// Invoked for every hop, including redirects and a new source after failure.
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
    open: (URL) -> HttpsURLConnection,
): Int {
    val directory = base.canonicalFile
    cleanGeoDownloads(directory)
    var installed = 0
    for ((name, asset) in geoAssets) {
        for ((source, root) in listOf("github" to GITHUB, "mirror" to MIRROR)) {
            currentCoroutineContext().ensureActive()
            try {
                val staged = File.createTempFile(TEMP_PREFIX, ".tmp", directory)
                try {
                    require(staged.canonicalFile == staged && staged.parentFile == directory)
                    // Limit even a slow trickle. Only the transfer has a timeout:
                    // an atomic publication already underway must finish normally.
                    withTimeoutOrNull(120_000L) {
                        val task = currentCoroutineContext()
                        withRemoteDownload { cancellation ->
                            fetchGeo(URL(root + asset), staged, cancellation, open) { task.ensureActive() }
                        }
                    } ?: continue
                    currentCoroutineContext().ensureActive()
                    install(name, staged, source)
                    installed++
                    break
                } finally {
                    staged.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Socket cancellation may surface as an IOException. Never log
                // exception messages or a GitHub redirect's signed query.
                currentCoroutineContext().ensureActive()
            }
        }
    }
    return installed
}

private fun fetchGeo(
    start: URL, staged: File, cancellation: SubscriptionCancellation,
    open: (URL) -> HttpsURLConnection, checkActive: () -> Unit,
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
                        staged.outputStream().use { input.copyBounded(it, GEO_DOWNLOAD_LIMIT, checkActive) }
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
