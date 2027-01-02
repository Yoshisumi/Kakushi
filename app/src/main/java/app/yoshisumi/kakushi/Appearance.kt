@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.yoshisumi.kakushi

import android.content.Context
import android.os.Build
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.MultiWindowModeChangedInfo
import androidx.core.content.edit
import androidx.core.util.Consumer
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

internal val LocalNothing = staticCompositionLocalOf { false }
internal val LocalTelevision = staticCompositionLocalOf { false }

// Full-radius cards stand alone. Joined settings keep a much narrower seam.
internal val CardGap = 6.dp

@Composable
internal fun groupedRowGap(): Dp = if (LocalNothing.current) 1.dp else 2.dp

@Composable
internal fun GroupedRows(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(groupedRowGap()), content = content)
}

// Page and TabBody already add one seam BETWEEN lazy items, not inside one.
// Round the total first so fractional densities still match a plain 6 dp gap.
@Composable
internal fun pageCardPadding(): Dp {
    val seam = groupedRowGap()
    return with(LocalDensity.current) {
        (CardGap.roundToPx() - seam.roundToPx()).toDp()
    }
}

@Composable
internal fun PageCardGap() {
    Spacer(Modifier.height(pageCardPadding()))
}

// Standalone controls have their own radius. A grouped row needs a single
// outline around the background, the input indication and the padded content.
private fun Modifier.roundedInput(shape: RoundedCornerShape) = clip(shape)
internal fun Modifier.roundedInput(radius: Dp = 12.dp) = roundedInput(RoundedCornerShape(radius))

internal fun groupedRowShape(nothing: Boolean, first: Boolean, last: Boolean): RoundedCornerShape {
    val outer = if (nothing) 16.dp else 20.dp
    val inner = if (nothing) 3.dp else 4.dp
    val top = if (first) outer else inner
    val bottom = if (last) outer else inner
    return RoundedCornerShape(top, top, bottom, bottom)
}

@Composable
internal fun Modifier.groupedRowSurface(first: Boolean, last: Boolean): Modifier =
    fillMaxWidth().roundedInput(groupedRowShape(LocalNothing.current, first, last))
        .background(MaterialTheme.colorScheme.surfaceContainer)

// Always apply after the input modifier so the whole gutter belongs to the row.
internal fun Modifier.groupedRowPadding(nothing: Boolean): Modifier =
    heightIn(min = if (nothing) 74.dp else 68.dp).padding(16.dp, 10.dp)

internal class Appearance(context: Context) {
    private val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    val eligible = supportsNothing(Build.BRAND, Build.MODEL, Build.DISPLAY)
    val supportsDynamic = Build.VERSION.SDK_INT >= 31
    var dynamic by mutableStateOf(supportsDynamic && prefs.getBoolean("dynamic", true))
        private set
    var nothing by mutableStateOf(eligible && prefs.getBoolean("nothing", true))
        private set
    var theme by mutableIntStateOf(prefs.getInt("theme", 0))
        private set
    // A device's input hardware is local. Never import this override from a
    // phone backup, which could strand a TV in a touch-only editor.
    var interfaceMode by mutableStateOf(
        InterfaceMode.entries.firstOrNull { it.name == prefs.getString("interface", null) } ?: InterfaceMode.Auto
    )
        private set
    fun changeInterfaceMode(mode: InterfaceMode) {
        interfaceMode = mode
        prefs.edit { putString("interface", mode.name) }
    }
    fun changeDynamic() {
        dynamic = supportsDynamic && !dynamic
        prefs.edit { putBoolean("dynamic", dynamic) }
    }
    fun changeNothing() {
        nothing = eligible && !nothing
        prefs.edit { putBoolean("nothing", nothing) }
    }
    fun changeTheme(index: Int) {
        theme = index
        prefs.edit { putInt("theme", index) }
    }
}

