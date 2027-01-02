@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.yoshisumi.kakushi

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as SystemSettings
import androidx.activity.BackEventCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import java.util.Locale
import java.io.File
import kotlin.math.abs

@Composable
internal fun Home(
    state: Dashboard, toggle: (HomeControl) -> Unit, openFile: () -> Unit, openLink: (String) -> Unit,
    mode: (String) -> Unit,
) {
    val context = LocalContext.current
    var importing by rememberSaveable { mutableStateOf(false) }
    val widgets = if (state.running) selectedWidgets() else emptyList()
    val ready = state.phase != "checking"
    val panes = rememberTabPanes(if (state.running) 2 else 1, ready)
    TabBody(if (ready) panes.first else rememberLazyListState(),
        if (ready) panes.second else rememberLazyListState(), second = {
        if (widgets.isNotEmpty()) item(key = "widgets") {
            Box(Modifier.animateItem()) { HomeWidgets(widgets, state.overviewCache) }
        }
        item(key = "profile") {
            Column(Modifier.animateItem()) {
                Section(stringResource(R.string.profile))
                SettingRow(Icons.AutoMirrored.Rounded.List, state.profile ?: stringResource(R.string.import_profile),
                    when {
                        state.importing -> stringResource(R.string.importing)
                        state.profile != null -> stringResource(R.string.manage_profiles)
                        else -> stringResource(R.string.source)
                    },
                    enabled = !state.importing, last = !state.running, animateSummary = true,
                ) { context.startActivity(Intent(context, ProfilesActivity::class.java)) }
            }
        }
        if (state.running) item(key = "tools") {
            Box(Modifier.animateItem()) {
                SettingRow(Icons.Rounded.Build, stringResource(R.string.runtime_tools),
                    stringResource(R.string.runtime_summary), first = false) {
                    context.startActivity(Intent(context, ToolsActivity::class.java))
                }
            }
        }
    }) {
        item(key = "connection") {
            Connection(state) { control ->
                if (control.add) importing = true else toggle(control)
            }
        }
        if (state.running) item(key = "modes") {
            Box(Modifier.animateItem()) {
                val modes = listOf("rule", "global", "direct")
                Choices(listOf(stringResource(R.string.rule), stringResource(R.string.global),
                    stringResource(R.string.direct)), modes.indexOf(state.mode)) {
                    mode(modes[it])
                }
            }
        }
    }
    if (importing) ImportDialog(dismiss = { importing = false }, file = openFile, link = openLink)
}

