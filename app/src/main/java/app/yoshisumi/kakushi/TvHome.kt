package app.yoshisumi.kakushi

import android.view.KeyCharacterMap
import android.view.KeyEvent as AndroidKey
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface as TvSurface
import java.lang.ref.WeakReference
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal class TvItem(
    val id: String, val title: String, val detail: String? = null,
    val selected: Boolean = false, available: Boolean = true,
    val fullText: Boolean = false,
    val longClick: (() -> Unit)? = null,
    val locked: Boolean = false,
    val click: () -> Unit = {},
) {
    // Saving or checking permissions temporarily blocks repeat input. Only
    // a real restriction should add a padlock and change the row's width.
    val available = available && !locked
}

internal val LocalTvRestart = compositionLocalOf<FocusRequester?> { null }
internal val LocalTvNavigation = staticCompositionLocalOf<TvNavigation?> { null }
private val LocalTvInteractive = compositionLocalOf { true }
private val LocalTvGate = compositionLocalOf<TvInputGate?> { null }
private val LocalTvEntry = compositionLocalOf<State<Float>?> { null }
private val LocalTvColumns = compositionLocalOf { 1 }

// Changing destinations updates the navigation state synchronously. Do not
// wait for recomposition to revoke a press on the outgoing surface.
internal class TvInputGate(
    private val nav: TvNavigation, private val menu: Boolean,
    private val progress: () -> Float = { 0f }, private val resumed: () -> Boolean = { true },
) {
    private val request = nav.request
    fun accepts(value: Float = progress(), entrance: Float = 1f) =
        resumed() && nav.request == request && nav.inRail == menu && entrance == 1f &&
            (menu || value == 0f && nav.opening == null)
}

private class TvPosition(var id: String? = null, var index: Int = 0)

// Disabling the right pane can make Compose focus the first rail item
// synchronously, before the effect that restores the actual category runs.
internal class TvRailHandoff(private val nav: TvNavigation) {
    private val request = nav.request
    val target = nav.menu
    private var arrived = false
    fun active() = nav.inRail && request == nav.request
    fun focused(category: TvCategory) {
        if (!active() || !arrived && category != target) return
        arrived = true
        nav.rememberMenu(category)
    }

    fun enter(category: TvCategory) {
        // A quick OK/right can reach the temporary focus owner too. Keep
        // direct clicks on the pinned rail available while editing content.
        if (request == nav.request && !nav.inSettingsDetail && (!nav.inRail || arrived || category == target))
            nav.choose(category)
    }
}

internal class TvOpening(val session: Long, val group: Group, val locate: Boolean)

// Rotation can change both panes at once. Retain bookmarks only in memory,
// and release them when the user deliberately leaves TV mode.
internal class TvWindowState : ViewModel() {
    var navigation = TvNavigation()
        private set
    val permission = TvPermissionDraft()
    val debug = TvDebug()

    fun leave() {
        navigation = TvNavigation()
        permission.clearAction()
        debug.reset()
    }
}

internal class TvNavigation {
    var section by mutableStateOf(TvSection.Home)
        private set
    var group by mutableStateOf<Group?>(null)
        private set
    var opening by mutableStateOf<TvOpening?>(null)
        private set
    val heading get() = group?.title?.takeIf { section == TvSection.Groups }
    var inRail by mutableStateOf(false)
        private set
    var menu by mutableStateOf(TvCategory.General)
        private set
    var settingsPage by mutableStateOf("main")
        private set
    var geoChoice by mutableStateOf<GeoChoice?>(null)
        private set
    val category get() = TvCategory.entries.first { it.page == settingsPage.substringBefore('/') }
    val inSettingsDetail get() = section == TvSection.Settings && settingsPage != category.page
    private val history = mutableListOf<String>()
    private enum class PairParent { SettingsRail, SettingsContent }
    private var pairParent: PairParent? = null
    private val settingsPositions = mutableMapOf<String, TvPosition>()
    var request by mutableIntStateOf(0)
        private set
    var outsideHome = false
    private val positions = mutableMapOf<TvSection, TvPosition>()
    private val nodes = mutableMapOf<Pair<String, String>, TvPosition>()
    private var session: Long? = null
    private var visited: WeakReference<PairInvite>? = null
    private val position get() = group?.let { nodes.getOrPut(it.title to it.type) { TvPosition() } }
        ?: if (section == TvSection.Settings) settingsPositions.getOrPut(settingsPage) { TvPosition() }
        else positions.getOrPut(section) { TvPosition() }

    fun retainGroups(current: Long, groups: List<Group>?) {
        opening?.let { pending ->
            if (pending.session != current || groups?.none {
                    it.title == pending.group.title && it.type == pending.group.type
                } == true) opening = null
        }
        if (session != current) {
            if (session != null) group?.let(::groupRemoved)
            session = current
            positions.remove(TvSection.Groups)
            nodes.clear()
        }
        if (groups != null && nodes.isNotEmpty()) nodes.keys.retainAll(groups.mapTo(hashSetOf()) { it.title to it.type })
    }

    fun newCode(offer: PairInvite) = visited?.get() !== offer

    fun rememberRow(id: String, index: Int, offer: PairInvite? = null) {
        if (opening?.let { id != "group:${it.group.title}" } == true) cancelOpening()
        if (offer != null && newCode(offer)) visited = WeakReference(offer)
        position.id = id
        position.index = index
    }

    fun target(ids: List<String>, selected: Int, newHeader: Boolean = false) = when {
        inRail || ids.isEmpty() -> -1
        newHeader -> 0
        // A category lists independent settings, not a single-choice picker.
        // A checked switch or capture mode is not the initial focus target.
        section == TvSection.Settings && settingsPage == category.page ->
            tvFocusIndex(ids, position.id, position.index, 0)
        else -> tvFocusIndex(ids, position.id, position.index, selected)
    }

