package app.yoshisumi.kakushi

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import org.json.JSONObject

// ADD_ONLY deliberately leaves the active profile unset. Only a successful
// read with no selectable entries should send a new TV directly to pairing.
internal fun tvSetupDestination(profiles: List<ProfileInfo>?): TvSection =
    if (profiles != null && profiles.none { !it.encrypted }) TvSection.Pair else TvSection.Profiles

internal fun Dashboard.canStopTv(control: HomeControl) =
    running && !preparing && control == homeControl && (!importing || appendSession == control.session)

@Composable
internal fun HomeActivity.tvSetupTarget(): TvSection? {
    val version by ProfileStore.changes.collectAsStateWithLifecycle()
    var target by remember(version) { mutableStateOf<TvSection?>(null) }
    InspectWhileVisible(version) {
        target = try {
            withContext(Dispatchers.IO) { tvSetupDestination(applicationContext.profileStore().list()) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The profiles page owns read errors and retry.
            tvSetupDestination(null)
        }
    }
    return target
}

@Composable
internal fun HomeActivity.TvGroups(nav: TvNavigation) {
    val groups = state.groups
    val detail = nav.group
    val opening = nav.opening
    val target = detail ?: opening?.group
    val live = target?.let { groups.firstOrNull { it.title == target.title && it.type == target.type } }
    val session = state.sessionId
    val feed = if (live != null && state.running && state.groupsLoaded && !state.groupsFailed &&
        (opening == null || opening.session == session)) {
        // The same reader survives the commit from group grid to detail.
        key(session, live.title, live.type) { tvNodeFeed(live, session) }
    } else null
    if (opening != null) {
        val page = feed?.page
        LaunchedEffect(opening, session, live, page) {
            nav.finishGroup(opening, session, live.takeIf { feed != null }, page)
        }
    }
    if (detail != null && (state.idle || state.groupsLoaded && live == null)) {
        LaunchedEffect(detail) { nav.groupRemoved(detail) }
    }
    when {
        state.idle -> TvList(nav, listOf(TvItem("home", stringResource(R.string.idle),
            stringResource(R.string.tab_start_from_home)) { nav.open(TvSection.Home) }), rememberPosition = false)
        state.groupsFailed || state.groupsLoaded && groups.isEmpty() ->
            TvList(nav, listOf(TvItem("retry", stringResource(R.string.net_retry),
                stringResource(if (state.groupsFailed) R.string.failed else R.string.tv_empty)) { proxy.reloadGroups() }),
                rememberPosition = false)
        !state.running || !state.groupsLoaded -> TvLoading()
        detail != null && live != null && feed != null ->
            key(session, live.title, live.type) { TvNodes(nav, live, session, feed) }
        detail != null -> TvLoading()
        else -> {
            val missing = stringResource(R.string.group_selection_missing)
            val rows = remember(groups, session, missing) {
                val routes = GroupRoutes(groups)
                groups.map { group ->
                    fun current() = state.running && state.sessionId == session && group in state.groups
                    TvItem("group:${group.title}", group.title,
                        if (group.selectionMissing) missing else routes.summary(group),
                        longClick = if (group.selectedMember.isNullOrBlank()) null else ({
                            if (current()) nav.prepareGroup(session, group, locate = true)
                        })) {
                        if (current()) nav.prepareGroup(session, group)
                    }
                }
            }
            TvList(nav, rows)
        }
    }
}

private class TvNodeFeed {
    var reload by mutableIntStateOf(0)
    var page by mutableStateOf(TvNodePage())
}

@Composable
private fun HomeActivity.tvNodeFeed(group: Group, session: Long): TvNodeFeed {
    val feed = remember { TvNodeFeed() }
    InspectWhileVisible(session, group.title, feed.reload) {
        // Resuming or retrying must not briefly replace an existing grid,
        // nor authorize a selection against a previous lifecycle's data.
        feed.page = feed.page.copy(validating = true)
        // Provider membership can change without changing the group summary.
        // Only probe while this detail page is resumed. Never mix two walks.
        while (true) {
            val previous = feed.page.probe
            val fresh = try {
                withContext(Dispatchers.Default) {
                    refreshTvNodeSnapshot(previous) { offset ->
                        proxy.inspect("inspectNodes", JSONObject().put("kind", "Group")
                            .put("name", group.title).put("offset", offset))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            feed.page = feed.page.refresh(fresh)
            delay(15_000)
        }
    }
    return feed
}

@Composable
private fun HomeActivity.TvNodes(nav: TvNavigation, group: Group, session: Long, feed: TvNodeFeed) {
    val owner = state.overviewCache
    val page = feed.page
    val snapshot = page.display
    val failed = page.failed
    val retry = if (failed || snapshot?.names?.isEmpty() == true)
        TvItem("retry", stringResource(R.string.net_retry),
            stringResource(if (failed) R.string.failed else R.string.tv_empty)) { feed.reload++ }
    else null
    when {
        retry != null && snapshot?.names.isNullOrEmpty() -> TvList(nav, listOf(retry), rememberPosition = false)
        snapshot == null -> TvLoading()
        else -> {
            var probing by remember(snapshot, owner, failed) { mutableStateOf<String?>(null) }
            fun canProbe() = lifecycle.currentState == Lifecycle.State.RESUMED &&
                state.canProbeTvNode(session, owner, group, nav.group, feed.page, snapshot)
            val rows = remember(snapshot, group, owner, failed) {
                listOfNotNull(retry) + snapshot.names.map { node ->
                    TvItem("node:$node", node, selected = node == group.selectedMember,
                        locked = failed || !group.selectable,
                        longClick = if (failed) null else ({
                            if (probing == null && canProbe()) probing = node
                        })) {
                        if (lifecycle.currentState == Lifecycle.State.RESUMED && feed.page.canSelect(snapshot) &&
                            state.sessionId == session) {
                            liveSelectionGroup(group, nav.group?.title.orEmpty(), owner, state)
                                ?.let { proxy.select(it, node) }
                        }
                    }
                }
            }
            TvList(nav, rows)
            probing?.let { node ->
                TvNodeProbe(group, node, { probing == node && canProbe() }) { probing = null }
            }
        }
    }
}

@Composable
internal fun HomeActivity.TvProfiles(nav: TvNavigation) {
    val version by ProfileStore.changes.collectAsStateWithLifecycle()
    val order by ProfileOrder.changes.collectAsStateWithLifecycle()
    var retry by remember { mutableIntStateOf(0) }
    var profiles by remember { mutableStateOf<List<ProfileInfo>?>(null) }
    var generation by remember { mutableLongStateOf(-1L) }
    var error by remember { mutableStateOf<Int?>(null) }
    InspectWhileVisible(version, order, retry) {
        error = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                val store = applicationContext.profileStore()
                val before = ProfileStore.selectionGeneration
                before to store.displayOrder.load().rows
            }
            generation = loaded.first
            profiles = loaded.second
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = profileError(e)
        }
    }
    val snapshot = profiles
    val problem = error
    when {
        problem != null -> TvList(nav, listOf(TvItem("retry", stringResource(R.string.net_retry),
            stringResource(problem)) { retry++ }), rememberPosition = false)
        snapshot == null -> TvLoading()
        snapshot.isEmpty() -> TvList(nav, listOf(TvItem("pair", stringResource(R.string.pair_devices),
            stringResource(R.string.tv_setup)) { nav.open(TvSection.Pair) }), rememberPosition = false)
        else -> {
            val expected = generation
            val info = rememberTvInfo(snapshot, version, state.idle)
            val locked = stringResource(R.string.p_disconnect)
            val encrypted = stringResource(R.string.concord_encrypted)
            val rows = snapshot.map { profile ->
                val reason = when {
                    profile.encrypted -> encrypted
                    !state.idle && !profile.active -> locked
                    else -> null
                }
                TvItem(profile.id, profile.name, reason, selected = profile.active,
                    available = state.readyForProfileWrite, locked = reason != null,
                    longClick = { if (profiles === snapshot) info(tvProfileInfo(profile, reason)) }) {
                    if (!profile.active && state.readyForProfileWrite && profiles === snapshot)
                        selectTvProfile(profile, expected)
                }
            }
            TvList(nav, rows)
        }
    }
}

private fun HomeActivity.selectTvProfile(profile: ProfileInfo, generation: Long) {
    lifecycleScope.launch {
        if (!state.readyForProfileWrite || lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
        state.preparing = true
        try {
            withContext(Dispatchers.IO) {
                val job = coroutineContext.job
                applicationContext.profileStore().select(profile, generation) { job.ensureActive() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.error = profileError(e)
        } finally {
            state.preparing = false
            proxy.refreshProfile()
        }
    }
}

@Composable
internal fun TvLoading(modifier: Modifier = Modifier) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(160)
        visible = true
    }
    if (!visible) return
    val label = stringResource(R.string.checking)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(26.dp).semantics { contentDescription = label }, strokeWidth = 2.dp)
    }
}

@Composable
internal fun HomeActivity.TvSettings(nav: TvNavigation, options: Appearance) {
    when (nav.category) {
        TvCategory.Network -> TvNetworkSettings(nav)
        TvCategory.Core -> TvCoreSettings(nav)
        TvCategory.Automation, TvCategory.Usage -> TvAutomationSettings(nav)
        TvCategory.Geo -> TvResources(nav)
        TvCategory.About -> TvAbout(nav)
        TvCategory.General -> TvGeneral(nav, options)
    }
}

internal enum class TvCategory(val page: String, val label: Int) {
    General("main", R.string.tv_general),
    Network("network", R.string.nav_network),
    Core("core", R.string.nav_overrides),
    Geo("geo", R.string.nav_resources),
    Automation("automation", R.string.nav_automation),
    Usage("usage", R.string.usage_title),
    About("about", R.string.about),
}

@Composable
private fun HomeActivity.TvGeneral(nav: TvNavigation, options: Appearance) {
    val current = currentLanguage(this)
    val languages = mapOf("" to stringResource(R.string.system)) + languageNames
    if (nav.settingsPage == "main/language") {
        TvList(nav, languages.map { (tag, title) ->
            TvItem("language:$tag", title, selected = current == tag) {
                nav.settingsBack()
                if (current != tag) applyLanguage(tag)
            }
        })
        return
    }
    if (nav.settingsPage == "main/interface") {
        TvInterface(nav, options)
        return
    }
    val info = rememberTvInfo()
    TvList(nav, listOf(
        TvItem("language", stringResource(R.string.language), languages[current]) {
            nav.settingsOpen("main/language")
        },
        TvItem("interface", stringResource(R.string.tv_interface), stringResource(options.interfaceMode.label)) {
            nav.settingsOpen("main/interface")
        },
        TvItem("permissions", stringResource(R.string.tv_permissions), longClick = {
            val status = getString(if (hasLanPermission()) R.string.ov_on else R.string.ov_off)
            info(getString(R.string.local_access) + " · $status\n" + getString(R.string.local_access_summary))
        }) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } catch (_: RuntimeException) { state.error = R.string.no_settings }
        },
    ))
}