@Composable
internal fun GroupsPage(state: Dashboard, manualOnly: Boolean, home: () -> Boolean, retry: () -> Unit, openGroup: (String) -> Unit) {
    val groups = state.groups
    val routes = remember(groups) { GroupRoutes(groups) }
    val filter = remember(groups, manualOnly) { GroupFilter(groups, manualOnly) }
    val haptics = LocalHapticFeedback.current
    // The last group consumer releases the snapshot. Measuring the saved
    // position against a single loading row would scroll it back to the top.
    val ready = state.running && state.groupsLoaded && groups.isNotEmpty()
    val layout = LocalPageLayout.current
    val columns = layout.groups
    val list = key(state.sessionId) {
        val position = rememberLazyListState()
        var previous by rememberSaveable { mutableIntStateOf(columns) }
        if (ready) SideEffect {
            if (columns != previous) {
                val row = groupRowAfterResize(position.firstVisibleItemIndex, previous, columns, filter.visible.size)
                position.requestScrollToItem(row, position.firstVisibleItemScrollOffset)
                previous = columns
            }
        }
        position
    }
    TabBody(if (ready) list else rememberLazyListState(), grid = columns > 1) {
        if (state.idle && !state.preparing) {
            item(key = "idle") {
                SettingRow(ImageVector.vectorResource(R.drawable.tab_home), stringResource(R.string.idle),
                    stringResource(R.string.tab_start_from_home), multilineSummary = true) {
                    if (home()) haptics.step()
                }
            }
        } else if (!ready) {
            inspectStatus(loading = !state.running || !state.groupsLoaded, failed = state.groupsFailed,
                empty = groups.isEmpty(), refreshEmpty = true, retry = retry)
        } else {
            val rows = nodeRowCount(filter.visible.size, columns)
            items(rows, key = { "group:${filter.visible[it * columns].title}" }) { row ->
                val equalHeight = columns > 1
                Row(Modifier.animateItem().fillMaxWidth()
                    .then(if (equalHeight) Modifier.height(IntrinsicSize.Min) else Modifier),
                    horizontalArrangement = Arrangement.spacedBy(layout.gap.dp)) {
                    repeat(columns) { column ->
                        val index = row * columns + column
                        val group = filter.visible.getOrNull(index)
                        if (group == null) Spacer(Modifier.weight(1f)) else key(group.title) {
                            Box(Modifier.weight(1f).fillMaxHeight(), propagateMinConstraints = true) {
                                GroupRow(group, routes, row == 0, index + columns >= filter.visible.size,
                                    state.running && state.groupsLoaded, openGroup)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupRow(
    group: Group, routes: GroupRoutes, first: Boolean, last: Boolean, enabled: Boolean, open: (String) -> Unit,
) {
    val summary = if (group.selectionMissing) stringResource(R.string.group_selection_missing) else routes.summary(group)
    val label = remember(group.title) { groupLabel(group.title) }
    SettingRow(null, label.text, summary, first = first, last = last, enabled = enabled,
        animateSummary = !group.selectionMissing, multilineSummary = group.selectionMissing, leading = {
            val emoji = label.emoji
            if (emoji == null) {
                Icon(ImageVector.vectorResource(R.drawable.network), null,
                    tint = if (LocalNothing.current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary)
            } else GroupEmoji(emoji)
        }) { open(group.title) }
}

@Composable
internal fun GroupEmoji(emoji: String) {
    Box(Modifier.sizeIn(minWidth = 24.dp, minHeight = 24.dp, maxWidth = 48.dp),
        contentAlignment = Alignment.Center) {
        Text(emoji, fontSize = 20.sp, lineHeight = 24.sp, maxLines = 1, softWrap = false)
    }
}

// Only the outgoing window retains a snapshot. A recreated Activity reads
// the already acknowledged dashboard even if the animation was interrupted.
internal class ServiceErrorExit {
    private var exiting by mutableStateOf<ServiceNotice?>(null)

    fun displayed(state: Dashboard) = exiting ?: state.notice

    fun commit(state: Dashboard, notice: ServiceNotice): Boolean {
        if (exiting != null || state.notice !== notice) return false
        exiting = notice
        state.dismiss(notice)
        return true
    }

    fun finished(notice: ServiceNotice) {
        if (exiting === notice) exiting = null
    }
}

@Composable
internal fun ServiceError(state: Dashboard) {
    if (!androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
            .isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
    val exit = remember(state) { ServiceErrorExit() }
    val notice = exit.displayed(state) ?: return
    key(notice) {
        val haptics = LocalHapticFeedback.current
        LaunchedEffect(notice) {
            if (state.notice === notice && notice.claimFeedback()) {
                haptics.performHapticFeedback(HapticFeedbackType.Reject)
            }
        }
        val motion = rememberDialogMotion { exit.finished(notice) }
        fun close() {
            if (exit.commit(state, notice)) motion.close()
        }
        KakushiAlertDialog(scrollBody = true, modifier = motion.modifier, onDismissRequest = ::close,
            text = {
                motion.BackPreview { exit.commit(state, notice) }
                Text(stringResource(notice.message))
            },
            confirmButton = { TextButton(onClick = ::close) { Text(stringResource(android.R.string.ok)) } })
    }
}

// LazyColumn items are not a ColumnScope. The default two-axis visibility
// transition there clips rows towards a corner instead of folding them up.
@Composable
internal fun VerticalOptions(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(visible, Modifier.clip(RoundedCornerShape(4.dp)),
        enter = expandVertically(tween(220), expandFrom = Alignment.Top),
        exit = shrinkVertically(tween(180), shrinkTowards = Alignment.Top),
    ) { content() }
}

// The size transition reports exactly the visible height to the list.
// Anchor at the bottom so the slide and relayout move together, not twice.
// An incoming or resumed Activity draws an existing bar in its final position.
@Composable
internal fun BottomBarMotion(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    if (!resumed) {
        if (visible) Box(modifier) { content() }
        return
    }
    AnimatedVisibility(visible, modifier.clip(RoundedCornerShape(8.dp)),
        enter = slideInVertically(tween(220)) { it } + expandVertically(tween(220), Alignment.Bottom),
        exit = slideOutVertically(tween(180)) { it } + shrinkVertically(tween(180), Alignment.Bottom),
    ) { content() }
}

@Composable
internal fun pageInsets() = WindowInsets.safeDrawing.union(WindowInsets.waterfall).union(
    WindowInsets.systemGestures.union(WindowInsets.mandatorySystemGestures)
        .union(WindowInsets.navigationBarsIgnoringVisibility).union(WindowInsets.tappableElement)
        .only(WindowInsetsSides.Bottom)
)

// Register before composing any editors or search handlers: AndroidX gives
// the last enabled handler priority. The opaque Activity stays full screen;
// only its page layer follows the gesture, never the reminder or its insets.
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PageHost(activity: KakushiActivity, content: @Composable () -> Unit) {
    val overlay = activity.restartOverlay
    val lifecycle by activity.lifecycle.currentStateAsState()
    val resumed = lifecycle == Lifecycle.State.RESUMED
    val root = remember(activity) { activity.isTaskRoot }
    val home = activity as? HomeActivity
    val toHome = home?.tabs?.canGoBack == true
    val imeVisible = WindowInsets.isImeVisible
    // A committed tab gesture stays in this window. Ordinary tab taps are
    // locked until end() releases the gesture, including during this callback.
    if (home != null) {
        if (toHome) PageBack { home.tabs.select(MainTab.Home) }
        else if (!root) PageBack(home::finish)
    }
    val preview = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(overlay, lifecycleOwner = activity) {
        onPauseOrDispose {
            if (!activity.isFinishing && (overlay.swiping || preview.value != 0f)) {
                overlay.cancel()
                scope.launch { preview.snapTo(0f) }
            }
        }
    }
    val intercept = resumed && (toHome || !root) &&
        overlay.handlesBack(activity.state.showRestart, imeVisible, toHome)
    PredictiveBackHandler(enabled = intercept) { events ->
        val token = overlay.begin(activity.state.showRestart)
        var completed = false
        try {
            val motion = currentCoroutineContext()[MotionDurationScale]?.scaleFactor != 0f
            preview.stop()
            val start = preview.value
            events.collect { event ->
                if (motion && overlay.owns(token)) {
                    val edge = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                    preview.snapTo(start + (edge - start) * event.progress.coerceIn(0f, 1f))
                }
            }
            completed = true
        } finally {
            val commit = completed && !activity.isFinishing && activity.lifecycle.currentState == Lifecycle.State.RESUMED
            if (overlay.end(token, commit) && !activity.isFinishing && preview.value != 0f) {
                // Cancellation also cancels the collector's coroutine. Rewind
                // in the host scope, including when the page declined to leave.
                if (commit && toHome) preview.snapTo(0f)
                else scope.launch { if (!overlay.swiping) preview.animateTo(0f, tween(180)) }
            }
        }
    }
    val moving by remember { derivedStateOf { preview.value != 0f } }
    val host = Modifier.fillMaxSize()
    val backdrop = if (moving) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest) else Modifier
    val page = if (!moving) host else host.graphicsLayer {
        val progress = preview.value
        scaleX = 1f - .10f * abs(progress)
        scaleY = scaleX
        translationX = progress * minOf(28.dp.toPx(), size.width * .04f)
        shape = RoundedCornerShape(28.dp * abs(progress))
        clip = true
    }
    val reminder: @Composable () -> Unit = {
        Box(Modifier.pageWidth(LocalNothing.current).onSizeChanged { overlay.heightPx = it.height }) {
            // Keep the outgoing frame until the opaque successor is ready.
            if (!LocalPageLayout.current.restartInHeader &&
                (resumed || lifecycle == Lifecycle.State.STARTED && overlay.heightPx > 0)) RestartBar(activity)
        }
    }
    // The fixed tab bar ends the home lists. On secondary pages only the
    // controls stop above the gesture handle; the scroll layer continues.
    val edges = pageEdges(fixedBottom = home != null)
    val surface = MaterialTheme.colorScheme.surface
    val bottom = if (home == null || imeVisible || activity.state.showRestart || overlay.onScreen)
        surface else NavigationBarDefaults.containerColor
    BoxWithConstraints(host.background(bottom).windowInsetsPadding(edges.viewport.only(WindowInsetsSides.Bottom))
        .background(surface).windowInsetsPadding(edges.viewport)) {
        val scale = LocalDensity.current.fontScale
        val end = edges.end.asPaddingValues().calculateBottomPadding()
        val layout = remember(maxWidth, maxHeight, scale, end) {
            PageLayout(maxWidth.value, maxHeight.value, scale, end.value)
        }
        CompositionLocalProvider(LocalPageLayout provides layout, LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            if (home != null) {
                Column(host, horizontalAlignment = Alignment.CenterHorizontally) {
                    home.MainHeader()
                    Box(Modifier.fillMaxWidth().weight(1f).then(backdrop)) {
                        Box(page) { EnteringPage(home.tabs.current, content) }
                    }
                    if (!imeVisible) Box(Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                        .background(NavigationBarDefaults.containerColor),
                        contentAlignment = Alignment.Center) {
                        MainTabs(home.tabs.current, home::switchTab)
                    }
                    reminder()
                }
            } else {
                Box(host.then(backdrop)) {
                    Box(page.scrollEdge(end, surface)) { EnteringPage(activity, content) }
                    Box(Modifier.matchParentSize().padding(bottom = end),
                        contentAlignment = Alignment.BottomCenter) { reminder() }
                }
            }
        }
    }
}

@Composable
internal fun PageBack(back: () -> Unit) {
    val overlay = (LocalActivity.current as? KakushiActivity)?.restartOverlay ?: return
    val current by rememberUpdatedState(back)
    DisposableEffect(overlay) {
        val handler = { current() }
        overlay.back = handler
        onDispose { if (overlay.back === handler) overlay.back = null }
    }
}

// Tab pages already end above both bars. Other pages leave the viewport
// full height so rows can scroll under the floating reminder.
private val KakushiActivity.floatingReminder get() = restartOverlay.takeIf { this !is HomeActivity }

@Composable
internal fun pageContentPadding(): PagePadding {
    val overlay = (LocalActivity.current as? KakushiActivity)?.floatingReminder
    val density = LocalDensity.current
    val end = LocalPageLayout.current.scrollEnd.dp
    return remember(overlay, density, end) { PagePadding(density, end, overlay) }
}

@Composable
internal fun Page(
    title: String, modifier: Modifier = Modifier, list: LazyListState = rememberLazyListState(),
    back: (() -> Unit)? = null, actions: (@Composable () -> Unit)? = null,
    expanded: Boolean = false,
    bottom: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val scroll = remember(list) {
        { if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE else list.firstVisibleItemScrollOffset }
    }
    PageFrame(title, back, actions, scroll, expanded) { large, handoff ->
        val padding = pageContentPadding()
        LazyColumn(modifier.fillMaxSize(), state = list,
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(groupedRowGap()),
        ) {
            if (large) item(contentType = "largeTitle") { LargeTitle(title, handoff, scroll) }
            content()
        }
        if (bottom != null) {
            DisposableEffect(padding) { onDispose { padding.footerPx = 0 } }
            // An empty slot must not shorten the scrolling viewport. Place a
            // real footer inside the body, above navigation and any reminder.
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().layout { measurable, constraints ->
                val reserve = padding.reservedPx
                val limit = footerViewport(constraints.maxHeight, reserve, 48.dp.roundToPx())
                val child = measurable.measure(constraints.copy(minHeight = 0, maxHeight = limit))
                layout(child.width, if (child.height > 0) child.height + reserve else 0) {
                    child.placeRelative(0, 0)
                }
            }.onSizeChanged { padding.footerPx = it.height }.clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState()), contentAlignment = Alignment.BottomCenter) { bottom() }
        }
    }
}

// Keep both layers on the same fade interval, finishing before the headline scrolls out.
private fun compactTitleAlpha(scroll: Int, handoff: Float): Float =
    ((scroll / handoff - .2f) / .8f).coerceIn(0f, 1f)

@Composable
internal fun PageFrame(
    title: String, back: (() -> Unit)?, actions: (@Composable () -> Unit)?, scroll: () -> Int,
    expanded: Boolean = false,
    content: @Composable BoxScope.(Boolean, Float) -> Unit,
) {
    if (back != null) PageBack(back)
    val nothing = LocalNothing.current
    val large = nothing && back != null
    val handoff = with(LocalDensity.current) { MaterialTheme.typography.headlineLarge.fontSize.toPx() }
    val surface = MaterialTheme.colorScheme.surface
    // Keep text legible across a light/dark switch. Interpolate only between
    // surfaces that share the same foreground polarity (e.g. Monet on/off).
    val background = key(surface.luminance() < .5f) {
        animateColorAsState(surface, tween(180), label = "Page background")
    }
    Surface(Modifier.fillMaxSize().drawBehind { drawRect(background.value) },
        color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onSurface) {
        Box(contentAlignment = Alignment.TopCenter) {
            val activity = LocalActivity.current
            Column(Modifier.pageWidth(nothing, expanded).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (back != null) Action(stringResource(R.string.back), Icons.AutoMirrored.Rounded.ArrowBack, back)
                    Text(title, Modifier.weight(1f).padding(start = 8.dp).graphicsLayer {
                        alpha = if (large) compactTitleAlpha(scroll(), handoff) else 1f
                    }, style = if (back != null) MaterialTheme.typography.titleLarge
                        else MaterialTheme.typography.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    HeaderRestart()
                    actions?.invoke()
                }
                Box(Modifier.weight(1f)) { content(large, handoff) }
            }
            if (activity is SettingsActivity || activity is NetworkActivity || activity is AccessActivity ||
                activity is AutomationActivity || activity is WifiPolicyActivity ||
                activity is OverrideActivity || activity is ResourcesActivity ||
                activity is ProfileEffectsActivity) {
                ServiceError(activity.state)
            }
        }
    }
}

@Composable
internal fun LargeTitle(title: String, handoff: Float, scroll: () -> Int) {
    Text(title, Modifier.padding(start = 8.dp, bottom = 20.dp).graphicsLayer {
        alpha = 1f - compactTitleAlpha(scroll(), handoff)
    }, style = MaterialTheme.typography.headlineLarge)
}

@Composable
internal fun Action(label: String, icon: ImageVector, click: () -> Unit) = Action(label, icon, true, click)

@Composable
internal fun Action(label: String, icon: ImageVector, enabled: Boolean, click: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconButton(click, enabled = enabled) { Icon(icon, label) }
    }
}

internal class HeaderAction(val label: Int, val icon: ImageVector, val enabled: Boolean, val click: () -> Unit)

@Composable
internal fun HeaderActions(vararg actions: HeaderAction) {
    if (!LocalPageLayout.current.overflowActions(actions.size)) {
        for (action in actions) Action(stringResource(action.label), action.icon, action.enabled, action.click)
        return
    }
    var open by remember { mutableStateOf(false) }
    Box {
        Action(stringResource(R.string.more_actions), Icons.Rounded.MoreVert) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (action in actions) DropdownMenuItem(
                modifier = Modifier.roundedInput(),
                text = { Text(stringResource(action.label)) },
                leadingIcon = { Icon(action.icon, null) },
                enabled = action.enabled,
                onClick = { open = false; action.click() },
            )
        }
    }
}

@Composable
internal fun Section(text: String) = SectionNote(text, Modifier.semantics { heading() })

// Counts, empty states and progress use the section style, but aren't
// destinations for accessibility "next heading" navigation.
@Composable
internal fun SectionNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 8.dp, top = 20.dp, bottom = if (LocalNothing.current) 14.dp else 8.dp),
        style = MaterialTheme.typography.labelLarge,
        color = if (LocalNothing.current) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
}

@Composable
internal fun Dashboard.renderedControl(): HomeControl {
    if (!idle || profile == null) return homeControl
    val version by ProfileStore.changes.collectAsStateWithLifecycle()
    return homeControlAt(version)
}

@Composable
private fun Connection(state: Dashboard, toggle: (HomeControl) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val nothing = LocalNothing.current
    val colors = MaterialTheme.colorScheme
    val connected = state.running
    val control = state.renderedControl()
    val background by animateColorAsState(if (connected) colors.primaryContainer else colors.surfaceContainer,
        label = "Connection surface")
    val card = remember(colors, background, connected) { colors.connectionColors(background, connected) }
    val radius by animateDpAsState(if (connected) 20.dp else 36.dp)
    val label = when (state.phase) {
        "starting" -> R.string.starting
        "running" -> if (control.resume) R.string.net_paused else R.string.running
        "stopping" -> R.string.stopping
        "idle" -> R.string.idle
        else -> R.string.checking
    }
    ConnectionCard(background, card) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                AnimatedContent(label, label = "Connection status") {
                    Text(stringResource(it), style = MaterialTheme.typography.headlineMedium)
                }
            }
            val buttonColor by animateColorAsState(if (nothing && connected) Color(0xFFBB201F) else colors.primary)
            val description = stringResource(control.description)
            Box(contentAlignment = Alignment.Center) {
                if (state.phase == "starting" || state.phase == "stopping") {
                    CircularProgressIndicator(Modifier.size(82.dp), color = card.primary, strokeWidth = 2.dp)
                }
                val shape = RoundedCornerShape(radius)
                val outline = if (buttonColor.hasGraphicContrast(background)) Modifier else
                    Modifier.border(1.dp, card.onSurface, shape)
                // Cancel any held press when automation pauses or resumes,
                // rather than invoking the new action on finger-up.
                key(control) {
                    FilledIconButton(onClick = {
                        if (state.canPress(control)) {
                            if (control.add) haptics.step() else haptics.toggle(!control.stop)
                            toggle(control)
                        }
                    }, enabled = state.canPress(control),
                        modifier = Modifier.size(72.dp).then(outline).semantics { contentDescription = description },
                        shape = shape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = buttonColor,
                            contentColor = readableForeground(buttonColor, colors.onPrimary),
                            disabledContainerColor = background, disabledContentColor = card.onSurfaceVariant),
                    ) {
                        Crossfade(control.description, label = "Connection action") {
                            if (it == R.string.wifi_resume) PauseIcon()
                            else Icon(when (it) {
                                R.string.stop -> Icons.Rounded.Close
                                R.string.import_profile -> Icons.Rounded.Add
                                else -> Icons.Rounded.PlayArrow
                            }, null, Modifier.size(36.dp))
                        }
                    }
                }
            }
        }
        ConnectionSpeed(state)
        LiveTraffic(state)
    }
}

