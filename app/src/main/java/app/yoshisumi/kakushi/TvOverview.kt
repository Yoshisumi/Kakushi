package app.yoshisumi.kakushi

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope

// Slots are navigation bookmarks, not commands. A changed connection must
// cancel a held press but keep the cursor on the new connection control.
internal enum class TvSlot { Control, Rule, Global, Direct, Profile, Groups, Pair, Settings }

internal class TvOverviewLayout(width: Float, fontScale: Float, val running: Boolean) {
    val split = width >= 624f * fontScale.coerceAtLeast(1f)
    val slots = TvSlot.entries.filter { running || it !in TvSlot.Rule..TvSlot.Direct }
    val ids = slots.map { it.name }

    fun focused(nav: TvNavigation, slot: TvSlot, checking: Boolean) {
        nav.outsideHome = false
        // A temporarily missing mode falls back to Control. Preserve that
        // bookmark, but always follow a move to another button (and back).
        if (checking && slot == TvSlot.Control && nav.homeTarget(ids) == 0) return
        nav.rememberRow(slot.name, slots.indexOf(slot))
    }

    fun neighbor(from: TvSlot, key: Key): TvSlot? = when (key) {
        Key.DirectionUp -> when (from) {
            TvSlot.Control -> null
            TvSlot.Profile -> if (split) null else if (running) TvSlot.Rule else TvSlot.Control
            TvSlot.Groups -> TvSlot.Profile
            TvSlot.Pair -> TvSlot.Groups
            TvSlot.Settings -> TvSlot.Pair
            else -> TvSlot.Control
        }
        Key.DirectionDown -> when (from) {
            TvSlot.Control -> if (running) TvSlot.Rule else if (split) null else TvSlot.Profile
            TvSlot.Profile -> TvSlot.Groups
            TvSlot.Groups -> TvSlot.Pair
            TvSlot.Pair -> TvSlot.Settings
            TvSlot.Settings -> null
            else -> if (split) null else TvSlot.Profile
        }
        Key.DirectionLeft -> when (from) {
            TvSlot.Direct -> TvSlot.Global
            TvSlot.Global -> TvSlot.Rule
            TvSlot.Profile, TvSlot.Groups, TvSlot.Pair, TvSlot.Settings -> if (!split) null
                else if (running && from >= TvSlot.Pair) TvSlot.Direct else TvSlot.Control
            else -> null
        }
        Key.DirectionRight -> when (from) {
            TvSlot.Rule -> TvSlot.Global
            TvSlot.Global -> TvSlot.Direct
            TvSlot.Control -> if (split) TvSlot.Profile else null
            TvSlot.Direct -> if (split) TvSlot.Pair else null
            else -> null
        }
        else -> null
    }
}

private class TvPane {
    var frame: LayoutCoordinates? = null
    var card: LayoutCoordinates? = null
    private val buttons = mutableMapOf<TvSlot, LayoutCoordinates>()
    val reader = TvReader()

    fun track(slot: TvSlot, coords: LayoutCoordinates) { buttons[slot] = coords }

    fun read(scope: CoroutineScope, scroll: ScrollState, tail: Int, down: Boolean): Boolean {
        val pane = frame?.takeIf { it.isAttached } ?: return false
        val body = card?.takeIf { it.isAttached } ?: return false
        val top = (body.positionInWindow().y - pane.positionInWindow().y).roundToInt()
        return reader.move(scope, scroll, -top) { position ->
            tvReadingStep(-position, body.size.height, pane.size.height - tail, down)
        }
    }

    fun shown(slot: TvSlot, height: Int, tail: Int): Boolean {
        val pane = frame?.takeIf { it.isAttached } ?: return false
        val button = buttons[slot]?.takeIf { it.isAttached } ?: return false
        val top = (button.positionInWindow().y - pane.positionInWindow().y).roundToInt()
        return tvActionInView(top + height, height, pane.size.height - tail)
    }
}