@Composable
private fun HomeActivity.TvInterface(nav: TvNavigation, options: Appearance) {
    var confirm by remember { mutableStateOf<InterfaceMode?>(null) }
    val info = rememberTvInfo(options.interfaceMode)
    val rows = mutableListOf<TvItem>()
    for (mode in InterfaceMode.entries) {
        rows += TvItem(mode.name, stringResource(mode.label), selected = mode == options.interfaceMode,
            longClick = {
                val resolved = if (isTelevision(mode)) R.string.tv_television else R.string.tv_phone
                val target = if (mode == InterfaceMode.Auto) "${getString(mode.label)} → ${getString(resolved)}"
                    else getString(mode.label)
                info(getString(R.string.access_active, getString(options.interfaceMode.label)) + "\n" +
                    getString(R.string.tv_interface) + " · " + target)
            }) {
            if (options.interfaceMode != mode) {
                if (!isTelevision(mode) && (isTelevision(InterfaceMode.Auto) ||
                        !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN))) confirm = mode
                else options.changeInterfaceMode(mode)
            }
        }
    }
    TvList(nav, rows) {
        Text(stringResource(R.string.tv_interface), Modifier.padding(bottom = 8.dp),
            style = MaterialTheme.typography.titleMedium)
    }
    confirm?.let { mode ->
        TvConfirm(stringResource(R.string.tv_phone_warning), stringResource(mode.label)) { allowed ->
            confirm = null
            if (allowed) options.changeInterfaceMode(mode)
        }
    }
}
