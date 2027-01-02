package app.yoshisumi.kakushi

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val Context.profilePreferences get() = getSharedPreferences("profile", Context.MODE_PRIVATE)
internal const val AGENT_KEY = "subscription_user_agent"
internal val defaultAgent get() = "Kakushi/${BuildConfig.VERSION_NAME} Clash.Meta"

// Update jobs also create the store via this factory. Retain only application
// preferences, never the calling activity or a snapshot of its settings.
@Volatile private var downloadPreferences: SharedPreferences? = null

private fun downloadAgent() = downloadPreferences?.getString(AGENT_KEY, null)
    ?.takeIf { it.isNotBlank() && validDownloadAgent(it) } ?: defaultAgent

internal fun Context.profileStore(): ProfileStore {
    val prefs = applicationContext.profilePreferences
    downloadPreferences = prefs
    val core = applicationContext.coreFile()
    return ProfileStore(noBackupFilesDir, validate = { file, options ->
        validateProfile(file, options, core.read().kernel)
    }) {
        prefs.getString("name", null) ?: CONFIG
    }
}

internal class ProfileRejected(val reason: String) : IllegalArgumentException()

internal fun validateProfile(file: File, context: ProfileValidation, kernel: Kernel = Kernel.CONCORD) {
    // Parse with the selected core, without starting its service,
    // making network requests or setting up external providers.
    try {
        val result = ProfileBridge.query("validate", JSONObject().put("directory", file.absolutePath)
            .put("kernel", kernel.id)
            .put("subscription", context.subscription)
            .put("resourceDirectory", context.resources?.absolutePath)
            .put("args", context.overrides)
            .put("rules", JSONArray(context.rules)))
        if (result.has("error")) throw ProfileRejected(result.optString("error"))
    } catch (_: LinkageError) {
        error("Native parser unavailable")
    }
}

internal fun Context.profileDirectory() = profileStore().let {
    if (this is ProxyService) it.beginSession()
    it.current()
}

internal fun Context.profileName(): String? = try {
    profileStore().currentName()
} catch (_: Exception) {
    null
}

internal fun Context.documentName(uri: Uri): String? {
    require(uri.scheme == "content")
    return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
}

// One immutable publication policy per confirmation, also shared by every
// item in a batch. Only application context crosses to the worker thread.
internal class ProfileImporter(val app: Context, val mode: ImportMode) {
    val store = app.profileStore()
}

internal fun ProfileImporter.importDocument(uri: Uri): String {
    val name = app.documentName(uri) ?: CONFIG
    return requireNotNull(app.contentResolver.openInputStream(uri)).use { input ->
        store.stage(input, true) { store.installImport(mode, it, name) }
    }
}

internal fun ProfileImporter.importLink(value: String): String = importSubscription(value, null) {}

internal fun ProfileImporter.importSubscription(
    value: String, displayName: String?, beforePublish: () -> Unit = {},
    cancellation: SubscriptionCancellation? = null, checkActive: () -> Unit,
): String {
    val source = value.trim()
    val host = requireNotNull(subscriptionHost(source))
    val ensureActive = {
        cancellation?.checkActive()
        checkActive()
    }
    return downloadProfile(source, downloadAgent(), checkActive, cancellation) { input, usage ->
        store.stageLinks(input, subscription = true, ensureActive) {
            ensureActive()
            store.installImport(mode, it, displayName?.takeIf(String::isNotBlank) ?: host, source, usage,
                beforePublish = beforePublish, checkActive = ensureActive)
        }
    }
}

internal suspend fun ProfileStore.update(
    profile: ProfileInfo, replacement: String? = null, name: String = profile.name, minutes: Int = profile.minutes,
) {
    val original = source(profile)
    // Avoid polling an unsupported subscription after upgrade. refresh()
    // rechecks under the publication lock before replacing any local file.
    if (resolve(profile, CONFIG).isEncryptedProfile()) throw EncryptedProfile()
    val source = replacement?.trim()?.ifBlank { null } ?: original
    val coroutine = currentCoroutineContext()
    coroutine.ensureActive()
    val checkActive = { coroutine.ensureActive() }
    downloadProfile(source, downloadAgent(), checkActive) { input, usage ->
        stageLinks(input, subscription = true, checkActive, replacing = profile) {
            coroutine.ensureActive()
            refresh(profile, it, source, usage, name, minutes, checkActive)
        }
    }
}

internal class InvalidNode(val line: Int) : Exception()

internal fun <T> ProfileStore.stageLinks(
    input: InputStream, subscription: Boolean, checkActive: () -> Unit = {},
    replacing: ProfileInfo? = null, install: (File) -> T,
): T =
    stage(input, config = false, subscription = subscription, checkActive) { file ->
        if (file.isEncryptedProfile()) throw EncryptedProfile()
        val result = try {
            ProfileBridge.query("links", JSONObject().put("directory", file.absolutePath)
                .put("kernel", selectedKernel().id).put("subscription", subscription))
        } catch (_: LinkageError) {
            error("Native parser unavailable")
        }
        if (result.has("error")) throw InvalidNode(result.optInt("line"))
        if (!subscription) require(result.optInt("count") > 0)
        file.inputStream().use { stage(it, config = true, subscription, checkActive, replacing, install) }
    }

internal fun <T> downloadProfile(
    source: String, agent: String, checkActive: () -> Unit,
    cancellation: SubscriptionCancellation? = null,
    open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    receive: (InputStream, String?) -> T,
): T {
    require(subscriptionHost(source) != null)
    var address = URL(source)
    repeat(6) {
        checkActive()
        cancellation?.checkActive()
        require(subscriptionHost(address.toExternalForm()) != null)
        var request: HttpsURLConnection? = null
        var owner: SubscriptionCancellation? = null
        try {
            request = open(address)
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 12_000
            request.readTimeout = 20_000
            request.setRequestProperty("User-Agent", agent)
            cancellation?.attach(request)
            owner = cancellation
            checkActive()
            cancellation?.checkActive()
            when (request.responseCode) {
                301, 302, 303, 307, 308 ->
                    address = URL(address, requireNotNull(request.getHeaderField("Location")))
                200 -> {
                    checkActive()
                    cancellation?.checkActive()
                    require(request.contentLengthLong <= YAML_LIMIT)
                    val usage = request.getHeaderField("Subscription-Userinfo")
                    return request.inputStream.use { receive(it, usage) }
                }
                else -> error("Subscription request failed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A cancelled socket can report an IOException or an invalid response.
            checkActive()
            cancellation?.checkActive()
            throw e
        } finally {
            // Cancellation takes ownership of disconnect for attached requests.
            if (request != null && owner?.detach(request) != false) request.disconnectQuietly()
        }
    }
    cancellation?.checkActive()
    error("Too many redirects")
}
