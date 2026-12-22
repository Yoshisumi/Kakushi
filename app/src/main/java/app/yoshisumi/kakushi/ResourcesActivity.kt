package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.FileObserver
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal fun geoTitle(kind: String, name: String = kind) = when (kind) {
    "GeoSite.dat" -> "GEOSITE · $name"
    "Country.mmdb" -> "GEOIP · $name"
    "ASN.mmdb" -> "IP-ASN · $name"
    else -> name
}

@Composable
internal fun geoSummary(bytes: Long, modified: Long, cached: Boolean, global: Boolean = false): String {
    val source = stringResource(when {
        global -> R.string.geo_source_global
        cached -> R.string.geo_cached
        else -> R.string.geo_manual
    })
    return "$source · ${geoDetails(bytes, modified)}"
}

@Composable
private fun geoDetails(bytes: Long, modified: Long): String {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val size = Formatter.formatShortFileSize(context, bytes)
    if (modified <= 0L) return size
    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date(modified))
    return stringResource(R.string.geo_installed, size, date)
}

private val updatePeriods = mapOf(0 to R.string.geo_never, 1 to R.string.geo_daily,
    7 to R.string.geo_weekly, 30 to R.string.geo_monthly)

@Composable
private fun GeoInterval(current: Int, dismiss: () -> Unit, select: (Int) -> Unit) {
    val motion = rememberDialogMotion(dismiss)
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() }, scrollBody = true,
        title = { Text(stringResource(R.string.geo_auto_update)) },
        text = {
            motion.BackPreview()
            Column(Modifier.selectableGroup()) {
                Text(stringResource(R.string.geo_unmetered), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                for ((days, label) in updatePeriods) {
                    SettingsRadioOption(stringResource(label), days == current) {
                        motion.close { if (days != current) select(days) }
                    }
                }
            }
        },
        confirmButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
}

private data class GlobalGeoInfo(val files: Map<String, GeoFile>, val sources: Map<String, String?>)

private suspend fun Context.installDatabase(uri: Uri, request: GeoRequest, tasks: ResourceTasks, state: Dashboard) {
    require(uri.scheme == "content")
    val task = currentCoroutineContext()
    val store = profileStore()
    request.resolve(store)
    task.ensureActive()
    val staged = store.createGeoStaging()
    try {
        requireNotNull(contentResolver.openInputStream(uri)).use { input ->
            staged.outputStream().use { output ->
                input.copyBounded(output, 128 * 1024 * 1024) { task.ensureActive() }
                output.fd.sync()
            }
        }
        task.ensureActive()
        val result = ProfileBridge.query("verifyGeo", JSONObject().put("directory", staged.path).put("operation", request.name))
        check(!result.has("error"))
        // A rotation may also overlap a slow provider read or native verification.
        tasks.awaitPicker(state)
        task.ensureActive()
        request.install(store, staged) {
            task.ensureActive()
            if (!tasks.started) throw ProfileConflict()
        }
    } finally {
        staged.delete()
    }
}

internal class ResourceTasks : ViewModel {
    constructor() : super()
    internal constructor(scope: CoroutineScope) : super(scope)

    var pending by mutableStateOf<GeoRequest?>(null)
    var started by mutableStateOf(false)
    var running by mutableStateOf(false)
        private set
    val busy get() = running || pending != null
    var message by mutableIntStateOf(0)
    var downloaded by mutableIntStateOf(0)
        private set
    var periodVersion by mutableIntStateOf(0)
        private set

    fun updateAll(app: Context) {
        if (GeoUpdates.running.value) return
        runTask(R.string.geo_download_done, R.string.geo_download_failed) {
            downloaded = GeoUpdates.download(app)
        }
    }

    fun schedule(app: Context, days: Int) {
        runTask(0, R.string.geo_schedule_failed) {
            withContext(Dispatchers.IO) { GeoUpdates.setInterval(app, days) }
            periodVersion++
        }
    }