@Composable
private fun PauseIcon() {
    Row(Modifier.size(36.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        repeat(2) { Spacer(Modifier.size(6.dp, 21.dp).background(LocalContentColor.current, RoundedCornerShape(2.dp))) }
    }
}

@Composable
internal fun ConnectionCard(background: Color, card: ColorScheme, gradient: androidx.compose.ui.graphics.Brush? = null,
    content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = card) {
        CompositionLocalProvider(LocalContentColor provides card.onSurface) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(if (LocalNothing.current) 20.dp else 32.dp))
                .then(if (gradient != null) Modifier.background(gradient) else Modifier.background(background))
                .padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                content()
            }
        }
    }
}

// Isolate the once-per-second counter reads from the connection controls.
@Composable
internal fun ConnectionSpeed(state: Dashboard) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.titleLarge
    // Reserve room for rounding just below 1 GiB/s, independent of live counters.
    val rateWidth = remember(measurer, style) {
        measurer.measure("1024.0 MiB/s", style, softWrap = false).size.width
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val upload = stringResource(R.string.upload)
        val download = stringResource(R.string.download)
        val gap = 8.dp
        val density = LocalDensity.current
        val available = constraints.maxWidth
        if (available >= rateWidth * 2 + with(density) { gap.roundToPx() }) {
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                Speed(upload, state.up, state.upTotal, Modifier.weight(1f), style)
                Speed(download, state.down, state.downTotal, Modifier.weight(1f), style)
            }
        } else {
            val singleStyle = if (available >= rateWidth || available == 0) style else with(density) {
                style.copy(fontSize = (style.fontSize.toPx() * available / rateWidth * .97f).toSp())
            }
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Speed(upload, state.up, state.upTotal, Modifier.fillMaxWidth(), singleStyle)
                Speed(download, state.down, state.downTotal, Modifier.fillMaxWidth(), singleStyle)
            }
        }
    }
}