    // Modes disappear temporarily while reconnecting. Their numerical
    // indices would map to unrelated profile, group and pairing actions.
    fun homeTarget(ids: List<String>) = when {
        inRail || outsideHome || ids.isEmpty() -> -1
        else -> ids.indexOf(position.id).coerceAtLeast(0)
    }

    fun open(target: TvSection, detail: Group? = null, rail: Boolean = false) {
        opening = null
        geoChoice = null
        pairParent = when {
            target != TvSection.Pair -> null
            section != TvSection.Settings -> pairParent
            inRail -> PairParent.SettingsRail
            else -> PairParent.SettingsContent
        }
        section = target
        if (target != TvSection.Settings && pairParent == null) {
            history.clear()
            settingsPage = menu.page
            settingsPositions.clear()
        }
        group = detail
        inRail = rail
        outsideHome = false
        request++
    }

    // Keep the existing group grid and its focus until we have actual rows
    // (or an error/empty state). A pending load is not a destination.
    fun prepareGroup(current: Long, target: Group, locate: Boolean = false) {
        if (section != TvSection.Groups || group != null || inRail) return
        opening = TvOpening(current, target, locate)
    }

    fun cancelOpening() {
        opening = null
    }

    fun finishGroup(pending: TvOpening, current: Long, live: Group?, page: TvNodePage?) {
        if (opening !== pending) return
        if (pending.session != current || live == null ||
            pending.group.title != live.title || pending.group.type != live.type) {
            opening = null
            return
        }
        if (page?.ready != true) return
        if (pending.locate && !live.selectedMember.isNullOrBlank()) locateTvMember(live)
        else open(TvSection.Groups, live)
    }

    fun rememberMenu(destination: TvCategory) {
        if (!inRail || menu == destination) return
        geoChoice = null
        menu = destination
        if (section == TvSection.Settings && category != destination) {
            history.clear()
            settingsPage = destination.page
        }
    }

    fun enterContent(target: TvSection = section) = open(target, group.takeIf { target == section })

    fun chooseGeoSource() {
        if (section == TvSection.Settings && category == TvCategory.Geo && geoChoice == null)
            geoChoice = GeoChoice()
    }

    fun dismissGeoSource(choice: GeoChoice) {
        if (geoChoice === choice) geoChoice = null
    }

    fun mainMenu() = open(TvSection.Home)

    fun settingsDirectory() {
        // A fresh visit from Home, not a return from a child or pairing.
        menu = TvCategory.General
        settingsPage = menu.page
        history.clear()
        open(TvSection.Settings, rail = true)
    }

    fun choose(destination: TvCategory) {
        menu = destination
        history.clear()
        settingsPage = destination.page
        settingsPositions.remove(settingsPage)
        open(TvSection.Settings)
    }

    fun settingsOpen(page: String) {
        if (section != TvSection.Settings || page == settingsPage) return
        history.add(settingsPage)
        settingsPage = page
        open(TvSection.Settings)
    }

    fun settingsBack(): Boolean {
        if (section != TvSection.Settings || history.isEmpty()) return false
        settingsPage = history.removeAt(history.lastIndex)
        open(TvSection.Settings)
        return true
    }

    // Only the settings stack owns a left boundary. A held key must not
    // skip the parent list or continue past the category directory.
    fun leftEdge(repeat: Int) {
        if (repeat == 0 && section == TvSection.Settings && !inRail) back()
    }

    fun back(): Boolean {
        if (opening != null) {
            opening = null
            return true
        }
        if (section == TvSection.Settings) {
            if (inRail) mainMenu() else if (!settingsBack()) rail()
            return true
        }
        if (pairParent != null && !inRail) {
            menu = category
            open(TvSection.Settings, rail = pairParent == PairParent.SettingsRail)
            return true
        }
        when (tvBack(section, group != null, inRail)) {
            TvBack.CloseMenu -> enterContent()
            TvBack.Groups -> open(TvSection.Groups)
            TvBack.Home -> open(TvSection.Home)
            TvBack.Exit -> return false
        }
        return true
    }

    fun rail(target: TvCategory = if (section == TvSection.Settings) category else menu) {
        opening = null
        menu = target
        inRail = true
        request++
    }

    fun pairingRequest() {
        positions.remove(TvSection.Pair)
        open(TvSection.Pair)
    }