    // A result may be delivered during super.onStart(), before the shared
    // client has rebound. Its previous "running" value is stale until then.
    internal suspend fun awaitPicker(state: Dashboard, timeoutMillis: Long = 5_000L) {
        withTimeout(timeoutMillis) {
            snapshotFlow { started && state.phase != "checking" }.first { it }
        }
        if (!ProfileEditSession.available(state)) throw ProfileConflict()
    }

    fun finishPicker(app: Context, uri: Uri?, state: Dashboard) {
        val request = pending
        pending = null
        if (uri == null || running) return
        if (request == null) {
            message = R.string.p_changed
            return
        }
        runTask(R.string.geo_done, R.string.geo_error) {
            awaitPicker(state)
            withContext(Dispatchers.IO) { app.installDatabase(uri, request, this@ResourceTasks, state) }
        }
    }

    internal fun runTask(success: Int, failure: Int, task: suspend () -> Unit) {
        if (busy) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            running = true
            message = try {
                ensureActive()
                task()
                ensureActive()
                success
            } catch (_: LinkageError) {
                R.string.library_failed
            } catch (e: Exception) {
                ensureActive()
                when (e) {
                    is CancellationException, is java.net.SocketTimeoutException, is ProfileConflict -> profileError(e)
                    else -> failure
                }
            } finally {
                running = false
            }
        }
    }
}

class ResourcesActivity : KakushiActivity() {
    private var resumeVersion by mutableIntStateOf(0)
    private val tasks by lazy { ViewModelProvider(this)[ResourceTasks::class.java] }

    override fun onStart() {
        super.onStart()
        tasks.started = true
    }