internal fun speedText(bytes: Long) = "${byteCount(bytes)}/s"

private fun byteCount(bytes: Long): String = when {
        bytes >= 1073741824 -> String.format(Locale.ROOT, "%.1f GiB", bytes / 1073741824.0)
        bytes >= 1048576 -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes B"
    }

@Composable
private fun Speed(title: String, bytes: Long, total: Long, modifier: Modifier, rateStyle: TextStyle) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(speedText(bytes), style = rateStyle)
        VerticalOptions(total > 0) {
            Text(byteCount(total), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun Choices(labels: List<String>, current: Int, enabled: Boolean = true, reselect: Boolean = false,
                     select: (Int) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().padding(top = 10.dp).height(IntrinsicSize.Min).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { index, label ->
            ChoiceButton(label, index == current, enabled) {
                if (reselect || index != current) {
                    haptics.step()
                    select(index)
                }
            }
        }
    }
}

@Composable
private fun RowScope.ChoiceButton(label: String, selected: Boolean, enabled: Boolean, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val progress by animateFloatAsState(if (selected) 1f else 0f, tween(180), label = "Choice")
    val surface = lerp(colors.surfaceContainer, colors.primary, progress)
    Surface(selected, onClick = click, modifier = Modifier.weight(1f).fillMaxHeight(), enabled = enabled,
        shape = RoundedCornerShape((12f + 12f * progress).dp),
        color = surface,
        contentColor = readableForeground(surface, lerp(colors.onSurface, colors.onPrimary, progress)),
    ) {
        Box(Modifier.heightIn(min = 48.dp).padding(6.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun Settings(options: Appearance, state: Dashboard, back: () -> Unit) {
    val title = stringResource(R.string.settings)
    val scroll = rememberScrollState()
    val layout = LocalPageLayout.current
    val gap = Arrangement.spacedBy(groupedRowGap())
    // This menu has a fixed, small number of rows. Keep them composed so a
    // fling never subcomposes a switch, icon or permission launcher mid-frame.
    PageFrame(title, back, null, { scroll.value }, expanded = layout.split) { large, handoff ->
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(pageContentPadding()), verticalArrangement = gap) {
            if (large) LargeTitle(title, handoff) { scroll.value }
            // Reposition the same three subtrees instead of destroying and
            // recreating open dialogs, pickers and permission launchers.
            Layout(modifier = Modifier.fillMaxWidth(), content = {
                Column(verticalArrangement = gap) { AppearanceSettings(options) }
                Column(verticalArrangement = gap) { ServiceSettings(state) }
                Column(verticalArrangement = gap) { AboutSettings() }
            }) { children, constraints ->
                val width = constraints.maxWidth
                val between = if (layout.split) layout.gap.dp.roundToPx() else 0
                val left = if (layout.split) (width - between) / 2 else width
                val right = if (layout.split) width - left - between else width
                val space = gap.spacing.roundToPx()
                val first = children[0].measure(constraints.copy(minWidth = left, maxWidth = left))
                val service = children[1].measure(constraints.copy(minWidth = right, maxWidth = right))
                val about = children[2].measure(constraints.copy(minWidth = left, maxWidth = left))
                val aboutY = first.height + space + if (layout.split) 0 else service.height + space
                val height = maxOf(aboutY + about.height, service.height)
                layout(width, height) {
                    first.placeRelative(0, 0)
                    if (layout.split) service.placeRelative(left + between, 0)
                    else service.placeRelative(0, first.height + space)
                    about.placeRelative(0, aboutY)
                }
            }
        }
    }
}

@Composable
private fun AppearanceSettings(options: Appearance) {
    Section(stringResource(R.string.appearance))
    Choices(listOf(stringResource(R.string.system), stringResource(R.string.light),
        stringResource(R.string.dark)), options.theme, select = options::changeTheme)
    Spacer(Modifier.height(12.dp))
    LanguageRow(last = false)
    InterfaceModeRow(options, first = false, last = false)
    HomeWidgetsRow(first = false, last = !options.supportsDynamic && !options.eligible)
    if (options.supportsDynamic) {
        SettingRow(ImageVector.vectorResource(R.drawable.palette), stringResource(R.string.dynamic_color),
            first = false, last = false,
            checked = options.dynamic, onClick = options::changeDynamic)
        LauncherIconRow(last = !options.eligible)
    }
    if (options.eligible) {
        SettingRow(Icons.Rounded.Face, stringResource(R.string.nothing),
            stringResource(R.string.nothing_summary), first = false,
            checked = options.nothing, onClick = options::changeNothing)
    }
}

@Composable
private fun ServiceSettings(state: Dashboard) {
    val context = LocalContext.current
    Section(stringResource(R.string.proxy_settings))
    SettingRow(ImageVector.vectorResource(R.drawable.network), stringResource(R.string.nav_network), last = false) {
        context.startActivity(Intent(context, NetworkActivity::class.java))
    }
    SettingRow(Icons.Rounded.Edit, stringResource(R.string.nav_overrides), rememberSelectedKernel()?.displayName,
        first = false, last = false, animateSummary = true) {
        context.startActivity(Intent(context, OverrideActivity::class.java))
    }
    SettingRow(Icons.Rounded.LocationOn, stringResource(R.string.nav_resources), first = false, last = false) {
        context.startActivity(Intent(context, ResourcesActivity::class.java))
    }
    SettingRow(Icons.Rounded.DateRange, stringResource(R.string.nav_automation), first = false, last = false) {
        context.startActivity(Intent(context, AutomationActivity::class.java))
    }
    UsageSettingsRow(state)
    SettingRow(Icons.Rounded.Lock, stringResource(R.string.nav_backup), first = false) {
        context.startActivity(Intent(context, BackupActivity::class.java))
    }
    Section(stringResource(R.string.notifications))
    TrafficNotificationRow(state)
    SettingRow(Icons.Rounded.Notifications, stringResource(R.string.notifications),
        stringResource(R.string.manage_notifications), first = false) {
        try {
            val settings = if (Build.VERSION.SDK_INT >= 26)
                Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(SystemSettings.EXTRA_APP_PACKAGE, context.packageName)
            else Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null))
            context.startActivity(settings)
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(context, R.string.no_settings, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun AboutSettings() {
    Section(stringResource(R.string.about))
    SettingRow(Icons.Rounded.Info, "Kakushi", BuildConfig.VERSION_NAME, last = false)
    Kernel.entries.forEach { kernel ->
        SettingRow(Icons.Rounded.Build, kernel.displayName, kernel.displayVersion, first = false, last = false)
    }
    OpenSourceRow()
}

@Composable
private fun TrafficNotificationRow(state: Dashboard) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showTraffic by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    val traffic = remember(context) { lazy { File(context.noBackupFilesDir, "traffic-notification") } }
    LaunchedEffect(traffic) {
        // A permission result may have queued a write just before recreation.
        showTraffic = routingWrites.read { traffic.value.isFile }.await()
    }
    fun persist(enable: Boolean) {
        saving = true
        scope.launch {
            try {
                showTraffic = routingWrites.submit {
                    val file = traffic.value
                    if (enable) file.createNewFile() else file.delete()
                    file.isFile.also { check(it == enable) }
                }.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                android.widget.Toast.makeText(context, R.string.net_io_error, android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                saving = false
            }
        }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) persist(true) else saving = false
    }
    SettingRow(Icons.Rounded.Info, stringResource(R.string.show_speed), last = false,
        enabled = state.canEditSettings && showTraffic != null && !saving, checked = showTraffic == true) {
        val enable = showTraffic == false
        if (enable && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            saving = true
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else persist(enable)
    }
}