@Composable
internal fun HomeActivity.TvOverview(
    nav: TvNavigation, layout: TvLayout, toggle: (HomeControl) -> Unit,
) {
    val density = LocalDensity.current
    val spec = remember(layout, state.running) {
        TvOverviewLayout(layout.content, density.fontScale, state.running)
    }
    val targets = remember { TvSlot.entries.associateWith { FocusRequester() } }
    val first = remember { TvPane() }
    val second = remember { TvPane() }
    val scroll = rememberScrollState()
    val sideScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val tail = LocalTvEnd.current
    val end = with(density) { tail.roundToPx() }
    val restart = LocalTvRestart.current
    val request = nav.request
    val menu = nav.inRail
    val checking = state.phase == "checking"
    LaunchedEffect(spec, request) {
        if (nav.inRail || nav.outsideHome) return@LaunchedEffect
        val index = nav.homeTarget(spec.ids)
        if (index >= 0 && !nav.inRail && request == nav.request)
            targets.getValue(spec.slots[index]).requestFocus()
    }
    fun pane(slot: TvSlot) = if (spec.split && slot >= TvSlot.Profile) second else first
    fun shown(slot: TvSlot): (Int) -> Boolean = { height ->
        val pane = pane(slot)
        val state = if (pane === first) scroll else sideScroll
        !state.isScrollInProgress && !pane.reader.moving && pane.shown(slot, height, end)
    }
    fun focus(slot: TvSlot) = Modifier.focusRequester(targets.getValue(slot))
        .onGloballyPositioned { pane(slot).track(slot, it) }
        .onFocusChanged {
            if (slot == TvSlot.Control && !it.isFocused) first.reader.cancel()
            if (it.isFocused && !menu && !nav.inRail && request == nav.request) {
                spec.focused(nav, slot, checking)
            }
        }
        .onPreviewKeyEvent {
            val key = it.key
            if (key != Key.DirectionLeft && key != Key.DirectionRight &&
                key != Key.DirectionDown && key != Key.DirectionUp) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyDown && !nav.inRail) {
                if (slot == TvSlot.Control && (key == Key.DirectionUp || key == Key.DirectionDown)) {
                    if (first.read(scope, scroll, end, key == Key.DirectionDown)) {
                        return@onPreviewKeyEvent true
                    }
                }
                val target = spec.neighbor(slot, key)
                when {
                    target != null -> targets.getValue(target).requestFocus()
                    key == Key.DirectionDown -> restart?.requestFocus()
                }
            }
            true
        }

    val primary: @Composable () -> Unit = {
        Box(Modifier.fillMaxWidth().onGloballyPositioned { first.card = it }) {
            TvConnection(nav, focus(TvSlot.Control), shown(TvSlot.Control), toggle)
        }
        if (spec.running) {
            val session = state.sessionId
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((slot, mode, label) in listOf(Triple(TvSlot.Rule, "rule", R.string.rule),
                    Triple(TvSlot.Global, "global", R.string.global), Triple(TvSlot.Direct, "direct", R.string.direct))) {
                    TvButton(TvItem("$mode:$session", stringResource(label), selected = state.mode == mode,
                        longClick = { nav.open(TvSection.Groups) }) {
                        if (state.running && state.sessionId == session && state.mode != mode) proxy.setMode(mode)
                    }, Modifier.weight(1f).then(focus(slot)), inView = shown(slot), centered = true)
                }
            }
        }
    }
    val links: @Composable () -> Unit = {
        TvButton(TvItem("profile", stringResource(R.string.profile), state.profile ?: stringResource(R.string.tv_setup),
            longClick = { nav.open(TvSection.Pair) }) { nav.open(TvSection.Profiles) },
            focus(TvSlot.Profile), Icons.AutoMirrored.Rounded.List, minimum = 66.dp, inView = shown(TvSlot.Profile))
        TvButton(TvItem("groups", stringResource(R.string.groups),
            if (state.running) null else stringResource(R.string.tab_start_from_home)) { nav.open(TvSection.Groups) },
            focus(TvSlot.Groups), ImageVector.vectorResource(R.drawable.tab_groups),
            minimum = 66.dp, inView = shown(TvSlot.Groups))
        TvButton(TvItem("pair", stringResource(R.string.paired_devices)) { nav.open(TvSection.Pair) },
            focus(TvSlot.Pair), ImageVector.vectorResource(R.drawable.tab_devices),
            minimum = 66.dp, inView = shown(TvSlot.Pair))
        TvButton(TvItem("settings", stringResource(R.string.settings)) { nav.settingsDirectory() },
            focus(TvSlot.Settings), Icons.Rounded.Settings, minimum = 66.dp, inView = shown(TvSlot.Settings))
    }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(if (spec.split) 1.13f else 1f).fillMaxHeight()
            .onGloballyPositioned { first.frame = it }.verticalScroll(scroll).padding(bottom = tail),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            primary()
            if (!spec.split) links()
        }
        if (spec.split) Column(Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { second.frame = it }
            .verticalScroll(sideScroll).padding(bottom = tail),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { links() }
    }
}

