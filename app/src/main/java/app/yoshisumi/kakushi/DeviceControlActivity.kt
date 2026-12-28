package app.yoshisumi.kakushi

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as SystemSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DeviceControlActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("device")?.takeIf { it.isNotBlank() } ?: return finish()
        val app = applicationContext
        setContent {
            KakushiTheme {
                var loaded by remember { mutableStateOf(false) }
                LaunchedEffect(id) {
                    try {
                        withContext(Dispatchers.IO) { DeviceStore.load(app) }
                        loaded = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        automationMessage(R.string.read_failed)
                        finish()
                    }
                }
                if (!loaded) return@KakushiTheme
                val peers by DeviceStore.peers.collectAsState()
                val peer = peers.firstOrNull { it.id == id && it.endpoint != null }
                if (peer == null) {
                    LaunchedEffect(id) { finish() }
                    return@KakushiTheme
                }
                val title = peer.name
                if (showLanPermission(peer, title)) return@KakushiTheme
                // A replacement record (including a manually edited route) must
                // never inherit the previous record's picker or live actions.
                val client = remember(peer) { DeviceControlClient { app.sendDeviceCommand(peer, it) } }
                InspectWhileVisible(client) { client.observeRoutes(app.deviceRoutes(checkNotNull(peer.endpoint))) }
                DeviceControlScreen(title, client, ::finish) { area ->
                    if (DeviceStore.peers.value.any { it === peer } && client.status?.management == true &&
                        !client.pending && !isFinishing && !restartOverlay.swiping) {
                        startActivity(Intent(this, RemoteManagementActivity::class.java)
                            .putExtra("device", id).putExtra("area", area.name))
                    }
                }
            }
        }
    }
}

// A private management Activity can be restored directly, after Android has
// revoked LAN access and killed the process. Check again before loading data.
@Composable
internal fun KakushiActivity.showLanPermission(peer: DevicePeer?, title: String): Boolean {
    if (Build.VERSION.SDK_INT < 37 || peer?.endpoint?.address == null) return false
    var allowed by remember { mutableStateOf(hasLanPermission()) }
    LifecycleResumeEffect(Unit) {
        allowed = hasLanPermission()
        onPauseOrDispose {}
    }
    if (allowed) return false
    var requesting by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requesting = false
        allowed = it && hasLanPermission()
    }
    fun ask() {
        if (requesting) return
        requesting = true
        try {
            request.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } catch (_: ActivityNotFoundException) {
            requesting = false
            automationMessage(R.string.no_settings)
        }
    }
    Page(title, back = ::finish, actions = {
        // System settings also let the user recover from a permanent denial.
        Action(stringResource(R.string.settings), Icons.Rounded.Settings, !requesting) {
            try {
                startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)))
            } catch (_: ActivityNotFoundException) {
                automationMessage(R.string.no_settings)
            }
        }
    }) {
        item {
            SettingRow(Icons.Rounded.Home, stringResource(R.string.local_access),
                enabled = !requesting, onClick = ::ask)
        }
    }
    return true
}