@Composable
internal fun KakushiTheme(content: @Composable (Appearance) -> Unit) {
    val context = LocalContext.current
    val options = (context.applicationContext as KakushiApp).appearance
    val tv = remember(context, LocalConfiguration.current.uiMode, options.interfaceMode) {
        context.isTelevision(options.interfaceMode)
    }
    val dark = tv || when (options.theme) {
        1 -> false
        2 -> true
        else -> isSystemInDarkTheme()
    }
    val activity = LocalActivity.current as? KakushiActivity
    val dynamic = !tv && options.dynamic
    val nothing = !tv && options.nothing
    val scheme = remember(context, LocalConfiguration.current, dark, dynamic, !dynamic && nothing) {
        // Keep the full system palette, including secondary and tertiary tones.
        // Nothing layout and controls remain independent of the color source.
        if (Build.VERSION.SDK_INT >= 31 && dynamic) {
            return@remember if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        val base = if (dark) darkColorScheme(
            primary = Color(0xFF83D7BD), onPrimary = Color(0xFF00382D),
            primaryContainer = Color(0xFF075043), onPrimaryContainer = Color(0xFFADFADE),
            surface = Color(0xFF101413), onSurface = Color(0xFFE1EAE6),
            surfaceContainer = Color(0xFF1C2421), surfaceContainerHigh = Color(0xFF27302D),
            onSurfaceVariant = Color(0xFFBBCAC4),
        ) else expressiveLightColorScheme().copy(
            primary = Color(0xFF086B59), onPrimary = Color.White,
            primaryContainer = Color(0xFFAEF2D9), onPrimaryContainer = Color(0xFF00382D),
            surface = Color(0xFFEEF3EF), onSurface = Color(0xFF14231E),
            surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFE0EAE4),
            onSurfaceVariant = Color(0xFF42534C),
        )
        val ink = if (dark) Color.White else Color(0xFF171717)
        val paper = if (dark) Color.Black else Color.White
        val container = if (dark) Color(0xFF202020) else Color(0xFFFBFBFB)
        val muted = if (dark) Color(0xFFC3C3C3) else Color(0xFF494949)
        val high = if (dark) Color(0xFF363636) else Color(0xFFE4E4E4)
        val palette = if (!nothing) base else base.copy(
            primary = ink, onPrimary = paper, primaryContainer = high, onPrimaryContainer = ink,
            surface = if (dark) Color(0xFF0D0D0D) else Color(0xFFF0F0F0),
            onSurface = ink, onSurfaceVariant = muted, surfaceContainer = container,
            surfaceContainerHigh = high, surfaceContainerHighest = high, outline = muted,
            outlineVariant = muted.copy(alpha = .35f), surfaceTint = ink,
        )
        palette.copy(
            secondary = palette.primary, onSecondary = palette.onPrimary,
            secondaryContainer = palette.primaryContainer, onSecondaryContainer = palette.onPrimaryContainer,
            surfaceTint = palette.primary, background = palette.surface, onBackground = palette.onSurface,
        )
    }
    LaunchedEffect(activity, dark) {
        // Edge-to-edge is configured once in onCreate. Only update the bar
        // icons here; don't replace the window behind the back preview.
        val window = activity?.window ?: return@LaunchedEffect
        if (activity is QrCaptureActivity) return@LaunchedEffect
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    // Publish a palette once. Page backgrounds and controls own their motion;
    // intermediate frames must not invalidate every MaterialTheme reader.
    CompositionLocalProvider(LocalNothing provides nothing, LocalTelevision provides tv) {
        MaterialExpressiveTheme(colorScheme = scheme, motionScheme = remember { MotionScheme.expressive() }) {
            when {
                // Also close stale secondary windows restored by Android after a
                // change of mode. The TV surface owns its safe area and focus.
                tv && activity != null && activity !is HomeActivity -> LaunchedEffect(activity) { activity.finish() }
                tv || activity == null || activity is AutomationImportActivity || activity is QrCaptureActivity -> content(options)
                else -> PageHost(activity) { content(options) }
            }
        }
    }
}

@Composable
internal fun TvImmersiveBars(window: Window) {
    if (!LocalTelevision.current) return
    val activity = LocalActivity.current as? HomeActivity ?: return
    LifecycleResumeEffect(window, lifecycleOwner = activity) {
        val decor = window.decorView
        val controller = WindowCompat.getInsetsController(window, decor)
        val previousBehavior = controller.systemBarsBehavior
        val bars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        var immersive = false

        fun restore() {
            if (!immersive) return
            controller.systemBarsBehavior = previousBehavior
            controller.show(bars)
            immersive = false
        }

        fun update(multiWindow: Boolean) {
            if (multiWindow) return restore()
            if (!decor.hasWindowFocus() || activity.isFinishing || !activity.television) return
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
            immersive = true
        }

        // Dialogs own their windows. Reapply on focus return, never on every
        // inset change: an edge swipe must be able to reveal the bars temporarily.
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) update(activity.isInMultiWindowMode)
        }
        val mode = Consumer<MultiWindowModeChangedInfo> { update(it.isInMultiWindowMode) }
        decor.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        activity.addOnMultiWindowModeChangedListener(mode)
        update(activity.isInMultiWindowMode)
        onPauseOrDispose {
            activity.removeOnMultiWindowModeChangedListener(mode)
            decor.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            restore()
        }
    }
}