@Composable
private fun HomeActivity.TvConnection(
    nav: TvNavigation, modifier: Modifier, shown: (Int) -> Boolean, toggle: (HomeControl) -> Unit,
) {
    val control = state.renderedControl()
    val setup = if (control.add) tvSetupTarget() else null
    val running = state.running
    val stop = control.stop
    val available = if (stop && running) state.canStopTv(control) else state.canPress(control) && (!control.add || setup != null)
    val canDisconnect = state.canStopTv(control) || (stop && state.canPress(control))
    val status = when (control.phase) {
        "starting" -> R.string.starting
        "running" -> if (control.resume) R.string.net_paused else R.string.running
        "stopping" -> R.string.stopping
        "idle" -> R.string.idle
        else -> R.string.checking
    }
    val action = when {
        setup == TvSection.Pair -> R.string.pair_devices
        setup == TvSection.Profiles -> R.string.p_select
        control.add -> R.string.checking
        else -> control.description
    }
    val colors = MaterialTheme.colorScheme
    val strength by animateFloatAsState(if (running) 1f else 0f, label = "TV connected")
    val stops = tvRise.map { lerp(colors.surfaceContainer, it, strength) }
    val ink = readableForeground(stops.first(), if (running) colors.onPrimary else colors.onSurface)
    val card = colors.copy(onSurface = ink, onSurfaceVariant = ink)
    val radius by animateDpAsState(if (running) 20.dp else 36.dp)
    var confirmStop by remember(control) { mutableStateOf(false) }
    fun disconnect() {
        if (state.canPress(control) && control.stop) toggle(control)
        else if (state.canStopTv(control)) {
            if (runCatching { stopConnection(control.session) }.getOrNull() == null) state.error = R.string.no_service
        }
    }
    ConnectionCard(stops.first(), card, gradient = tvGradient(stops)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(status, Modifier.weight(1f), label = "TV connection status") {
                Text(stringResource(it), style = MaterialTheme.typography.headlineMedium)
            }
            Box(Modifier.size(82.dp), contentAlignment = Alignment.Center) {
                if (control.phase == "starting" || control.phase == "stopping")
                    CircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 2.dp)
                val icon = when (action) {
                    R.string.wifi_resume -> ImageVector.vectorResource(R.drawable.playback_pause)
                    R.string.stop -> Icons.Rounded.Close
                    R.string.p_select, R.string.pair_devices -> Icons.Rounded.Add
                    else -> Icons.Rounded.PlayArrow
                }
                TvButton(TvItem("control:$control:$setup", stringResource(action), available = available,
                    longClick = when {
                        canDisconnect -> ({ confirmStop = true })
                        available && state.idle -> ({ nav.open(setup ?: TvSection.Profiles) })
                        else -> null
                    }) {
                    if (stop) disconnect()
                    else if (state.canPress(control)) {
                        if (setup != null) nav.open(setup) else if (!control.add) toggle(control)
                    }
                }, modifier.size(72.dp), icon, iconOnly = true, minimum = 72.dp, inView = shown, controlRadius = radius)
            }
        }
        ConnectionSpeed(state)
        if (state.importing) Text(stringResource(R.string.importing))
    }
    if (confirmStop) TvConfirm(stringResource(R.string.stop) + " · " + state.profile.orEmpty(),
        stringResource(R.string.stop)) { yes ->
        confirmStop = false
        if (yes) disconnect()
    }
}

// The rising stroke in launcher.xml, from lower left to upper right.
internal val tvRise = listOf(Color(0xFF0BE2B2), Color(0xFF62FFD2), Color(0xFFC6FFED))
internal fun tvGradient(colors: List<Color> = tvRise) = Brush.linearGradient(
    colors, Offset(0f, Float.POSITIVE_INFINITY), Offset(Float.POSITIVE_INFINITY, 0f))