    override fun onStop() {
        tasks.started = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        resumeVersion++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { ResourcesPage() } }
    }

    @Composable
    private fun ResourcesPage() {
        val version by ProfileStore.changes.collectAsStateWithLifecycle()
        val updating by GeoUpdates.running.collectAsStateWithLifecycle()
        val revision by GeoUpdates.revision.collectAsStateWithLifecycle()
        val app = applicationContext
        var choosing by remember { mutableStateOf(false) }
        val period by produceState<Int?>(null, tasks.periodVersion, resumeVersion) {
            value = withContext(Dispatchers.IO) { GeoUpdates.interval(app) }
        }
        val global by produceState<Result<GlobalGeoInfo>?>(null, revision, resumeVersion) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val profiles = app.profileStore()
                    profiles.snapshot {
                        val store = profiles.globalGeoStore()
                        val files = store.installed()
                        GlobalGeoInfo(files, files.keys.associateWith(store::source))
                    }
                }
            }
        }
        val result by key(version, revision, state.profile, resumeVersion, state.phase, state.sessionId) {
            produceState<Result<GeoResources?>?>(null) {
                value = withContext(Dispatchers.IO) {
                    runCatching { profileStore().geoResources() }
                }
                val profile = value?.getOrNull()?.profile ?: return@produceState
                if (!state.running) return@produceState
                val directory = withContext(Dispatchers.IO) {
                    runCatching { profileStore().concordGeoHome(profile).takeIf { it.canonicalFile == it && it.isDirectory } }
                        .getOrNull()
                } ?: return@produceState
                // Downloads are published by the native process via atomic
                // rename. Watch only this profile while its page is visible.
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    val updates = Channel<Unit>(Channel.CONFLATED)
                    @Suppress("DEPRECATION")
                    val observer = object : FileObserver(directory.path, FileObserver.MOVED_TO or FileObserver.DELETE) {
                        override fun onEvent(event: Int, path: String?) {
                            if (path != null && geoKind(path) != null) updates.trySend(Unit)
                        }
                    }
                    observer.startWatching()
                    try {
                        do {
                            value = withContext(Dispatchers.IO) { runCatching { profileStore().geoResources() } }
                            updates.receive()
                        } while (isActive)
                    } finally {
                        observer.stopWatching()
                        updates.close()
                    }
                }
            }
        }
        val current = result?.getOrNull()
        LaunchedEffect(tasks.message) {
            if (tasks.message != 0) {
                val message = when {
                    tasks.message != R.string.geo_download_done -> getString(tasks.message)
                    tasks.downloaded == 0 -> getString(R.string.geo_download_failed)
                    tasks.downloaded < geoFiles.size -> getString(R.string.geo_download_partial, tasks.downloaded)
                    else -> getString(R.string.geo_download_done)
                }
                Toast.makeText(this@ResourcesActivity, message, Toast.LENGTH_SHORT).show()
                tasks.message = 0
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            tasks.finishPicker(applicationContext, uri, state)
        }
        if (choosing) GeoInterval(period ?: 0, { choosing = false }) { tasks.schedule(app, it) }
        val info = global?.getOrNull()
        val files = info?.files.orEmpty()
        val busy = tasks.busy || updating
        val showGlobalFiles = files.isNotEmpty() || (info != null && current == null && result != null)
        Page(stringResource(R.string.nav_resources), back = ::finish) {
            item { Section(stringResource(R.string.geo_global)) }
            item {
                SettingRow(Icons.Rounded.Refresh,
                    stringResource(when {
                        updating -> R.string.loading
                        files.size == geoFiles.size -> R.string.geo_update_all
                        else -> R.string.geo_download_all
                    }),
                    if (global?.isFailure == true) stringResource(R.string.read_failed) else null,
                    enabled = !busy && global != null, last = false) { tasks.updateAll(app) }
            }
            item {
                SettingRow(Icons.Rounded.DateRange, stringResource(R.string.geo_auto_update),
                    stringResource(period?.let { updatePeriods[it] } ?: R.string.loading),
                    enabled = !tasks.busy && period != null, first = false, last = !showGlobalFiles) { choosing = true }
            }
            if (tasks.running || updating || result == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (showGlobalFiles) itemsIndexed(geoFiles) { index, name ->
                val file = files[name]
                val source = when (info?.sources?.get(name)) {
                    "github" -> "GitHub"
                    "mirror" -> "jsDelivr · ${stringResource(R.string.geo_source_mirror)}"
                    else -> null
                }
                val summary = if (file == null) stringResource(R.string.geo_missing)
                    else listOfNotNull(source, geoDetails(file.bytes, file.modified)).joinToString(" · ")
                SettingRow(ImageVector.vectorResource(R.drawable.network), geoTitle(name), summary,
                    first = false, last = index == geoFiles.lastIndex, multilineSummary = true)
            }
            item {
                Section(current?.let { stringResource(R.string.geo_manual_section, it.profile.name) } ?: stringResource(when {
                    result == null -> R.string.loading
                    result?.isFailure == true -> R.string.read_failed
                    else -> R.string.import_profile
                }))
            }
            if (current != null) itemsIndexed(geoFiles) { index, name ->
                val file = current.installed[name]
                val summary = when {
                    file == null -> stringResource(R.string.geo_missing)
                    file.global -> stringResource(R.string.geo_source_global)
                    else -> geoSummary(file.bytes, file.modified, file.cached)
                }
                SettingRow(null, geoTitle(name, file?.name ?: name), summary, multilineSummary = true,
                    leading = {
                        Icon(Icons.Rounded.LocationOn, stringResource(R.string.geo_choose),
                            tint = MaterialTheme.colorScheme.primary)
                    },
                    first = index == 0, last = index == geoFiles.lastIndex,
                    enabled = ProfileEditSession.available(state) && !busy) {
                    if (busy) return@SettingRow
                    val edit = ProfileEditSession.capture(state) ?: return@SettingRow
                    tasks.pending = current.request(name, edit)
                    try { picker.launch(arrayOf("*/*")) }
                    catch (_: android.content.ActivityNotFoundException) {
                        tasks.pending = null
                        Toast.makeText(this@ResourcesActivity, R.string.no_file, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            if (current != null && files.isNotEmpty()) item {
                Text(stringResource(R.string.geo_priority), Modifier.padding(12.dp, 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
