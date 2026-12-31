package app.yoshisumi.kakushi

import android.app.Activity
import android.app.ActivityOptions
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.material3.CircularProgressIndicator
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class KakushiApp : Application() {
    internal val proxy by lazy { ProxyClient(this) }
    internal val starts = LocalStarts()
    internal val appearance by lazy { Appearance(this) }
    internal val launcherIcons by lazy { LauncherIcons(this) }

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch {
            GeoUpdates.restore(this@KakushiApp)
            ProfileStaging.cleanup(noBackupFilesDir)
            cleanupBackupWork(noBackupFilesDir)
        }
    }
}

// Opaque windows normally use Android's own transitions. While the reminder
// is on screen the two pages must hand it off without animating both windows.
abstract class KakushiActivity : ComponentActivity() {
    internal val proxy get() = (application as KakushiApp).proxy
    internal val state get() = proxy.state
    internal val television get() = isTelevision((application as KakushiApp).appearance.interfaceMode)
    internal val restartOverlay = RestartOverlay()
    private var initialLanguage = ""
    protected open val needsGroups = false
    internal val consent by lazy { ViewModelProvider(this)[LocalConsent::class.java] }
    private val restartPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val target = consent.takeRestart() ?: return@registerForActivityResult
        if (it.resultCode == Activity.RESULT_OK) restartConnection(target.session, target)
        else automationMessage(R.string.canceled)
    }

    internal fun restartConnection(id: Long, returned: RestartConsent? = null) {
        if (state.preparing || state.importing || consent.restart != null) {
            if (returned != null) automationMessage(R.string.canceled)
            return
        }
        lifecycleScope.launch {
            state.preparing = true
            val permit = (application as KakushiApp).starts.permit
            var handedOff = false
            try {
                withTimeout(5000) { snapshotFlow { state.phase }.first { it != "checking" } }
                if (!state.running || state.sessionId != id) return@launch
                val routing = routingWrites.readForStart { preflightRestart() }
                if (permit.cancelled || returned != null && !returned.matches(state.sessionId, routing)) {
                    automationMessage(R.string.canceled)
                    return@launch
                }
                val request = if (routing.useVpn) VpnService.prepare(this@KakushiActivity) else null
                if (request != null) {
                    if (returned != null) automationMessage(R.string.permission)
                    else {
                        consent.restart = RestartConsent(id, routing, permit)
                        restartPermission.launch(request)
                    }
                    return@launch
                }
                if (routing.useRoot && RootAccess.request(this@KakushiActivity, false) != RootResult.GRANTED) {
                    android.widget.Toast.makeText(this@KakushiActivity,
                        getString(R.string.net_root_required, routing.captureMode.label), android.widget.Toast.LENGTH_LONG).show()
                    return@launch
                }
                withTimeout(5000) { snapshotFlow { state.phase }.first { it != "checking" } }
                if (permit.cancelled || isFinishing || !state.running || state.sessionId != id) return@launch
                handedOff = true
                proxy.restart(id, routing)
            } catch (_: TimeoutCancellationException) {
                automationMessage(R.string.no_service)
            } catch (e: CoreFailure) {
                automationMessage(serviceError(e.reason))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                consent.takeRestart()
                automationMessage(R.string.net_io_error)
            } finally {
                if (!handedOff) state.preparing = false
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // Android 13+ applies app locales to the base context itself.
        if (Build.VERSION.SDK_INT >= 33) super.attachBaseContext(newBase)
        else {
            initialLanguage = currentLanguage(newBase)
            super.attachBaseContext(localizedContext(newBase, initialLanguage))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        val handoff = options == null && intent.component?.packageName == packageName &&
            intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK == 0 && restartOverlay.pinned(state.showRestart)
        super.startActivity(intent, if (handoff) ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle() else options)
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        // Also covers toolbar Up, confirming a discard and selecting a node.
        val handoff = this !is AutomationImportActivity && this !is QrCaptureActivity &&
            restartOverlay.pinned(state.showRestart) && !isTaskRoot
        if (handoff && Build.VERSION.SDK_INT >= 34) overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        super.finish()
        if (handoff && Build.VERSION.SDK_INT < 34) overridePendingTransition(0, 0)
    }

    override fun onStart() {
        super.onStart()
        proxy.startPage(needsGroups)
        if (Build.VERSION.SDK_INT < 33 && initialLanguage != currentLanguage(this)) recreate()
    }

    override fun onStop() {
        proxy.stopPage(needsGroups)
        super.onStop()
    }
}

abstract class ImportActivity : KakushiActivity() {
    // The service can stop while the system picker owns the foreground.
    // Retain only the publication policy, never the document URI.
    private var pickerAddOnly = false
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val addOnly = pickerAddOnly
        pickerAddOnly = false
        if (uri != null && !television) proxy.load(addOnly = addOnly) { importDocument(uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pickerAddOnly = savedInstanceState?.getBoolean("pickerAddOnly") ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pickerAddOnly", pickerAddOnly)
        super.onSaveInstanceState(outState)
    }

    protected fun pickFile() {
        pickerAddOnly = state.running
        try { picker.launch(arrayOf("*/*")) }
        catch (_: ActivityNotFoundException) {
            pickerAddOnly = false
            state.error = R.string.no_file
        } catch (_: SecurityException) {
            pickerAddOnly = false
            state.error = R.string.no_file
        }
    }

    protected fun loadLink(url: String) = proxy.load { importLink(url) }

    override fun onResume() {
        super.onResume()
        if (!state.importing) proxy.refreshProfile()
    }
}

class HomeActivity : ImportActivity() {
    internal lateinit var tabs: TabNavigation
        private set
    internal var tvPairRequest by mutableIntStateOf(0)
    internal var manualGroupsOnly by mutableStateOf(false)
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val start = consent.take() ?: return@registerForActivityResult
        if (it.resultCode == Activity.RESULT_OK) prepareStart(returned = start)
        else state.error = R.string.canceled
    }

    override fun onResume() {
        super.onResume()
        // Results are delivered before resume. Discard an abandoned request.
        consent.take()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tabs = TabNavigation(savedInstanceState?.getString("mainTab"))
        manualGroupsOnly = savedInstanceState?.getBoolean("manualGroups") == true
        // Reattach only the preflight waiter, never a transfer or service start.
        consent.geoPrompt?.takeIf { it.start != null }?.let { prepareStart(geo = it) }
        if (savedInstanceState == null && intent.getBooleanExtra("tvPair", false)) tvPairRequest++
        // An interrupted Android 12 switch can leave two icons even after
        // an OS upgrade. Reconcile in the background on a fresh launch.
        if (Build.VERSION.SDK_INT >= 31) {
            val icons = (application as KakushiApp).launcherIcons
            if (icons.selected.value == null) icons.read()
        }
        setContent {
            // A manual switch to the TV surface removes the phone composition.
            // Keep its independent tab positions until this Activity is gone.
            val pages = rememberSaveableStateHolder()
            KakushiTheme { options ->
                var checked by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    if (!checked) {
                        val first = withContext(Dispatchers.IO) {
                            runCatching { readGeoSource(noBackupFilesDir) == null && availableGeo().size < geoFiles.size }
                                .getOrDefault(false)
                        }
                        if (first && consent.geoPrompt == null && !state.running && !state.preparing && tvPairRequest == 0)
                            consent.geoPrompt = LocalConsent.GeoPrompt()
                        checked = true
                    }
                }
                val promptDialog: @Composable () -> Unit = {
                    consent.geoPrompt?.let { prompt ->
                        key(prompt) {
                            GeoChooser(choice = prompt.choice) { ready -> consent.finishGeo(prompt, ready) }
                        }
                    }
                }
                if (LocalTelevision.current) {
                    TvHome(options, ::toggle, promptDialog)
                    return@KakushiTheme
                }
                promptDialog()
                val current = tabs.current
                pages.SaveableStateProvider(current.name) {
                    when (current) {
                        MainTab.Home -> Home(
                            state = state, toggle = ::toggle, openFile = ::pickFile, openLink = ::loadLink,
                            mode = proxy::setMode,
                        )
                        MainTab.Groups -> {
                            // Keep the Activity's status binding. Only this tab's
                            // subscription follows its presence in the composition.
                            LifecycleStartEffect(proxy) {
                                proxy.startPage(needsGroups = true)
                                onStopOrDispose { proxy.stopPage(needsGroups = true) }
                            }
                            GroupsPage(state, manualGroupsOnly, home = { switchTab(MainTab.Home) }, retry = proxy::reloadGroups) { title ->
                                startActivity(Intent(this, GroupActivity::class.java).putExtra(GROUP_TITLE, title))
                            }
                        }
                        MainTab.Devices -> DevicesPage()
                    }
                }
                ServiceError(state)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Only navigation. No invitation, grant or network action is accepted
        // from this exported Activity's extras.
        if (intent.getBooleanExtra("tvPair", false) && television) tvPairRequest++
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("mainTab", tabs.current.name)
        outState.putBoolean("manualGroups", manualGroupsOnly)
        super.onSaveInstanceState(outState)
    }

    internal fun switchTab(target: MainTab): Boolean =
        !isFinishing && !restartOverlay.swiping && lifecycle.currentState == Lifecycle.State.RESUMED &&
            tabs.select(target)

    private fun toggle(control: HomeControl) {
        if (!state.canPress(control)) return
        state.error = null
        if (control.resume) {
            proxy.resumeCapture(control)
        } else if (control.stop) {
            try { if (stopConnection(control.session) == null) state.error = R.string.no_service }
            catch (_: RuntimeException) { state.error = R.string.no_service }
        } else if (!control.add) prepareStart(control)
    }

    private fun prepareStart(
        control: HomeControl? = null, returned: LocalStart? = null, geo: LocalConsent.GeoPrompt? = null,
    ) {
        if (state.preparing || consent.pending != null) {
            if (geo != null && consent.geoPrompt === geo) consent.geoPrompt = null
            if (returned != null || geo != null) state.error = R.string.start_retry
            return
        }
        lifecycleScope.launch {
            state.preparing = true
            try {
                val permit = (application as KakushiApp).starts.permit
                val start = returned ?: geo?.start ?: withContext(Dispatchers.IO) {
                    applicationContext.profileStore().localStart(checkNotNull(control).profileVersion,
                        lastStartedSession(), permit)
                }
                if (geo != null || returned == null && withContext(Dispatchers.IO) { availableGeo().size < geoFiles.size }) {
                    val prompt = geo ?: consent.geoPrompt ?: LocalConsent.GeoPrompt().also { consent.geoPrompt = it }
                    prompt.start = start
                    if (!prompt.result.await()) return@launch
                    lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
                    if (consent.geoPrompt !== prompt) return@launch
                    consent.geoPrompt = null
                    start.checkSelection()
                }
                // Consent can precede the first service reply after onStart.
                state.awaitProfileWrite()
                suspend fun checkedRouting(): NetworkSettings {
                    val service = state.sessionId
                    val routing = routingWrites.readForStart {
                        start.verify(applicationContext.profileStore(), lastStartedSession())
                        networkSettings()
                    }
                    start.checkSelection()
                    if (service == 0L || service != state.sessionId) throw ProfileConflict()
                    if (!state.idle || state.importing || isFinishing) throw ProfileBusy()
                    return routing
                }
                val routing = checkedRouting()
                if (returned != null && !routing.useVpn) throw ProfileConflict()
                if (routing.useRoot) {
                    when (RootAccess.request(this@HomeActivity)) {
                        RootResult.MANAGER_OPENED -> return@launch
                        RootResult.DENIED -> {
                            android.widget.Toast.makeText(this@HomeActivity,
                                getString(R.string.net_root_required, routing.captureMode.label), android.widget.Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        RootResult.GRANTED -> {
                            state.awaitProfileWrite()
                            if (routing != checkedRouting()) throw ProfileConflict()
                        }
                    }
                }
                val request = if (routing.useVpn) VpnService.prepare(this@HomeActivity) else null
                when {
                    request == null -> {
                        start.checkSelection()
                        startProxy(start.key(routing, state.sessionId))
                    }
                    returned != null -> state.error = R.string.permission
                    else -> {
                        consent.pending = start
                        permission.launch(request)
                    }
                }
            } catch (_: TimeoutCancellationException) { state.error = R.string.no_service }
            catch (_: ProfileConflict) { state.error = R.string.start_retry }
            catch (_: ProfileBusy) { if (!state.running) state.error = R.string.start_retry }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                consent.take()
                state.error = R.string.net_io_error
            }
            finally { state.preparing = false }
        }
    }

    private fun startProxy(expected: String) {
        try {
            ContextCompat.startForegroundService(this,
                Intent(this, ProxyService::class.java).putExtra("language", currentLanguage(this))
                    .putExtra(EXTRA_LOCAL_START, expected))
            state.phase = "starting"
        } catch (_: RuntimeException) {
            state.phase = "idle"
            state.error = R.string.denied
        }
    }
}

class SettingsActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A TV switch can recreate the window before the phone dialog exits.
        if (television) return finish()
        setContent { KakushiTheme { Settings(it, state, back = ::finish) } }
    }
}

class ProfilesActivity : ImportActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            KakushiTheme {
                var importing by rememberSaveable { mutableStateOf(false) }
                ProfilesPage(state, back = ::finish, add = { importing = true })
                if (importing) ImportDialog({ importing = false }, ::pickFile, ::loadLink)
                ServiceError(state)
            }
        }
    }
}

class NetworkActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { NetworkPage(state, ::finish) } }
    }
}

class OverrideActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { OverridePage(state, ::finish) } }
    }
}

class AutomationActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { AutomationPage(state, ::finish) } }
    }
}

class ToolsActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            KakushiTheme {
                LaunchedEffect(state.idle) { if (state.idle) finish() }
                if (state.running) InspectPage(proxy, ::finish)
                else Page(getString(R.string.runtime_tools), back = ::finish) { item { CircularProgressIndicator() } }
            }
        }
    }
}

private const val GROUP_TITLE = "groupTitle"

class GroupActivity : KakushiActivity() {
    override val needsGroups = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Never parcel an entire subscription. After process recreation wait
        // for the service's first group snapshot before deciding it disappeared.
        val initial = intent.getStringExtra(GROUP_TITLE) ?: return finish()
        val bookmarks = ViewModelProvider(this)[NodeBookmarks::class.java]
        setContent {
            KakushiTheme {
                var title by rememberSaveable { mutableStateOf(initial) }
                val session = state.overviewCache
                val visits = remember(session) { bookmarks.forSession(session) }
                val destination = groupDestination(title, state.phase, state.groupsLoaded, state.groups)
                LaunchedEffect(destination) {
                    if (destination == GroupDestination.Close && !isFinishing) finish()
                }
                if (destination !is GroupDestination.Ready) {
                    Page(title, back = ::finish) {
                        if (state.running && state.groupsFailed) {
                            inspectStatus(loading = false, failed = true, empty = false, retry = proxy::reloadGroups)
                        } else item { CircularProgressIndicator() }
                    }
                } else {
                    val group = destination.group
                    val groups = state.groups
                    LaunchedEffect(visits, groups) { visits.retain(groups) }
                    GroupPage(groups, group, back = ::finish, switch = { next ->
                        if (!isFinishing && session === state.overviewCache && title == group.title &&
                            groupDestination(next, state.phase, state.groupsLoaded, state.groups) is GroupDestination.Ready
                        ) title = next
                    }) {
                        key(session, group.title, group.type) {
                            InspectNodes(proxy, group.title, group, ::finish, visits) { node ->
                                if (isFinishing || isDestroyed) return@InspectNodes
                                val live = liveSelectionGroup(group, title, session, state) ?: return@InspectNodes
                                proxy.select(live, node)
                                if (state.groups.size == 1) finish()
                            }
                        }
                    }
                    ServiceError(state)
                }
            }
        }
    }
}