@Composable
internal fun SettingsRadioOption(label: String, selected: Boolean, select: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().roundedInput().selectable(selected, role = Role.RadioButton) {
        haptics.step()
        select()
    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null)
        Text(label, Modifier.padding(horizontal = 12.dp))
    }
}

// Nothing OS 5 spacing, grouping and thumb geometry follow uTashiori's SettingsStyle.
// Text-only rows (including the phone's geo dialogs) need no leading slot.
@Composable
internal fun SettingRow(
    icon: ImageVector? = null, title: String, summary: String? = null,
    first: Boolean = true, last: Boolean = true, enabled: Boolean = true,
    checked: Boolean? = null, animateSummary: Boolean = false,
    multilineSummary: Boolean = checked != null,
    leading: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null,
) {
    val nothing = LocalNothing.current
    val colors = MaterialTheme.colorScheme
    val surface = Modifier.groupedRowSurface(first, last)
    val input = when {
        onClick == null -> surface
        checked != null -> {
            val haptics = LocalHapticFeedback.current
            surface.toggleable(checked, enabled, Role.Switch) { next ->
                haptics.toggle(next)
                onClick()
            }
        }
        else -> surface.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    }
    val emphasis = if (!enabled && checked != null) .6f else 1f
    Row(
        input.groupedRowPadding(nothing),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (leading != null) Box(Modifier.alpha(emphasis)) { leading() }
        else if (icon != null) Icon(icon, null, Modifier.alpha(emphasis),
            tint = if (nothing) colors.onSurface else colors.primary)
        Column(Modifier.weight(1f).alpha(emphasis)) {
            if (title.isNotEmpty()) Text(title, style = MaterialTheme.typography.bodyLarge,
                fontSize = if (nothing) 17.sp else 16.sp)
            if (summary != null) {
                if (animateSummary) Crossfade(summary, animationSpec = tween(160), label = "Row summary") {
                    RowSummary(it, multilineSummary)
                } else RowSummary(summary, multilineSummary)
            }
        }
        when {
            checked != null && nothing -> NothingSwitch(checked, enabled)
            checked != null -> {
                // A monochrome dynamic palette can assign near-black to both
                // onPrimary and onPrimaryContainer. The mark sits on the thumb.
                val switch = SwitchDefaults.colors()
                val thumb = if (checked) switch.checkedThumbColor else switch.uncheckedThumbColor
                val mark = if (checked) switch.checkedIconColor else switch.uncheckedIconColor
                Switch(checked, onCheckedChange = null, enabled = enabled, colors = switch, thumbContent = {
                    Icon(if (checked) Icons.Rounded.Check else Icons.Rounded.Close, null, Modifier.size(16.dp),
                        tint = if (enabled) readableForeground(thumb, mark) else LocalContentColor.current)
                })
            }
            onClick != null && enabled -> Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun RowSummary(text: String, multiline: Boolean) {
    Text(text, style = MaterialTheme.typography.bodyMedium,
        maxLines = if (multiline) Int.MAX_VALUE else 2,
        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun NothingSwitch(checked: Boolean, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    val off = if (colors.surface.luminance() < .5f) Color(0xFF686868) else Color(0xFF949494)
    val progress = animateFloatAsState(if (checked) 1f else 0f, tween(160), label = "Settings switch")
    // The parent row owns Role.Switch, touch handling and haptics. Only this
    // 40 x 28 dp drawing needs updates while the thumb travels.
    Canvas(Modifier.size(40.dp, 28.dp)) {
        val value = progress.value
        val radius = size.height / 2f
        val position = if (layoutDirection == LayoutDirection.Rtl) 1f - value else value
        val track = if (enabled) lerp(off, colors.primary, value)
            else colors.onSurface.copy(alpha = .32f + .16f * value)
        drawRoundRect(track, cornerRadius = CornerRadius(radius))
        drawCircle(if (enabled) colors.onPrimary else colors.surfaceContainer, radius - 2.dp.toPx(),
            Offset(radius + (size.width - size.height) * position, radius))
    }
}
