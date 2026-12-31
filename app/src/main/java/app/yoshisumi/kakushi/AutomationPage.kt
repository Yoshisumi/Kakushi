package app.yoshisumi.kakushi

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

@Composable
internal fun AutomationPage(state: Dashboard, back: () -> Unit) {
    val activity = LocalActivity.current as? KakushiActivity ?: return
    val wifiAvailable = NetworkEditor.observe(reportFailure = true).wifiPolicyAllowed == true
    val prefs = remember(activity) { activity.automationPreferences }
    var boot by remember { mutableStateOf(prefs.getBoolean(BOOT, false)) }
    var restoreOnly by remember { mutableStateOf(prefs.getBoolean(RESTORE_ONLY, true)) }
    var external by remember { mutableStateOf(activity.externalAllowed) }
    var confirm by remember { mutableStateOf(false) }

    fun allow(value: Boolean) {
        try {
            activity.packageManager.setComponentEnabledSetting(activity.controlComponent,
                if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            external = activity.externalAllowed
        } catch (_: RuntimeException) {
            activity.automationMessage(R.string.no_settings)
        }
    }

    Page(stringResource(R.string.nav_automation), back = back) {
        item {
            val haptics = LocalHapticFeedback.current
            SettingRow(Icons.Rounded.Add, stringResource(R.string.pair_devices)) {
                haptics.step()
                activity.startActivity(Intent(activity, PairingActivity::class.java))
            }
        }
        item { Section(stringResource(R.string.automation)) }
        item {
            GroupedRows {
                SettingRow(Icons.Rounded.PlayArrow, stringResource(R.string.automation_boot),
                    stringResource(R.string.automation_boot_summary), last = !boot && !wifiAvailable, checked = boot) {
                    boot = !boot
                    prefs.edit { putBoolean(BOOT, boot); remove(BOOT_FAILURE) }
                }
                VerticalOptions(boot) {
                    SettingRow(Icons.Rounded.Refresh, stringResource(R.string.automation_restore),
                        if (!state.running && prefs.getBoolean(BOOT_FAILURE, false))
                            stringResource(R.string.automation_blocked) else null,
                        first = false, last = !wifiAvailable, enabled = boot, checked = restoreOnly) {
                        restoreOnly = !restoreOnly
                        prefs.edit { putBoolean(RESTORE_ONLY, restoreOnly) }
                    }
                }
                VerticalOptions(wifiAvailable) {
                    val haptics = LocalHapticFeedback.current
                    SettingRow(Icons.Rounded.Share, stringResource(R.string.wifi_title), first = false, enabled = wifiAvailable) {
                        haptics.step()
                        activity.startActivity(Intent(activity, WifiPolicyActivity::class.java))
                    }
                }
            }
        }
        item { Section(stringResource(R.string.automation_tile)) }
        item {
            val available = Build.VERSION.SDK_INT >= 33
            SettingRow(Icons.Rounded.Add, stringResource(R.string.automation_add_tile),
                if (!available) stringResource(R.string.automation_manual) else null,
                onClick = if (!available) null else ({
                    try {
                        val manager = checkNotNull(activity.getSystemService(StatusBarManager::class.java))
                        manager.requestAddTileService(ComponentName(activity, AutomationTileService::class.java),
                            "Kakushi", Icon.createWithResource(activity, R.drawable.mark), activity.mainExecutor) {
                            if (it != StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED &&
                                it != StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                                activity.automationMessage(R.string.automation_manual)
                            }
                        }
                    } catch (_: RuntimeException) {
                        activity.automationMessage(R.string.automation_manual)
                    }
                }))
        }
        // Keep the legacy local Intent opt-in separate from network pairing.
        item { Section(stringResource(R.string.automation_intents)) }
        item {
            SettingRow(Icons.Rounded.Lock, stringResource(R.string.automation_external),
                stringResource(R.string.automation_warning), checked = external) {
                if (external) allow(false) else confirm = true
            }
            VerticalOptions(external) {
                SelectionContainer {
                    Text(AutomationCommand.entries.joinToString("\n") { it.action },
                        modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (confirm) AutomationConsent({ confirm = false }) {
        if (confirm && !external) allow(true)
    }
}

@Composable
private fun AutomationConsent(dismiss: () -> Unit, grant: () -> Unit) {
    val motion = rememberDialogMotion(dismiss)
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
        title = { Text(stringResource(R.string.automation_external)) },
        text = {
            motion.BackPreview()
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.automation_warning))
            }
        },
        dismissButton = {
            TextButton(onClick = { motion.close() }) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            Button(onClick = {
                if (!motion.closing) {
                    motion.close()
                    grant()
                }
            }) { Text(stringResource(R.string.automation_allow)) }
        })
}