    fun groupRemoved(expected: Group) {
        if (group !== expected) return
        nodes.remove(expected.title to expected.type)
        group = null
        // A background refresh must not move the menu back to the Groups
        // button while the remote is already pointing at another destination.
        if (!inRail) request++
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeActivity.TvHome(
    options: Appearance, toggle: (HomeControl) -> Unit, promptDialog: @Composable () -> Unit = {},
) {
    val tv = remember(this) { ViewModelProvider(this)[TvWindowState::class.java] }
    val nav = tv.navigation
    DisposableEffect(tv) {
        onDispose {
            if (!isChangingConfigurations) tv.leave()
        }
    }
    val sessionId = state.sessionId
    val groups = if (state.groupsLoaded) state.groups else null
    LaunchedEffect(sessionId, groups) { nav.retainGroups(sessionId, groups) }
    val approval by DeviceHost.gate.approval.collectAsStateWithLifecycle()
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val notification = tvPairRequest
    LaunchedEffect(notification, approval) {
        if (notification > 0 || approval != null && !nav.inRail && nav.section != TvSection.Pair) nav.pairingRequest()
        if (notification > 0 && tvPairRequest == notification) tvPairRequest = 0
    }
    val back = tvBack(nav.section, nav.group != null, nav.inRail)
    BackHandler(enabled = back != TvBack.Exit) { nav.back() }
    if (nav.section == TvSection.Groups) {
        LifecycleStartEffect(proxy) {
            proxy.startPage(needsGroups = true)
            onStopOrDispose { proxy.stopPage(needsGroups = true) }
        }
    }
    // Keep peer identifiers, labels, group names and lazy item keys out of
    // the Activity saved state, even when Android displays a permission sheet.
    val overscan = remember(this, LocalConfiguration.current.uiMode) { isTelevision(InterfaceMode.Auto) }
    CompositionLocalProvider(LocalTvDebug provides tv.debug.takeUnless { overscan }, LocalTvNavigation provides nav) {
        TvWindow(tv, nav, options, toggle, overscan, resumed, approval, promptDialog)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeActivity.TvWindow(
    tv: TvWindowState, nav: TvNavigation, options: Appearance, toggle: (HomeControl) -> Unit,
    overscan: Boolean, resumed: Boolean, approval: PairApproval?, promptDialog: @Composable () -> Unit,
) {
    // Transient bars overlay the content. Only permanent obstructions and
    // the keyboard should change the layout when the user swipes from an edge.
    val safe = tvWindowInsets()
    Surface(Modifier.fillMaxSize().tvDebugInput(nav)) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(safe),
            contentAlignment = Alignment.TopCenter) {
            val density = LocalDensity.current
            val height = maxHeight
            val layout = remember(maxWidth, height, density.fontScale, overscan) {
                TvLayout(maxWidth.value, height.value, density.fontScale, overscan)
            }
            val tvDensity = remember(density, layout) {
                Density(density.density * layout.scale, density.fontScale.coerceAtLeast(1f))
            }
            // Only the opaque launcher key is saveable; the choice and pending
            // LAN request stay in memory for this visit to the resources page.
            CompositionLocalProvider(LocalDensity provides tvDensity) {
                promptDialog()
                nav.geoChoice?.let { choice ->
                    key(choice) {
                        GeoChooser(refresh = true, choice = choice) { nav.dismissGeoSource(choice) }
                    }
                }
            }
            CompositionLocalProvider(LocalDensity provides tvDensity, LocalSaveableStateRegistry provides null) {
                val targets = remember { TvCategory.entries.associateWith { FocusRequester() } }
                val restart = remember { FocusRequester() }
                var focusedRestartInline by remember { mutableStateOf<Boolean?>(null) }
                val showRestart = state.showRestart
                val inline = showRestart && layout.restartInRail
                // Resizing can move the focused action into a closed drawer.
                // Capture its placement before the old focus node is detached.
                val restoreRestart = focusedRestartInline
                LaunchedEffect(showRestart, inline, nav.inRail) {
                    if (restoreRestart != null && (!showRestart || restoreRestart != inline)) {
                        focusedRestartInline = null
                        if (nav.inRail) nav.rail(nav.menu) else nav.enterContent()
                    }
                }
                val reminder: @Composable (Modifier, Boolean, ((Int) -> Boolean)?) -> Unit = { modifier, iconOnly, inView ->
                    val session = state.sessionId
                    val title = stringResource(R.string.net_changed) + " · " + stringResource(R.string.net_restart)
                    TvButton(TvItem("restart:$session", title, selected = true,
                        available = state.running && state.canEditSettings) {
                        if (lifecycle.currentState == Lifecycle.State.RESUMED && state.showRestart &&
                            state.sessionId == session && state.running && state.canEditSettings)
                            restartConnection(session)
                    }, modifier.focusRequester(restart).focusProperties {
                        up = if (inline) targets.getValue(TvCategory.entries.last()) else FocusRequester.Cancel
                        down = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    }.onFocusChanged {
                        focusedRestartInline = if (it.isFocused) inline else null
                        if (it.isFocused) nav.cancelOpening()
                        if (it.isFocused && !inline && nav.section == TvSection.Home) nav.outsideHome = true
                    }
                        .onPreviewKeyEvent {
                            if (!inline && it.key == Key.DirectionUp) {
                                if (it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount == 0)
                                    nav.enterContent()
                                true
                            } else if (!inline && it.key == Key.DirectionLeft) {
                                if (it.type == KeyEventType.KeyDown) nav.leftEdge(it.nativeKeyEvent.repeatCount)
                                true
                            } else false
                        },
                        ImageVector.vectorResource(R.drawable.connection_restart), iconOnly, inView = inView,
                        onRight = { if (nav.inRail == inline) nav.enterContent() })
                }
                val bottom = layout.bottom(0f).dp
                val floating = showRestart && !inline
                var restartPx by remember(floating, tvDensity) { mutableIntStateOf(0) }
                // Reserve the actual wrapped action, fade and safe inset just once.
                val tail = when {
                    !floating -> bottom
                    restartPx > 0 -> with(tvDensity) { restartPx.toDp() }
                    else -> TV_RESTART_FADE + 54.dp + bottom
                }
                val bounds = remember(tvDensity, tail) { TvFocusBounds(with(tvDensity) { tail.roundToPx().toFloat() }) }
                val open = nav.inRail
                val settings = nav.section == TvSection.Settings
                val pinned = settings && !layout.compact
                val railEntry = if (settings) rememberPageEntrance(TvSection.Settings) else null
                // On first entry even the compact directory rises like Pair.
                // Slide the drawer only when reopening it within Settings.
                val animation = key(settings) {
                    animateFloatAsState(if (open && !pinned) 1f else 0f, tween(if (open) 250 else 190),
                        label = "TV menu")
                }
                val progress = if (pinned) 0f else animation.value
                fun gate(menu: Boolean) = TvInputGate(nav, menu, { animation.value },
                    { lifecycle.currentState == Lifecycle.State.RESUMED })
                val pageGate = remember(nav, nav.request) { gate(false) }
                val drawerGate = remember(nav, nav.request) { gate(true) }
                val top = (layout.insetY / layout.scale).dp
                val side = (layout.insetX / layout.scale).dp
                val width = side + layout.rail.dp
                // Moving across a wide button can stay inside its hit box.
                // Cancel that tap at touch slop, without navigating anywhere.
                Box(Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                    }
                }) {
                    TvBackdrop(progress, width) {
                        val covered = if (open && !pinned) Modifier.clearAndSetSemantics {} else Modifier
                        val start = if (pinned) width + 16.dp else side
                        Column(Modifier.fillMaxSize().padding(start = start, end = side, top = top).then(covered)) {
                            CompositionLocalProvider(
                                LocalTvEnd provides tail, LocalBringIntoViewSpec provides bounds,
                                LocalTvInteractive provides !open,
                                LocalTvGate provides pageGate,
                                LocalTvRestart provides restart.takeIf { floating },
                                LocalTvColumns provides tvGridColumns(layout.content, tvDensity.fontScale),
                            ) {
                                TvHeading(nav, layout, settings = settings, pinned = pinned, hidden = open && !pinned)
                                val surface = MaterialTheme.colorScheme.surface
                                val backdrop = remember(floating, tail, surface) {
                                    if (floating) Modifier.tvRestartBlur(tail, surface)
                                    else Modifier.scrollEdge(tail, surface)
                                }
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    Box(Modifier.fillMaxSize().then(backdrop)) {
                                        // Async lists start the transition when they have
                                        // something to draw, not when the read begins.
                                        when (val section = nav.section) {
                                            TvSection.Groups -> TvGroups(nav)
                                            TvSection.Profiles -> TvProfiles(nav)
                                            TvSection.Home -> TvEntry(section) { TvOverview(nav, layout, toggle) }
                                            TvSection.Pair -> TvEntry(section) { TvPairing(nav, layout, tv.permission) }
                                            TvSection.Settings -> TvEntry(nav.settingsPage) { TvSettings(nav, options) }
                                        }
                                    }
                                    if (floating) {
                                        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                            .onSizeChanged { restartPx = it.height }) {
                                            // Don't let a tap in the fade reach an obscured list item.
                                            Spacer(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures {} })
                                            reminder(Modifier.padding(top = TV_RESTART_FADE, bottom = bottom),
                                                false, null)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (railEntry != null && (pinned || open || progress > 0f)) {
                        val surface = MaterialTheme.colorScheme.surface
                        val railBounds = remember(tvDensity, bottom) {
                            TvFocusBounds(with(tvDensity) { bottom.roundToPx().toFloat() })
                        }
                        val shade = Brush.horizontalGradient(
                            0f to surface.copy(alpha = .86f), .56f to surface.copy(alpha = .66f),
                            1f to Color.Transparent,
                            endX = with(tvDensity) { (width * 1.65f).toPx() })
                        if (!pinned) Box(Modifier.matchParentSize().graphicsLayer { alpha = progress }
                            .background(shade).pointerInput(drawerGate, railEntry) {
                                detectTapGestures {
                                    if (drawerGate.accepts(entrance = railEntry.value)) nav.choose(nav.menu)
                                }
                            })
                        CompositionLocalProvider(LocalTvEnd provides bottom, LocalBringIntoViewSpec provides railBounds,
                            LocalTvEntry provides railEntry,
                            LocalTvInteractive provides (open || pinned), LocalTvGate provides
                                (if (pinned && !open) pageGate else drawerGate)) {
                            Column(Modifier.width(width).fillMaxHeight()
                                .graphicsLayer {
                                    translationX = if (pinned) 0f else -size.width * (1f - progress)
                                    alpha = if (pinned) 1f else progress
                                }
                                .padding(start = side, top = top)
                                .then(if (open || pinned) Modifier else Modifier.clearAndSetSemantics {})) {
                                TvHeading(nav, layout, settings = true)
                                Box(Modifier.fillMaxSize().pageEntrance(railEntry)) {
                                    TvRail(nav, layout, targets, restart) { inView ->
                                        if (inline) reminder(Modifier, false, inView)
                                    }
                                }
                            }
                        }
                    }
                }
                if (resumed) {
                    val attempt = approval
                    if (attempt != null) key(attempt) { TvApproval(attempt) }
                    else state.notice?.let { notice ->
                        key(notice) {
                            TvConfirm(stringResource(notice.message), null) { state.dismiss(notice) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun tvWindowInsets(): WindowInsets {
    val activity = androidx.activity.compose.LocalActivity.current
    val inWindow = remember(activity, LocalConfiguration.current) { activity?.isInMultiWindowMode == true }
    return if (inWindow) WindowInsets.safeDrawing.union(WindowInsets.waterfall)
    else WindowInsets.displayCutout.union(WindowInsets.waterfall).union(WindowInsets.ime).union(WindowInsets.captionBar)
}

@Composable
private fun TvSettingsTitle(height: Dp) {
    val label = stringResource(R.string.settings)
    val density = LocalDensity.current
    val locales = LocalConfiguration.current.locales
    val ink = remember(label, height, density, locales) {
        val px = with(density) { height.toPx() }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            textLocales = locales
            textSize = px
        }
        val bounds = android.graphics.Rect()
        paint.getTextBounds(label, 0, label.length, bounds)
        TvTitleInk(px, bounds.top.toFloat(), bounds.bottom.toFloat())
    }
    // Measure the entire line, but place the glyphs (not the font's extra
    // ascent/descent) inside exactly the same slot as the home wordmark.
    Text(label, Modifier.semantics { heading() }.layout { measurable, constraints ->
        val text = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        val y = ink.baseline.roundToInt() - text[FirstBaseline]
        layout(text.width, constraints.maxHeight) { text.placeRelative(0, y) }
    }, fontSize = with(density) { ink.fontSize.toSp() }, fontWeight = FontWeight.Bold,
        lineHeight = with(density) { (height * 1.4f).toSp() }, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TvHeading(
    nav: TvNavigation, layout: TvLayout, settings: Boolean, pinned: Boolean = false, hidden: Boolean = false,
) {
    val short = layout.safeHeight < 368f * LocalDensity.current.fontScale
    val height = if (short) 30.dp else 36.dp
    val header = if (short) 48.dp else 68.dp
    val top = if (pinned) (header - height) / 2f else tvHeadingTop(header.value, height.value).dp
    Row(Modifier.fillMaxWidth().height(header).padding(start = 6.dp)
        .wrapContentHeight(Alignment.Top).offset(y = top).height(height),
        verticalAlignment = Alignment.CenterVertically) {
        if (hidden) return@Row
        if (settings) {
            if (!pinned) {
                TvSettingsTitle(height)
                return@Row
            }
            val size = with(LocalDensity.current) { height.toSp() }
            Text(stringResource(nav.category.label), Modifier.semantics { heading() },
                fontSize = size * .71f, lineHeight = size, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            return@Row
        }
        Icon(ImageVector.vectorResource(R.drawable.kakushi_wordmark), "Kakushi",
            Modifier.fillMaxHeight().aspectRatio(262f / 56f)
                .tvDebugLogo()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithCache {
                    val brush = tvGradient()
                    onDrawWithContent { drawContent(); drawRect(brush, blendMode = BlendMode.SrcIn) }
                })
        val heading = nav.heading
        if (heading != null) {
            // The wordmark ink ends above the bottom of its vector. Match
            // the optical centre of the name, including a leading emoji.
            val fade = remember(heading) { Animatable(0f) }
            LaunchedEffect(fade) { fade.animateTo(1f, tween(180)) }
            Text(heading, Modifier.weight(1f).padding(start = 18.dp).offset(y = (-2).dp)
                .graphicsLayer { alpha = fade.value },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        } else if (nav.opening != null) {
            Spacer(Modifier.weight(1f))
            TvLoading(Modifier.size(28.dp))
        }
    }
}

@Composable
private fun HomeActivity.TvRail(
    nav: TvNavigation, layout: TvLayout, targets: Map<TvCategory, FocusRequester>, restart: FocusRequester,
    extra: @Composable ((Int) -> Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.width(layout.rail.dp).fillMaxHeight()) {
        val tail = LocalTvEnd.current
        val size = TvRailSize((maxHeight - tail).value)
        val scroll = rememberScrollState()
        val endPx = with(LocalDensity.current) { tail.roundToPx() }
        val gap = with(LocalDensity.current) { size.spacing.dp.roundToPx() }
        val heights = remember { IntArray(TvCategory.entries.size) }
        val window = LocalWindowInfo.current
        val handoff = remember(nav, nav.request, window.isWindowFocused) { TvRailHandoff(nav) }
        val categoriesEnabled = LocalTvInteractive.current && !nav.inSettingsDetail
        val entry = LocalTvEntry.current
        LaunchedEffect(handoff) {
            if (!handoff.active() || !window.isWindowFocused) return@LaunchedEffect
            val requester = targets.getValue(handoff.target)
            if (!requester.requestFocus()) {
                withFrameNanos { }
                if (!handoff.active() || !window.isWindowFocused || !requester.requestFocus()) return@LaunchedEffect
            }
            handoff.focused(handoff.target)
        }
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = tail)
            .focusGroup(), verticalArrangement = Arrangement.spacedBy(size.spacing.dp)) {
            TvCategory.entries.forEach { destination ->
                val icon = when (destination) {
                    TvCategory.General -> Icons.Rounded.Settings
                    TvCategory.Network -> ImageVector.vectorResource(R.drawable.network)
                    TvCategory.Core -> Icons.Rounded.Build
                    TvCategory.Geo -> Icons.Rounded.LocationOn
                    TvCategory.Automation -> Icons.Rounded.DateRange
                    TvCategory.Usage -> Icons.AutoMirrored.Rounded.List
                    TvCategory.About -> Icons.Rounded.Info
                }
                fun enter() {
                    if (categoriesEnabled && entry?.value == 1f) handoff.enter(destination)
                }
                // Use the same inactive appearance as the content preview.
                // Neither the Settings heading nor Restart belongs to this group.
                CompositionLocalProvider(LocalTvInteractive provides categoriesEnabled) {
                    TvButton(TvItem(destination.name, stringResource(destination.label),
                        selected = nav.section == TvSection.Settings && destination == nav.category, click = ::enter),
                        Modifier.focusRequester(targets.getValue(destination)).focusProperties {
                            up = TvCategory.entries.getOrNull(destination.ordinal - 1)?.let { targets.getValue(it) }
                                ?: FocusRequester.Cancel
                            down = TvCategory.entries.getOrNull(destination.ordinal + 1)?.let { targets.getValue(it) }
                                ?: if (state.showRestart && layout.restartInRail) restart else FocusRequester.Cancel
                            left = FocusRequester.Cancel
                            right = FocusRequester.Cancel
                        }.onSizeChanged { heights[destination.ordinal] = it.height }
                            .onFocusChanged { if (it.isFocused) handoff.focused(destination) },
                        icon, false, size.button.dp, inView = { height ->
                            val start = (0 until destination.ordinal).sumOf { heights[it] + gap }
                            !scroll.isScrollInProgress && tvActionInView(start - scroll.value + height,
                                height, scroll.viewportSize - endPx)
                        }, onRight = ::enter)
                }
            }
            extra { height -> !scroll.isScrollInProgress &&
                tvRailEndInView(scroll.maxValue - scroll.value, height, scroll.viewportSize, endPx) }
        }
    }
}

@Composable
private fun TvEntry(destination: Any, content: @Composable () -> Unit) {
    // Focus and Back stay live. Confirm requires the real entry progress.
    EnteringPageWithProgress(destination) { entry ->
        CompositionLocalProvider(LocalTvEntry provides entry, content = content)
    }
}

@Composable
internal fun TvList(
    nav: TvNavigation, rows: List<TvItem>, preferSelection: Boolean = true,
    rememberPosition: Boolean = true, offer: PairInvite? = null,
    animateChanges: Boolean = false,
    header: (@Composable () -> Unit)? = null,
) {
    val columns = LocalTvColumns.current
    if (nav.section == TvSection.Groups || nav.section == TvSection.Profiles) {
        TvEntry(nav.group ?: nav.section) {
            if (columns > 1 && rows.size > 1) TvGrid(nav, rows, columns, preferSelection, rememberPosition)
            else TvColumn(nav, rows, preferSelection, rememberPosition, offer, header)
        }
        return
    }
    TvColumn(nav, rows, preferSelection, rememberPosition, offer, header, animateChanges)
}

@Composable
private fun TvColumn(
    nav: TvNavigation, rows: List<TvItem>, preferSelection: Boolean, rememberPosition: Boolean,
    offer: PairInvite?, header: (@Composable () -> Unit)?, animateChanges: Boolean = false,
) {
    val restart = LocalTvRestart.current
    val scope = rememberCoroutineScope()
    val ids = remember(rows) { rows.map { it.id } }
    val initial = remember {
        nav.target(ids, if (preferSelection) rows.indexOfFirst { it.selected } else 0,
            offer != null && nav.newCode(offer))
    }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = tvInitialRow(initial, 1))
    var placed by remember { mutableStateOf(false) }
    val request = nav.request
    val tail = LocalTvEnd.current
    val window = LocalWindowInfo.current
    var inside by remember(nav, request) { mutableStateOf<Boolean?>(null) }
    var restoring by remember(nav, request) {
        mutableStateOf(nav.section == TvSection.Settings && !nav.inRail)
    }
    fun active() = request == nav.request && !nav.inRail && window.isWindowFocused && (restoring || inside != false)
    var pending by remember(request, ids, offer) { mutableStateOf<String?>(null) }
    // A restored item may be hundreds of rows outside the composed viewport.
    // Scroll first; request only from the attached item, never a stale requester.
    LaunchedEffect(request, ids, offer, window.isWindowFocused) {
        if (active()) {
            val index = nav.target(ids, if (preferSelection) rows.indexOfFirst { it.selected } else 0,
                offer != null && nav.newCode(offer))
            if (index < 0) return@LaunchedEffect
            val info = list.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.key == ids[index] }
            val delta = item?.let {
                TvFocusBounds(info.afterContentPadding.toFloat()).calculateScrollDistance(
                    (it.offset - info.viewportStartOffset).toFloat(), it.size.toFloat(), info.viewportSize.height.toFloat())
            }
            if (delta != 0f) {
                when {
                    !placed || restoring -> list.scrollToItem(index)
                    delta == null -> list.animateScrollToItem(index)
                    else -> list.tvScrollBy(delta)
                }
            }
            if (active()) pending = ids[index]
        }
    }
    LazyColumn(Modifier.fillMaxSize().onFocusChanged {
        if (it.hasFocus || inside == true) inside = it.hasFocus
        if (inside == false && !restoring) pending = null
    }.onPreviewKeyEvent {
        if (it.key != Key.DirectionLeft) false else {
            if (it.type == KeyEventType.KeyDown) nav.leftEdge(it.nativeKeyEvent.repeatCount)
            true
        }
    }.focusGroup(), state = list, contentPadding = PaddingValues(bottom = tail),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
            val headerItem = index == 0 && offer != null && header != null
            if (index == 0 && offer == null && header != null) header()
            val target = pending == row.id
            val requester = remember(row.id) { FocusRequester() }
            val reader = remember(row.id, request) { TvReader() }
            DisposableEffect(reader) { onDispose { reader.cancel() } }
            // Stable keys animate insertions and move their neighbours without
            // replaying the page entrance or retaining outgoing click targets.
            val motion = if (animateChanges) Modifier.animateItem(
                fadeInSpec = tween(190), placementSpec = tween(200), fadeOutSpec = tween(120),
            ) else Modifier
            val itemModifier = motion.focusRequester(requester)
                .focusProperties {
                    if (index == 0) up = FocusRequester.Cancel
                    if (index == rows.lastIndex) down = restart ?: FocusRequester.Cancel
                }
                .onPreviewKeyEvent {
                    if (it.type != KeyEventType.KeyDown ||
                        it.key != Key.DirectionUp && it.key != Key.DirectionDown) return@onPreviewKeyEvent false
                    val info = list.layoutInfo
                    val item = info.visibleItemsInfo.firstOrNull { visible -> visible.key == row.id }
                        ?: return@onPreviewKeyEvent false
                    val down = it.key == Key.DirectionDown
                    if (!reader.moving && (down && !list.canScrollForward || !down && !list.canScrollBackward))
                        return@onPreviewKeyEvent false
                    reader.move(scope, list, info.viewportStartOffset - item.offset) { position ->
                        tvReadingStep(-position, item.size, info.viewportSize.height - info.afterContentPadding,
                            down, index == 0 && header != null)
                    }
                }
                .onFocusChanged {
                    if (!it.isFocused) reader.cancel()
                    if (it.isFocused && rememberPosition && !restoring && pending == null &&
                        request == nav.request && !nav.inRail)
                        nav.rememberRow(row.id, index, offer)
                }
            TvButton(row, itemModifier, custom = if (headerItem) header else null, inView = { buttonHeight ->
                val info = list.layoutInfo
                val item = info.visibleItemsInfo.firstOrNull { it.key == row.id }
                item != null && !reader.moving && !list.isScrollInProgress && active() && !restoring && pending == null &&
                    tvActionInView(item.offset + item.size - info.viewportStartOffset, buttonHeight,
                        info.viewportSize.height - info.afterContentPadding)
            })
            if (target) LaunchedEffect(row.id, request, window.isWindowFocused) {
                if (active() && pending == row.id) {
                    var accepted = requester.requestFocus(FocusDirection.Enter)
                    if (!accepted && restoring) {
                        withFrameNanos { }
                        if (!active() || pending != row.id) return@LaunchedEffect
                        accepted = requester.requestFocus(FocusDirection.Enter)
                    }
                    restoring = false
                    if (accepted) {
                        placed = true
                        if (rememberPosition) nav.rememberRow(row.id, index, offer)
                    }
                    pending = null
                }
            }
        }
    }
}

// TV Material's inner alpha Box drops the surface's minimum height. Align
// the whole Row in that Box, not just its children in the Row.
internal fun Modifier.tvButtonRow(box: BoxScope, iconOnly: Boolean): Modifier = with(box) {
    this@tvButtonRow.align(Alignment.Center).fillMaxWidth()
        .padding(horizontal = if (iconOnly) 4.dp else 16.dp, vertical = 10.dp)
}

// 72 dp -> 81 dp within the connection card's 82 dp control slot.
internal const val TV_CONTROL_FOCUS_SCALE = 1.125f

internal fun tvFocusColor(stop: Color?, focused: Boolean, idle: Color, focus: Color) =
    if (focused) focus else stop ?: idle

@Composable
internal fun TvButton(
    row: TvItem, modifier: Modifier = Modifier, icon: ImageVector? = null, iconOnly: Boolean = false,
    minimum: Dp = 54.dp, inView: ((Int) -> Boolean)? = null,
    allowHold: Boolean = true, controlRadius: Dp? = null, centered: Boolean = false,
    movingFocus: Boolean? = null,
    onRight: (() -> Unit)? = null,
    measureContent: ((Int) -> Unit)? = null,
    custom: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    var buttonHeight by remember { mutableIntStateOf(0) }
    val bounds = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    // Follow the requested tile while it is scrolling into view. Activation
    // still requires real focus, a settled grid and an on-screen target.
    val highlighted = movingFocus ?: focused
    val control = controlRadius != null
    // Animate the visible stops themselves, including when focus reverses
    // mid-flight. Never uncover a separate dark selected container.
    val stops = if (control) null else tvRise.map { stop ->
        val target = tvFocusColor(stop.takeIf { row.selected }, highlighted,
            colors.surfaceContainer, colors.inverseSurface)
        animateColorAsState(target, tween(200), label = "TV focus").value
    }
    val surface = stops?.first() ?: colors.primary
    val ink = readableForeground(surface, when {
        control || row.selected -> colors.onPrimary
        highlighted -> colors.inverseOnSurface
        else -> colors.onSurface
    })
    val current by rememberUpdatedState(row)
    val haptics = LocalHapticFeedback.current
    val interactive = !allowHold || LocalTvInteractive.current
    val gate = if (allowHold) LocalTvGate.current else null
    val entry = LocalTvEntry.current
    val window = LocalWindowInfo.current
    val timeout = LocalViewConfiguration.current.longPressTimeoutMillis
    val visible by rememberUpdatedState(inView)
    val interactions = remember { MutableInteractionSource() }
    // The simulator dispatches DOWN and UP in the same frame after ruling out
    // a swipe. Give an accepted tap a pulse without holding back the action.
    val pulse = if (LocalTvDebug.current?.enabled == true) remember(row.id) { Animatable(0f) } else null
    val feedback = if (pulse == null) Modifier else Modifier.graphicsLayer {
        scaleX = 1f - .025f * pulse.value
        scaleY = scaleX
    }
    val canHold = allowHold && (row.available || row.longClick != null)
    val press = remember(row.id, row.available, canHold, interactive, gate, movingFocus != null) { TvPress(interactions) }
    DisposableEffect(press) { onDispose { press.clear() } }
    LaunchedEffect(window.isWindowFocused) { if (!window.isWindowFocused) press.clear() }
    var inspect by remember(press) { mutableStateOf(false) }
    fun enabled() = interactive && movingFocus == null && gate?.accepts(entrance = entry?.value ?: 1f) != false
    fun activate() {
        if (enabled() && current.available) {
            haptics.step()
            current.click()
        }
    }
    fun hold() {
        if (!enabled() || !canHold) return
        haptics.step()
        current.longClick?.invoke() ?: run { inspect = true }
    }
    if (inspect) {
        val message = listOfNotNull(row.title, row.detail).joinToString("\n")
        TvConfirm(message, stringResource(android.R.string.ok)) { yes ->
            inspect = false
            if (yes) activate()
        }
    }
    fun ownsInput() = enabled() && focused && window.isWindowFocused
    fun shown() = visible?.invoke(buttonHeight) != false
    fun canAct() = ownsInput() && (current.available || canHold) && shown()
    fun reveal() {
        if (ownsInput() && (allowHold || current.available)) scope.launch { bounds.bringIntoView() }
    }
    // A floating reminder can cover an already focused row without resizing
    // the viewport. Recheck it just as we do when the title unfolds.
    val safeEnd by rememberUpdatedState(LocalTvEnd.current)
    // New measurements and a new grid request cancel the previous correction.
    if (focused && allowHold && movingFocus == null) LaunchedEffect(bounds) {
        snapshotFlow { buttonHeight to safeEnd }.drop(1).collectLatest { (height, _) ->
            withFrameNanos { }
            withFrameNanos { }
            if (focused && visible?.invoke(height) != true) bounds.bringIntoView()
        }
    }
    // Surface keeps native focus, press animation and accessibility clicks.
    // Own both halves of Enter so an interrupted press can be cancelled.
    TvSurface(onClick = ::activate, enabled = row.available && interactive, interactionSource = interactions,
        modifier = modifier.fillMaxWidth().heightIn(min = minimum).then(feedback)
            .focusProperties { canFocus = interactive }
            .bringIntoViewRequester(bounds)
            .onSizeChanged { buttonHeight = it.height }
            .onFocusChanged {
                focused = it.isFocused
                if (!focused) press.clear()
            }
            .onPreviewKeyEvent {
                val event = it.nativeKeyEvent
                when (event.keyCode) {
                    AndroidKey.KEYCODE_DPAD_RIGHT -> {
                        if (onRight == null) return@onPreviewKeyEvent false
                        if (event.action == AndroidKey.ACTION_DOWN && event.repeatCount == 0 &&
                            !event.isCanceled && ownsInput()) {
                            if (shown()) onRight() else reveal()
                        }
                        true
                    }
                    AndroidKey.KEYCODE_DPAD_CENTER, AndroidKey.KEYCODE_ENTER, AndroidKey.KEYCODE_NUMPAD_ENTER -> {
                        if (event.action == AndroidKey.ACTION_DOWN && event.repeatCount == 0) {
                            // A reveal never arms the matching UP, even if it finishes before release.
                            if (!shown()) {
                                press.clear()
                                if (!event.isCanceled) reveal()
                                return@onPreviewKeyEvent true
                            }
                            press.begin(event.downTime, canAct() && !event.isCanceled, event.keyCode, event.deviceId)
                            // Confirmation buttons deliberately consume holds
                            // without creating another dialog or authorizing.
                            press.hold(scope, timeout, { canHold && canAct() }, ::hold)
                        } else if (event.action == AndroidKey.ACTION_DOWN && event.isLongPress) {
                            // The touch simulator waits for the threshold before
                            // emitting DOWN followed by FLAG_LONG_PRESS.
                            if (press.release(event.downTime, canHold && !event.isCanceled && canAct(),
                                    event.keyCode, event.deviceId)) hold()
                        } else if (event.action == AndroidKey.ACTION_UP) {
                            val long = event.eventTime - event.downTime >= timeout
                            val allowed = !event.isCanceled && canAct() && (!long || canHold)
                            if (press.release(event.downTime, allowed, event.keyCode, event.deviceId)) {
                                if (!long && pulse != null && event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD)
                                    scope.launch {
                                        pulse.animateTo(1f, tween(55))
                                        pulse.animateTo(0f, tween(110))
                                    }
                                if (long) hold() else activate()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
            .semantics {
                selected = row.selected
                role = Role.Button
                if (canHold && interactive) onLongClick { hold(); true }
            }
            // Cancel a touch that began before the reminder covered this row.
            .pointerInput(press, allowHold, window.isWindowFocused, safeEnd) {
                // Unlike a remote, a finger doesn't have to move focus
                // before pressing Allow. Check both ends of that gesture.
                fun eligible() = enabled() && window.isWindowFocused && (current.available || canHold) &&
                    (allowHold || visible?.invoke(buttonHeight) != false)
                var accepted = false
                detectTapGestures(onPress = { position ->
                    accepted = eligible()
                    if (accepted) {
                        val down = PressInteraction.Press(position)
                        interactions.tryEmit(down)
                        var released = false
                        try { released = tryAwaitRelease() } finally {
                            interactions.tryEmit(if (released) PressInteraction.Release(down) else PressInteraction.Cancel(down))
                        }
                    }
                }, onLongPress = { if (accepted && eligible()) hold() }) {
                    if (accepted && eligible()) activate()
                }
            },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(controlRadius ?: 16.dp)),
        // TV Material otherwise flashes a small-corner outline while the
        // focused option is disabled for a write or a Root permission check.
        border = ClickableSurfaceDefaults.border(focusedDisabledBorder = Border.None),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = surface, contentColor = ink,
            focusedContainerColor = surface, focusedContentColor = ink,
            disabledContainerColor = surface, disabledContentColor = ink,
        ),
        // TV Material tweens Focus, Unfocus, Press and Release separately.
        // Reserve the largest shape in layout to avoid clipping edge tiles.
        scale = if (control) ClickableSurfaceDefaults.scale(scale = 1f,
            focusedScale = TV_CONTROL_FOCUS_SCALE, focusedDisabledScale = TV_CONTROL_FOCUS_SCALE,
            pressedScale = 1.04f)
        else ClickableSurfaceDefaults.scale(scale = if (movingFocus == true) 1f else tvRestScale(row.selected),
            focusedScale = if (movingFocus == false) tvRestScale(row.selected) else 1f,
            pressedScale = .98f, focusedDisabledScale = if (movingFocus == false) tvRestScale(row.selected) else 1f),
    ) {
        if (stops != null && stops.any { it != surface })
            Box(Modifier.matchParentSize().background(tvGradient(stops), RoundedCornerShape(16.dp)))
        if (controlRadius != null && highlighted)
            Box(Modifier.matchParentSize().border(3.dp, colors.onPrimary, RoundedCornerShape(controlRadius)))
        if (custom != null) {
            CompositionLocalProvider(LocalContentColor provides ink) {
                Box(Modifier.fillMaxWidth().padding(8.dp)) { custom() }
            }
            return@TvSurface
        }
        val foreground = androidx.tv.material3.LocalContentColor.current
        val measured = if (measureContent == null) Modifier else Modifier.onSizeChanged { measureContent(it.height) }
        Row(measured.tvButtonRow(this, iconOnly),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(12.dp)) {
            if (icon != null) Icon(icon, if (iconOnly) row.title else null,
                if (controlRadius != null) Modifier.size(36.dp) else Modifier, tint = foreground)
            if (!iconOnly) {
                val text = if (allowHold && !row.fullText) Modifier.animateContentSize(tween(160)) else Modifier
                Column(Modifier.weight(1f).then(text),
                    horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
                    Text(if (row.fullText) row.title else tvReadableTitle(row.title),
                        color = foreground, fontSize = 18.sp, lineHeight = 23.sp,
                        maxLines = if (row.fullText || focused) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                    row.detail?.let {
                        Text(it, color = foreground.copy(alpha = .82f), fontSize = 16.sp, lineHeight = 21.sp,
                            maxLines = if (row.fullText) Int.MAX_VALUE else if (focused) 6 else 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                val checked = row.selected && icon == null && !centered
                AnimatedVisibility(checked) { Icon(Icons.Rounded.Check, null, tint = foreground) }
                if (!allowHold && inView != null) {
                    // Keep the consent row height stable while reading back up.
                    Box(Modifier.size(24.dp)) {
                        if (row.locked) Icon(Icons.Rounded.Lock, null, tint = foreground)
                    }
                } else if (!checked && row.locked) Icon(Icons.Rounded.Lock, null, tint = foreground)
            }
        }
    }
}