@Composable
private fun DeviceControlScreen(
    title: String, client: DeviceControlClient, back: () -> Unit, open: (RemoteArea) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val state = client.status
    val enabled = client.actionsEnabled
    val groups = client.groups
    val list = rememberLazyListState()
    val pageOffset = groups?.page?.offset
    var previous by remember { mutableStateOf(pageOffset) }
    // Four items precede Groups while running: status, mode, profile and
    // management. Keep the pager in view instead of jumping to device status.
    val heading = if (LocalNothing.current) 5 else 4
    LaunchedEffect(pageOffset) {
        if (previous != null && pageOffset != null && previous != pageOffset) list.requestScrollToItem(heading)
        previous = pageOffset
    }
    val notice = client.message
    Page(title, Modifier.contentEntrance(pageOffset, ready = pageOffset != null), list, back = back, actions = {
        if (client.pending) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else Action(stringResource(R.string.inspect_refresh), Icons.Rounded.Refresh, client.picker == null) {
            haptics.step()
            client.refresh()
        }
    }, bottom = {
        if (notice != null && state != null) {
            Snackbar(Modifier.padding(vertical = 8.dp), dismissAction = {
                Action(stringResource(android.R.string.ok), Icons.Rounded.Close, client::dismissMessage)
            }) { Text(stringResource(notice)) }
        }
    }) {
        if (state == null) {
            item {
                if (notice == null || client.pending) Section(stringResource(R.string.checking))
                else SettingRow(Icons.Rounded.Refresh, stringResource(R.string.inspect_refresh),
                    stringResource(notice), multilineSummary = true) { client.refresh() }
            }
            return@Page
        }
        item {
            key(state.view) {
                val phase = when {
                    state.idle -> R.string.idle
                    state.paused -> R.string.net_paused
                    state.running -> R.string.running
                    state.phase == "starting" -> R.string.starting
                    else -> R.string.stopping
                }
                val detail = when {
                    state.busy -> stringResource(R.string.device_control_busy)
                    state.running -> "${stringResource(R.string.upload)} ${speedText(state.up)}  ·  " +
                        "${stringResource(R.string.download)} ${speedText(state.down)}"
                    state.idle && !state.canStart -> stringResource(R.string.device_control_profile)
                    else -> ""
                }
                InspectRow(stringResource(phase), detail, checked = state.running) {
                    if (state.idle || state.paused) {
                        Action(stringResource(if (state.paused) R.string.device_control_resume else R.string.start),
                            Icons.Rounded.PlayArrow, enabled && (state.paused || state.canStart)) {
                            haptics.toggle(true)
                            client.apply(DeviceControlRequest(if (state.paused) "resume" else "start", state.view))
                        }
                    }
                    if (state.running || state.phase == "starting") {
                        Action(stringResource(R.string.stop), Icons.Rounded.Close, enabled) {
                            haptics.toggle(false)
                            client.apply(DeviceControlRequest("stop", state.view))
                        }
                    }
                }
            }
        }
        if (state.running) item {
            key(state.view) {
                Choices(listOf(stringResource(R.string.rule), stringResource(R.string.global),
                    stringResource(R.string.direct)), state.mode, enabled = enabled) { index ->
                    client.apply(DeviceControlRequest("mode", state.view, mode = deviceControlModes[index]))
                }
            }
        }
        if (state.idle || state.running) item {
            Column {
                Section(stringResource(R.string.profile))
                val label = state.profile ?: stringResource(
                    if (state.idle) R.string.p_profiles else R.string.session_usage_unknown)
                SettingRow(Icons.AutoMirrored.Rounded.List, label,
                    enabled = enabled && state.idle, onClick = if (state.idle) ({
                        haptics.step()
                        client.open(state)
                    }) else null)
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(if (LocalNothing.current) 1.dp else 2.dp)) {
                Section(stringResource(if (state.management) R.string.remote_complete else R.string.remote_basic))
                if (state.management) {
                    SettingRow(Icons.AutoMirrored.Rounded.List, stringResource(R.string.p_profiles),
                        stringResource(R.string.remote_send_backup), enabled = enabled, last = false) {
                        haptics.step()
                        open(RemoteArea.Profiles)
                    }
                    SettingRow(Icons.Rounded.Settings, stringResource(R.string.settings),
                        first = false, last = false, enabled = enabled) {
                        haptics.step()
                        open(RemoteArea.Settings)
                    }
                    SettingRow(Icons.Rounded.Build, stringResource(R.string.runtime_tools),
                        first = false, enabled = enabled) {
                        haptics.step()
                        open(RemoteArea.Tools)
                    }
                } else {
                    Text(stringResource(R.string.remote_reapprove), Modifier.padding(8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (state.running && groups != null && groups.page.rows.isNotEmpty()) {
            item {
                Section(stringResource(R.string.groups))
                ControlPager(groups, client, enabled)
            }
            itemsIndexed(groups.page.rows) { index, row ->
                key(state.view, row.id) {
                    val info = if (row.enabled) row.detail else listOf(row.detail, stringResource(R.string.inspect_readonly))
                        .filter { it.isNotEmpty() }.joinToString(" · ")
                    val title = remoteGroupTitle(row.name, groups.page.offset + index)
                    val label = remember(title) { groupLabel(title) }
                    val emoji = label.emoji
                    SettingRow(null, label.text,
                        info.takeIf { it.isNotEmpty() }, first = index == 0, last = index == groups.page.rows.lastIndex,
                        leading = if (emoji != null) ({ GroupEmoji(emoji) }) else null,
                        enabled = enabled && row.enabled, onClick = if (row.enabled) ({
                            haptics.step()
                            client.open(state, row)
                        }) else null)
                }
            }
            if (groups.page.rows.size > 8) item { ControlPager(groups, client, enabled) }
        }
    }
    client.picker?.let { choices ->
        val page = groups?.page
        val index = page?.rows?.indexOfFirst { it.id == choices.request.group } ?: -1
        val label = when {
            choices.request.group == null -> stringResource(R.string.profile)
            page != null && index >= 0 -> remoteGroupTitle(page.rows[index].name, page.offset + index)
            else -> stringResource(R.string.inspect_proxies)
        }
        ControlPicker(label, choices, client)
    }
}

@Composable
internal fun remoteGroupTitle(name: String, index: Int) =
    groupDisplayName(name, index) { stringResource(R.string.device_control_group_number, it) }

@Composable
private fun ControlPager(list: DeviceControlList, client: DeviceControlClient, enabled: Boolean) {
    val page = list.page
    if (page.total == page.rows.size) return
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically) {
        Action(stringResource(R.string.inspect_prev), Icons.AutoMirrored.Rounded.ArrowBack,
            enabled && list.previous.isNotEmpty()) {
            haptics.step()
            client.move(list, false)
        }
        Text("${page.offset + 1}–${page.next} / ${page.total}", Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Action(stringResource(R.string.inspect_next), Icons.AutoMirrored.Rounded.ArrowForward,
            enabled && page.next < page.total) {
            haptics.step()
            client.move(list, true)
        }
    }
}

@Composable
private fun ControlPicker(title: String, list: DeviceControlList, client: DeviceControlClient) {
    val motion = rememberDialogMotion(client::dismissPicker)
    val haptics = LocalHapticFeedback.current
    val enabled = client.actionsEnabled && !motion.closing
    Dialog(onDismissRequest = { motion.close() }) {
        motion.BackPreview()
        Surface(motion.modifier.semantics { paneTitle = title }, shape = MaterialTheme.shapes.extraLarge) {
            PagedPickerColumn {
                Text(title, Modifier.padding(8.dp), style = MaterialTheme.typography.titleLarge,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (client.pending) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (list.page.rows.isEmpty()) Text(stringResource(R.string.inspect_empty), Modifier.padding(8.dp))
                val entrance = Modifier.contentEntrance(list.page.offset)
                key(list.page.offset) {
                    val initial = list.page.rows.indexOfFirst { it.checked }.coerceAtLeast(0)
                    LazyColumn(Modifier.weight(1f, fill = false).then(entrance).selectableGroup(),
                        state = rememberLazyListState(initial)) {
                        itemsIndexed(list.page.rows) { index, item ->
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput()
                                .selectable(item.checked, enabled = item.enabled && enabled,
                                    role = Role.RadioButton) {
                                    if (list !== client.picker || !client.actionsEnabled || motion.closing) return@selectable
                                    val command = list.choice(item)
                                    if (command != null) haptics.step()
                                    motion.close { if (command != null) client.apply(command) }
                                }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                val name = if (item.name != "[…]") item.name else {
                                    val type = if (list.request.group == null) R.string.profile else R.string.session_usage_node
                                    "${stringResource(type)} ${list.page.offset + index + 1}"
                                }
                                Text(name, Modifier.weight(1f))
                                if (item.checked) Icon(Icons.Rounded.Check, null)
                                if (!item.enabled) Icon(Icons.Rounded.Lock, stringResource(R.string.inspect_readonly))
                            }
                        }
                    }
                }
                ControlPager(list, client, enabled)
                TextButton({ motion.close() }, Modifier.align(Alignment.End), enabled = !motion.closing) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        }
    }
}
