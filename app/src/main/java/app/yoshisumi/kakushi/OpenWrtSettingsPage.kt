package app.yoshisumi.kakushi

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.lifecycle.ViewModelProvider

@Composable
internal fun OpenWrtSettingsPage(remote: RemoteDevice, back: () -> Unit) {
    val activity = LocalActivity.current as ComponentActivity
    val writes = remember(activity, remote) { remote.bind(ViewModelProvider(activity)[RemoteWrites::class.java]) }
    writes.Feedback()
    val client = remember(remote, writes) { writes.client(remote::control) }
    InspectWhileVisible(client) { client.observeRoutes(remote.routes(), groups = false) }
    val haptics = LocalHapticFeedback.current
    var change by remember(remote) { mutableStateOf<OpenWrtChange?>(null) }
    val state = client.status
    val config = state?.router
    val enabled = client.actionsEnabled && client.picker == null && change == null
    val notice = client.message
    Page(remote.name, Modifier.contentEntrance(remote.id, ready = state != null), back = back, actions = {
        Action(stringResource(R.string.inspect_refresh), Icons.Rounded.Refresh,
            !client.pending && client.picker == null && change == null) {
            haptics.step()
            client.refresh()
        }
    }, bottom = {
        VerticalOptions(client.pending) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    }) {
        if (notice != null) item {
            SettingRow(Icons.Rounded.Refresh, stringResource(R.string.net_retry), stringResource(notice),
                multilineSummary = true, enabled = !client.pending) { client.refresh() }
        }
        if (state == null) return@Page
        item {
            Section(stringResource(R.string.service))
            val phase = when {
                state.paused -> R.string.net_paused
                state.running -> R.string.running
                state.idle -> R.string.idle
                state.phase == "starting" -> R.string.starting
                else -> R.string.stopping
            }
            val detail = buildList {
                config?.runningKernel?.let { add(openWrtKernelName(it)) }
                if (state.running && config?.capture != null) {
                    val capture = stringResource(if (config.capture) R.string.ov_on else R.string.ov_off)
                    add("${stringResource(R.string.openwrt_capture)} · $capture")
                }
                if (state.busy) add(stringResource(R.string.device_control_busy))
            }.joinToString("\n")
            InspectRow(stringResource(phase), detail, checked = state.running) {
                if (state.paused) {
                    Action(stringResource(R.string.device_control_resume), Icons.Rounded.PlayArrow, enabled) {
                        haptics.toggle(true)
                        client.apply(DeviceControlRequest("resume", state.view))
                    }
                } else if (state.canPauseCapture) {
                    Action(stringResource(R.string.openwrt_pause),
                        ImageVector.vectorResource(R.drawable.playback_pause), enabled) {
                        haptics.step()
                        change = OpenWrtChange(state.view)
                    }
                }
            }
            if (state.running && state.mode >= 0) {
                Choices(listOf(stringResource(R.string.rule), stringResource(R.string.global),
                    stringResource(R.string.direct)), state.mode, enabled) { index ->
                    client.apply(DeviceControlRequest("mode", state.view, mode = deviceControlModes[index]))
                }
            }
        }
        if (state.idle || state.running) item {
            Section(stringResource(R.string.profile))
            SettingRow(Icons.AutoMirrored.Rounded.List,
                state.profile ?: stringResource(if (state.idle) R.string.p_profiles else R.string.session_usage_unknown),
                enabled = enabled && state.idle, onClick = if (state.idle) ({
                    haptics.step()
                    client.open(state)
                }) else null)
        }
        if (config?.kernel != null) item {
            Section(stringResource(R.string.openwrt_kernel))
            val current = config.kernel
            if (config.kernels.any(state::canSetKernel)) {
                val options = openWrtKernels.filter { it == current || it in config.kernels }
                Choices(options.map(::openWrtKernelName), options.indexOf(current), enabled) { index ->
                    val key = options[index]
                    if (state.canSetKernel(key)) change = OpenWrtChange(state.view, key)
                }
                SectionNote(stringResource(R.string.kernel_naive_hint))
            } else {
                SettingRow(Icons.Rounded.Settings, openWrtKernelName(current),
                    if (!state.idle && state.openWrt?.kernelChange == true)
                        stringResource(R.string.openwrt_stop_kernel) else null, multilineSummary = true)
            }
        }
        if (config?.proxy != null) item { RouterNetwork(config) }
        item { SectionNote(stringResource(R.string.openwrt_luci)) }
    }
    var exiting by remember(client) { mutableStateOf<DeviceControlList?>(null) }
    (exiting ?: client.picker)?.let { list ->
        ControlPicker(stringResource(R.string.profile), list, client) { exiting = it }
    }
    change?.let { edit ->
        val motion = rememberDialogMotion { change = null }
        val allowed = state != null && edit.allowed(state)
        val title = stringResource(if (edit.kernel == null) R.string.openwrt_pause else R.string.openwrt_kernel)
        KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() }, scrollBody = true,
            title = { Text(title) },
            text = {
                motion.BackPreview()
                Text(remote.name + "\n\n" + when {
                    !allowed -> stringResource(R.string.device_control_changed)
                    edit.kernel == null -> stringResource(R.string.openwrt_confirm_pause)
                    else -> stringResource(R.string.openwrt_confirm_kernel, openWrtKernelName(edit.kernel))
                })
            },
            confirmButton = {
                TextButton(enabled = allowed && client.actionsEnabled && !motion.closing, onClick = {
                    val live = client.status
                    if (change === edit && live != null && edit.allowed(live) && client.actionsEnabled && !motion.closing) {
                        motion.close()
                        client.perform(live) { edit.send(live) { op, args -> remote.call(op, args) } }
                    }
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
private fun RouterNetwork(config: OpenWrtStatus) {
    val on = stringResource(R.string.ov_on)
    val off = stringResource(R.string.ov_off)
    val rows = buildList {
        if (config.coreOnly == true) add(stringResource(R.string.openwrt_core_only) to on)
        else if (config.proxy == false) add(stringResource(R.string.openwrt_capture) to off)
        else {
            config.tcp?.let { add("TCP" to it) }
            config.udp?.let { add("UDP" to it) }
            config.router?.let { add(stringResource(R.string.openwrt_router) to if (it) on else off) }
            config.lan?.let { add(stringResource(R.string.openwrt_lan) to if (it) on else off) }
            config.ipv4?.let { add("IPv4" to if (it) on else off) }
            config.ipv6?.let { add("IPv6" to if (it) on else off) }
            config.dns4?.let { add("DNS · IPv4" to if (it) on else off) }
            config.dns6?.let { add("DNS · IPv6" to if (it) on else off) }
        }
    }
    Section(stringResource(R.string.openwrt_network))
    GroupedRows {
        rows.forEachIndexed { index, (title, detail) ->
            SettingRow(title = title, summary = detail, first = index == 0, last = index == rows.lastIndex)
        }
    }
}
