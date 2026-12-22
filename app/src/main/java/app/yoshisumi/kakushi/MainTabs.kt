@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.yoshisumi.kakushi

import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class MainTab(
    @StringRes val title: Int, @DrawableRes val icon: Int, @DrawableRes val selectedIcon: Int,
) {
    Home(R.string.tab_home, R.drawable.tab_home, R.drawable.tab_home_filled),
    Groups(R.string.groups, R.drawable.tab_groups, R.drawable.tab_groups_filled),
    Devices(R.string.paired_devices, R.drawable.tab_devices, R.drawable.tab_devices_filled),
}

// A tab switch replaces content, never the launcher window or its back stack.
internal class TabNavigation(saved: String? = null) {
    var current by mutableStateOf(MainTab.entries.firstOrNull { it.name == saved } ?: MainTab.Home)
        private set
    val canGoBack get() = current != MainTab.Home

    fun select(target: MainTab): Boolean {
        if (current == target) return false
        current = target
        return true
    }
}

@Composable
internal fun KakushiWordmark() {
    Icon(ImageVector.vectorResource(R.drawable.kakushi_wordmark), "Kakushi",
        Modifier.widthIn(max = 122.dp).aspectRatio(122f / 26f), tint = MaterialTheme.colorScheme.onSurface)
}

// One persistent composition above all three tabs. The extra action changes
// in the free space before Settings, never the logo or the Settings anchor.
@Composable
internal fun HomeActivity.MainHeader() {
    val haptics = LocalHapticFeedback.current
    var opening by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        opening = false
        onPauseOrDispose {}
    }
    fun open(destination: Class<out KakushiActivity>) {
        if (opening || isFinishing || restartOverlay.swiping ||
            lifecycle.currentState != Lifecycle.State.RESUMED) return
        opening = true
        haptics.step()
        startActivity(Intent(this, destination))
    }
    Row(Modifier.pageWidth(LocalNothing.current, expanded = LocalPageLayout.current.split)
        .heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).padding(start = 6.dp)) {
            KakushiWordmark()
        }
        if (tabs.current != MainTab.Home) HeaderRestart()
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            when (tabs.current) {
                MainTab.Home -> HeaderRestart()
                MainTab.Groups -> {
                    val groups = state.groups
                    if (remember(groups) { GroupFilter(groups, false).canToggle }) {
                        val label = stringResource(R.string.manual_groups_only)
                        TooltipBox(
                            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                            tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(),
                        ) {
                            FilledTonalIconToggleButton(checked = manualGroupsOnly, modifier = Modifier.size(48.dp),
                                onCheckedChange = { manualGroupsOnly = it; haptics.toggle(it) }) {
                                Icon(if (manualGroupsOnly) Icons.Rounded.Check
                                    else ImageVector.vectorResource(R.drawable.group_filter), label)
                            }
                        }
                    }
                }
                MainTab.Devices -> {
                    val peers by DeviceStore.peers.collectAsStateWithLifecycle()
                    if (peers.isNotEmpty()) Action(stringResource(R.string.pair_devices), Icons.Rounded.Add) {
                        open(PairingActivity::class.java)
                    }
                }
            }
        }
        Action(stringResource(R.string.settings), Icons.Rounded.Settings) { open(SettingsActivity::class.java) }
    }
}

internal const val TAB_BAR_HEIGHT = 56

@Composable
internal fun MainTabs(current: MainTab, select: (MainTab) -> Boolean) {
    val haptics = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme
    val itemColors = NavigationBarItemDefaults.colors(
        selectedIconColor = readableForeground(colors.secondaryContainer, colors.onSecondaryContainer),
        unselectedIconColor = readableForeground(NavigationBarDefaults.containerColor, colors.onSurfaceVariant),
    )
    // PageHost already reserves system bars and the bottom gesture area.
    NavigationBar(Modifier.widthIn(max = 720.dp).height(TAB_BAR_HEIGHT.dp), windowInsets = WindowInsets(0, 0, 0, 0)) {
        for (tab in MainTab.entries) {
            val selected = current == tab
            val label = stringResource(tab.title)
            // TooltipBox applies its modifier to an inner anchor. The direct
            // child of NavigationBar's Row must own the equal-width slot.
            Box(Modifier.weight(1f)) {
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                    tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(),
                ) {
                    this@NavigationBar.NavigationBarItem(
                        selected = selected,
                        onClick = { if (select(tab)) haptics.step() },
                        icon = { Icon(ImageVector.vectorResource(if (selected) tab.selectedIcon else tab.icon), label) },
                        colors = itemColors,
                    )
                }
            }
        }
    }
}
