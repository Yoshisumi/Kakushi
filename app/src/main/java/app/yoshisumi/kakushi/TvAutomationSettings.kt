package app.yoshisumi.kakushi

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.currentStateAsState
import java.text.NumberFormat
import java.util.Calendar
import java.util.GregorianCalendar
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

@Composable
internal fun HomeActivity.TvAutomationSettings(nav: TvNavigation) {
    val page = nav.settingsPage
    key(page) {
        when (page) {
            "automation" -> TvAutomation(nav)
            "automation/wifi", "automation/ssids", "automation/bssids" -> TvWifi(nav, page)
            "usage/session" -> {
                val session = state.sessionId
                if (state.running) key(session) { TvSessionUsage(nav, session) }
                else if (state.idle) LaunchedEffect(page, nav.inRail) {
                    if (nav.settingsPage == page && state.idle && !nav.inRail) nav.settingsBack()
                } else TvLoading()
            }
            else -> TvUsage(nav, UsagePeriod.entries.firstOrNull { page == "usage/${it.name}" })
        }
    }
}

private fun HomeActivity.canConfirmTvEdit(nav: TvNavigation, request: Int) =
    nav.request == request && !nav.inRail && !isFinishing && lifecycle.currentState == Lifecycle.State.RESUMED &&
        state.notice == null && DeviceHost.gate.approval.value == null

@Composable
private fun HomeActivity.TvAutomation(nav: TvNavigation) {
    val wifi = NetworkEditor.observe(reportFailure = true).wifiPolicyAllowed == true
    val prefs = remember { automationPreferences }
    var boot by remember { mutableStateOf(prefs.getBoolean(BOOT, false)) }
    var restore by remember { mutableStateOf(prefs.getBoolean(RESTORE_ONLY, true)) }
    var external by remember { mutableStateOf(externalAllowed) }
    val request = nav.request
    var confirm by remember(request, state.notice) { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        boot = prefs.getBoolean(BOOT, false)
        restore = prefs.getBoolean(RESTORE_ONLY, true)
        external = externalAllowed
        onPauseOrDispose { confirm = false }
    }
    fun allow(value: Boolean) {
        try {
            packageManager.setComponentEnabledSetting(controlComponent,
                if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            external = externalAllowed
        } catch (_: RuntimeException) { state.error = R.string.no_settings }
    }
    val rows = mutableListOf<TvItem>()
    rows += TvItem("pair", stringResource(R.string.paired_devices)) { nav.open(TvSection.Pair) }
    rows += TvItem("boot", stringResource(R.string.automation_boot),
        stringResource(R.string.automation_boot_summary), selected = boot) {
        boot = !boot
        prefs.edit { putBoolean(BOOT, boot); remove(BOOT_FAILURE) }
    }
    if (boot) rows += TvItem("restore", stringResource(R.string.automation_restore),
        if (!state.running && prefs.getBoolean(BOOT_FAILURE, false)) stringResource(R.string.automation_blocked)
        else null, selected = restore) {
        restore = !restore
        prefs.edit { putBoolean(RESTORE_ONLY, restore) }
    }
    if (wifi) rows += TvItem("wifi", stringResource(R.string.wifi_title)) { nav.settingsOpen("automation/wifi") }
    rows += TvItem("external", stringResource(R.string.automation_external),
        stringResource(R.string.automation_warning), selected = external) {
        if (external) allow(false) else confirm = true
    }
    val info = rememberTvInfo(external)
    if (external) {
        val actions = AutomationCommand.entries.joinToString("\n") { it.action }
        rows += TvItem("actions", stringResource(R.string.automation_intents), actions, fullText = true,
            longClick = { info(actions) }) { info(actions) }
    }
    TvList(nav, rows, preferSelection = false, animateChanges = true)
    if (confirm) TvConfirm(stringResource(R.string.automation_warning), stringResource(R.string.automation_allow)) {
        confirm = false
        if (it && canConfirmTvEdit(nav, request)) allow(true)
    }
}

// A TV edit commits one complete policy. Validate against the file inside routingWrites:
// the phone, another window or a mode change may have invalidated the row being edited.
internal fun tvCommitWifi(
    vpn: Boolean, routing: NetworkSettings, before: WifiPolicy?, next: WifiPolicy,
    read: () -> WifiPolicy, write: (WifiPolicy) -> Unit,
): Boolean {
    if (!routing.routeSystemTraffic || routing.useVpn != vpn || !next.valid()) return false
    if (before == null && next != WifiPolicy()) return false
    val current = try { read() } catch (_: InvalidWifiPolicy) { null }
    if (before != current) return false
    write(next)
    return true
}

internal val WifiPolicy.tvEmptyAllow: Boolean
    get() = enabled && connected && match && allowList && ssids.isEmpty() && bssids.isEmpty()

@Composable
private fun HomeActivity.TvWifi(nav: TvNavigation, page: String) {
    val network = NetworkEditor.observe()
    val routing = (network as? NetworkSnapshot.Ready)?.settings
    if (routing?.routeSystemTraffic != true) {
        if (network == null) TvLoading() else {
            val error = when (network) {
                NetworkSnapshot.Damaged -> R.string.net_damaged
                NetworkSnapshot.Unavailable -> R.string.net_io_error
                else -> R.string.wifi_changed
            }
            TvList(nav, listOf(TvItem("retry", stringResource(R.string.net_retry), stringResource(error)) {
                NetworkEditor.update(this)
            }), rememberPosition = false)
        }
        return
    }
    key(routing.useVpn) { TvWifiPolicy(nav, page, routing.useVpn) }
}

@Composable
private fun HomeActivity.TvWifiPolicy(nav: TvNavigation, page: String, vpn: Boolean) {
    val app = applicationContext
    val scope = rememberCoroutineScope()
    var policy by remember { mutableStateOf<WifiPolicy?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val request = nav.request
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val editable = state.canEditSettings && !busy
    var reset by remember(request, state.notice, resumed, editable) { mutableStateOf(false) }
    var warning by remember(request, state.notice, resumed, editable) { mutableStateOf<WifiPolicy?>(null) }
    LaunchedEffect(retry) {
        error = 0
        try {
            policy = routingWrites.read {
                val routing = app.networkSettings()
                if (routing.routeSystemTraffic && routing.useVpn == vpn) app.readWifiPolicy(vpn) else null
            }.await()
            if (policy == null) error = R.string.wifi_changed
        } catch (e: CancellationException) { throw e }
        catch (_: InvalidWifiPolicy) { error = R.string.wifi_damaged }
        catch (_: Exception) { error = R.string.net_io_error }
    }
    val current = policy
    fun save(next: WifiPolicy, confirmed: Boolean = false) {
        if (busy || current != policy || !state.canEditSettings || !canConfirmTvEdit(nav, request)) return
        if (!confirmed && next.tvEmptyAllow && current?.tvEmptyAllow != true) {
            warning = next
            return
        }
        busy = true
        val commit = routingWrites.submit {
            tvCommitWifi(vpn, app.networkSettings(), current, next,
                { app.readWifiPolicy(vpn) }, { app.writeWifiPolicy(it, vpn) })
        }
        scope.launch {
            try {
                if (commit.await()) {
                    policy = next
                    error = 0
                } else {
                    policy = null
                    error = R.string.wifi_changed
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.error = R.string.net_io_error }
            finally { busy = false }
        }
    }
    val rows = mutableListOf<TvItem>()
    if (current == null) {
        if (error == 0) return TvLoading()
        rows += TvItem("retry", stringResource(R.string.net_retry), stringResource(error), available = !busy) {
            NetworkEditor.update(this)
            retry++
        }
        if (error == R.string.wifi_damaged) rows += TvItem("reset", stringResource(R.string.wifi_reset),
            available = editable) { reset = true }
        if (reset) TvConfirm(stringResource(R.string.wifi_reset_hint), stringResource(R.string.wifi_reset)) {
            reset = false
            if (it && error == R.string.wifi_damaged) save(WifiPolicy())
        }
    } else if (page == "automation/wifi") {
        val locked = !current.enabled
        rows += TvItem("enabled", stringResource(R.string.wifi_enabled), selected = current.enabled,
            available = editable) { save(current.copy(enabled = !current.enabled)) }
        rows += TvItem("disconnected", stringResource(R.string.wifi_disconnected),
            selected = current.disconnected, available = editable, locked = locked) {
            save(current.copy(disconnected = !current.disconnected))
        }
        rows += TvItem("connected", stringResource(R.string.wifi_connected), selected = current.connected,
            available = editable, locked = locked) { save(current.copy(connected = !current.connected)) }
        rows += TvItem("match", stringResource(R.string.wifi_match), selected = current.match,
            available = editable, locked = locked) { save(current.copy(match = !current.match)) }
        if (vpn && current.enabled && current.connected && current.match) rows += tvPrecision(editable)
        rows += TvItem("logging", stringResource(R.string.wifi_logging), selected = current.logging,
            available = editable, locked = locked) { save(current.copy(logging = !current.logging)) }
        rows += TvItem("deny", stringResource(R.string.access_deny), selected = !current.allowList,
            available = editable, locked = locked) { if (current.allowList) save(current.copy(allowList = false)) }
        rows += TvItem("allow", stringResource(R.string.access_allow),
            if (current.tvEmptyAllow) stringResource(R.string.wifi_empty_allow) else null,
            selected = current.allowList, available = editable, locked = locked) {
            if (!current.allowList) save(current.copy(allowList = true))
        }
        rows += TvItem("ssids", stringResource(R.string.wifi_ssids), current.ssids.size.toString(),
            available = editable, locked = locked) { nav.settingsOpen("automation/ssids") }
        rows += TvItem("bssids", stringResource(R.string.wifi_bssids), current.bssids.size.toString(),
            available = editable, locked = locked) { nav.settingsOpen("automation/bssids") }
    } else {
        rows += tvWifiEntries(current, page == "automation/bssids", editable) { save(it) }
    }
    TvList(nav, rows, preferSelection = false, rememberPosition = current != null,
        animateChanges = current != null && page == "automation/wifi")
    warning?.let { next ->
        TvConfirm(stringResource(R.string.wifi_empty_allow), stringResource(R.string.p_save)) {
            warning = null
            if (it) save(next, confirmed = true)
        }
    }
}

@Composable
private fun HomeActivity.tvPrecision(enabled: Boolean): TvItem {
    var granted by remember { mutableStateOf(hasWifiPrecision()) }
    var location by remember { mutableStateOf(wifiLocationEnabled()) }
    var denied by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<ActivityResultLauncher<Array<String>>?>(null) }
    DisposableEffect(this) {
        val launcher = activityResultRegistry.register("tv.wifi.precision",
            ActivityResultContracts.RequestMultiplePermissions()) {
            granted = hasWifiPrecision()
            denied = !granted
        }
        request = launcher
        onDispose { launcher.unregister() }
    }
    LifecycleResumeEffect(Unit) {
        granted = hasWifiPrecision()
        location = wifiLocationEnabled()
        onPauseOrDispose {}
    }
    return TvItem("location", stringResource(R.string.wifi_precision),
        stringResource(if (granted && !location) R.string.wifi_location_off else R.string.wifi_identity_hint),
        selected = granted && location, available = enabled && request != null) {
        try {
            when {
                !granted && !denied -> request?.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION))
                granted && !location -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                else -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)))
            }
        } catch (_: RuntimeException) { state.error = R.string.no_settings }
    }
}

@Composable
private fun tvWifiEntries(
    policy: WifiPolicy, bssid: Boolean, enabled: Boolean, save: (WifiPolicy) -> Unit,
): List<TvItem> {
    val entries = if (bssid) policy.bssids else policy.ssids
    val label = stringResource(if (bssid) R.string.wifi_bssids else R.string.wifi_ssids)
    var editing by remember(policy) { mutableStateOf<Int?>(null) }
    var deleting by remember(policy) { mutableStateOf<Int?>(null) }
    fun replace(index: Int, value: String?) {
        val updated = entries.toMutableList()
        when {
            value == null -> updated.removeAt(index)
            index == entries.size -> updated.add(value)
            else -> updated[index] = value
        }
        save(if (bssid) policy.copy(bssids = updated) else policy.copy(ssids = updated))
    }
    editing?.let { index ->
        TvWifiEntry(bssid, entries.getOrNull(index), { editing = null }, {
            editing = null
            deleting = index
        }) {
            editing = null
            replace(index, it)
        }
    }
    deleting?.let { index ->
        TvConfirm("$label\n${entries[index]}", stringResource(R.string.p_delete)) {
            deleting = null
            if (it) replace(index, null)
        }
    }
    return buildList {
        add(TvItem("add", stringResource(R.string.wifi_add), "$label · ${entries.size}/$WIFI_LIST_LIMIT",
            available = enabled, locked = !policy.enabled || entries.size >= WIFI_LIST_LIMIT) { editing = entries.size })
        entries.forEachIndexed { index, entry ->
            add(TvItem("entry:$index", entry, available = enabled, locked = !policy.enabled) { editing = index })
        }
    }
}

// Limit the IME to one short identifier. Nothing about the entry goes into a
// navigation key, saved state or a diagnostic message.
@Composable
private fun TvWifiEntry(
    bssid: Boolean, original: String?, cancel: () -> Unit, delete: () -> Unit, save: (String) -> Unit,
) {
    var value by remember { mutableStateOf(original.orEmpty()) }
    val valid = if (bssid) validWifiBssid(value) else validWifiSsid(value)
    val focus = remember { FocusRequester() }
    Dialog(onDismissRequest = cancel) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Surface(Modifier.tvDebugInput(cancel = cancel).windowInsetsPadding(tvWindowInsets()),
                shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value, {
                        if (it.length <= (if (bssid) 17 else 32) && it.none(Char::isISOControl)) value = it
                    }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                        label = { Text(if (bssid) "BSSID" else "SSID") }, shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        isError = value.isNotEmpty() && !valid, supportingText = {
                            if (!valid) Text(stringResource(if (bssid) R.string.wifi_invalid_bssid else R.string.wifi_invalid_ssid))
                        })
                    TvButton(TvItem("save", stringResource(R.string.p_save), locked = !valid || value == original) {
                        save(value)
                    }, allowHold = false)
                    TvButton(TvItem("cancel", stringResource(android.R.string.cancel), click = cancel), allowHold = false)
                    if (original != null) TvButton(TvItem("delete", stringResource(R.string.p_delete), click = delete),
                        allowHold = false)
                }
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        }
    }
}

private fun Context.tvAmounts(amount: UsageBytes) =
    getString(R.string.upload) + " " + Formatter.formatShortFileSize(this, amount.up) + "   ·   " +
        getString(R.string.download) + " " + Formatter.formatShortFileSize(this, amount.down)

private val UsagePeriod.title: Int
    get() = when (this) {
        UsagePeriod.DAY -> R.string.usage_day
        UsagePeriod.WEEK -> R.string.usage_week
        UsagePeriod.MONTH -> R.string.usage_month
    }

internal class TvUsageRange(val days: List<Int>, val bars: List<UsageBytes>, val total: UsageBytes)

internal fun UsageHistory.tvRange(today: Int, period: UsagePeriod, offset: Int): TvUsageRange? {
    val days = period.days(today, offset)
    return try {
        val bars = bars(days)
        TvUsageRange(days, bars, bars.fold(UsageBytes(), UsageBytes::plus))
    } catch (_: ArithmeticException) { null }
}

private fun Context.tvDates(days: List<Int>): String {
    fun date(day: Int) = GregorianCalendar(day / 10000, day / 100 % 100 - 1, day % 100, 12, 0).timeInMillis
    return DateUtils.formatDateRange(this, date(days.first()), date(days.last()),
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH or
            if (days.size > 7) DateUtils.FORMAT_NO_MONTH_DAY else 0)
}

private fun tvHour(hour: Int) = hour.toString().padStart(2, '0') + ":00"

@Composable
private fun TvUsageChart(range: TvUsageRange) {
    val colors = MaterialTheme.colorScheme
    val bars = range.bars
    val maximum = remember(range) { bars.maxOf { maxOf(it.up, it.down) }.coerceAtLeast(1) }
    Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp), color = colors.surfaceContainer,
        shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.upload), color = colors.onSurfaceVariant)
                Text(stringResource(R.string.download), color = colors.primary)
            }
            Canvas(Modifier.fillMaxWidth().height(80.dp).padding(vertical = 4.dp)) {
                val slot = size.width / bars.size
                val width = minOf(slot * .36f, 16.dp.toPx())
                bars.forEachIndexed { index, amount ->
                    val center = (index + .5f) * slot
                    for (upload in listOf(true, false)) {
                        val bytes = if (upload) amount.up else amount.down
                        val height = (size.height * (bytes.toDouble() / maximum)).toFloat().coerceAtLeast(1f)
                        val x = center + if (upload) -width * 1.1f else width * .1f
                        val color = if (upload) colors.onSurfaceVariant else colors.primary
                        drawRoundRect(if (bytes == 0L) colors.outlineVariant else color, Offset(x, size.height - height),
                            Size(width, height), CornerRadius(minOf(height, width) / 2))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (index in listOf(0, bars.size / 2, bars.lastIndex)) {
                    val label = if (range.days.size == 1) tvHour(index) else (range.days[index] % 100).toString()
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun HomeActivity.TvUsage(nav: TvNavigation, period: UsagePeriod?) {
    val app = applicationContext
    val scope = rememberCoroutineScope()
    val ui = remember { UsageUi() }
    val refresh = remember { Channel<Unit>(Channel.CONFLATED) }
    var today by remember { mutableIntStateOf(GregorianCalendar().usageDay()) }
    var offset by remember { mutableIntStateOf(0) }
    val request = nav.request
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    var confirm by remember(request, state.notice, resumed) { mutableStateOf(false) }
    InspectWhileVisible(ui) {
        val store = withContext(Dispatchers.IO) { UsageFile(app.noBackupFilesDir) }
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(store.file.parent!!, FileObserver.MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == store.file.name) refresh.trySend(Unit)
            }
        }
        observer.startWatching()
        try {
            while (currentCoroutineContext().isActive) {
                ui.reload { store.read() }
                val now = GregorianCalendar()
                today = now.usageDay()
                now.add(Calendar.DATE, 1)
                now.set(Calendar.HOUR_OF_DAY, 0)
                now.set(Calendar.MINUTE, 0)
                now.set(Calendar.SECOND, 0)
                withTimeoutOrNull((now.timeInMillis - System.currentTimeMillis()).coerceAtLeast(1000L)) {
                    refresh.receive()
                }
            }
        } finally { observer.stopWatching() }
    }
    fun save(change: UsageFile.() -> UsageHistory) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ui.save { UsageFile(app.noBackupFilesDir).change() }
        }
    }
    val data = ui.history
    if (data == null && !ui.failed) return TvLoading()
    val rows = mutableListOf<TvItem>()
    var chart: (@Composable () -> Unit)? = null
    if (ui.failed) rows += TvItem("retry", stringResource(R.string.net_retry), stringResource(R.string.usage_error)) {
        refresh.trySend(Unit)
    }
    if (period != null && data != null) {
        val range = remember(data, today, offset) { data.tvRange(today, period, offset) }
        val oldest = remember(data, today) { data.hours.keys.minOrNull()?.div(100) ?: today }
        val days = range?.days ?: period.days(today, offset)
        val dates = remember(days) { tvDates(days) }
        val info = rememberTvInfo(days)
        val amounts = when (range?.total) {
            null -> stringResource(R.string.usage_error)
            UsageBytes() -> stringResource(R.string.usage_empty)
            else -> tvAmounts(range.total)
        }
        val title = stringResource(R.string.usage_chart_total) + " · " + dates
        rows += TvItem("total", title, amounts, longClick = { info("$title\n$amounts") }) { info("$title\n$amounts") }
        rows += TvItem("previous", stringResource(R.string.usage_previous),
            locked = days.first() <= oldest) { offset++ }
        rows += TvItem("next", stringResource(R.string.usage_next), locked = offset <= 0) {
            offset = (offset - 1).coerceAtLeast(0)
        }
        if (range != null && range.total != UsageBytes()) {
            chart = { TvUsageChart(range) }
            range.bars.forEachIndexed { index, amount ->
                val label = if (days.size == 1) tvHour(index) else tvDates(listOf(days[index]))
                val detail = tvAmounts(amount)
                val show = { info("$label\n$detail") }
                rows += TvItem("bar:$index", label, detail, longClick = show, click = show)
            }
        }
    } else if (period == null) {
        if (data != null) {
            for (choice in UsagePeriod.entries) {
                val range = remember(data, today, choice) { data.tvRange(today, choice, 0) }
                rows += TvItem(choice.name, stringResource(choice.title),
                    range?.let { tvAmounts(it.total) } ?: stringResource(R.string.usage_error)) {
                    nav.settingsOpen("usage/${choice.name}")
                }
            }
            rows += TvItem("record", stringResource(R.string.usage_record), stringResource(R.string.usage_local),
                selected = data.recording, available = !ui.saving) { save { recording(!data.recording) } }
        }
        if (state.running) rows += TvItem("session", stringResource(R.string.session_usage)) {
            if (state.running) nav.settingsOpen("usage/session")
        }
        rows += TvItem("clear", stringResource(R.string.usage_clear),
            available = !ui.saving, locked = !ui.failed && data?.hours.isNullOrEmpty()) { confirm = true }
    }
    TvList(nav, rows, preferSelection = false, rememberPosition = data != null,
        animateChanges = period == null && data != null, header = chart)
    if (confirm) TvConfirm(stringResource(R.string.usage_confirm), stringResource(R.string.usage_clear)) {
        confirm = false
        if (it && canConfirmTvEdit(nav, request)) save { clear() }
    }
}

// Keep the snapshot generation across Binder pages; never combine two rankings.
internal class TvRanking(val enabled: Boolean, val rows: List<JSONObject>)

internal suspend fun tvReadRanking(group: String, query: suspend (JSONObject) -> JSONObject): TvRanking? {
    val args = JSONObject().put("action", "query").put("group", group)
    val rows = mutableListOf<JSONObject>()
    var generation: Long? = null
    var total: Int? = null
    while (true) {
        val page = query(args)
        if (page.has("error") || !page.has("enabled")) return null
        if (!page.optBoolean("enabled")) return TvRanking(false, emptyList())
        val version = page.optLong("generation")
        val size = page.optInt("total", -1)
        if (version <= 0 || size < 0 || generation != null && (version != generation || size != total)) return null
        val batch = page.optJSONArray("rows") ?: return null
        for (index in 0 until batch.length()) {
            val row = batch.optJSONObject(index) ?: return null
            if (row.optInt("rank") != rows.size + 1) return null
            rows.add(row)
        }
        if (rows.size > size || page.optInt("next", -1) != rows.size) return null
        if (rows.size == size) return TvRanking(true, rows)
        if (batch.length() == 0) return null
        generation = version
        total = size
        args.put("generation", version).put("offset", rows.size)
    }
}

private const val TV_RANK_PAGE = 16

@Composable
private fun HomeActivity.TvSessionUsage(nav: TvNavigation, session: Long) {
    val resumed = lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    if (!resumed) return
    val scope = rememberCoroutineScope()
    var group by remember { mutableStateOf("app") }
    var index by remember(group) { mutableIntStateOf(0) }
    var ranking by remember(group) { mutableStateOf<TvRanking?>(null) }
    var recording by remember { mutableStateOf<Boolean?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val request = nav.request
    var confirm by remember(recording, request, state.notice) { mutableStateOf<Boolean?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val selected = group
    fun active() = state.running && state.sessionId == session && lifecycle.currentState == Lifecycle.State.RESUMED
    LaunchedEffect(selected, busy, retry) {
        while (active() && !busy && group == selected) {
            val result = withContext(Dispatchers.Default) {
                tvReadRanking(selected) { proxy.inspect(SESSION_USAGE, it) }
            }
            if (!active() || busy || group != selected) break
            ranking = result
            failed = result == null
            // Keep a known stop action available even if a later page failed.
            // A refresh with unchanged status must not dismiss the consent text.
            if (result != null) recording = result.enabled
            delay(4000)
        }
    }
    fun change(start: Boolean) {
        if (busy || !active() || !canConfirmTvEdit(nav, request) || recording != !start) return
        busy = true
        failed = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val reply = proxy.inspect(SESSION_USAGE, JSONObject().put("action", if (start) "start" else "stop"))
                if (!active()) return@launch
                if (reply.has("error") || !reply.has("enabled") || reply.optBoolean("enabled") != start)
                    state.error = R.string.inspect_failed
                else recording = start
                ranking = null
                if (!start) group = "app"
                retry++
            } finally { busy = false }
        }
    }
    val data = ranking
    // Once known, keep the switch and group buttons attached while the
    // ranking reloads. Changing groups should not replace the whole list.
    val loading = data == null && !failed
    if (loading && recording == null) return TvLoading()
    val rows = mutableListOf<TvItem>()
    if (failed) rows += TvItem("retry", stringResource(R.string.inspect_refresh),
        stringResource(R.string.inspect_failed)) { retry++ }
    recording?.let { enabled ->
        rows += TvItem("record", stringResource(R.string.session_usage_record),
            if (!enabled) stringResource(R.string.session_usage_notice) else null,
            selected = enabled, available = !busy && !loading,
            locked = !enabled && failed && data == null) { confirm = !enabled }
        if (enabled && !failed && !busy) {
            for ((id, label) in listOf("app" to R.string.session_usage_app,
                "domain" to R.string.session_usage_domain, "node" to R.string.session_usage_node)) {
                rows += TvItem(id, stringResource(label),
                    if (id == group && data?.rows?.isEmpty() == true) stringResource(R.string.inspect_empty) else null,
                    selected = group == id) { group = id }
            }
        }
        if (enabled && data != null && !busy) {
            val last = (data.rows.size - 1).coerceAtLeast(0) / TV_RANK_PAGE
            val page = index.coerceAtMost(last)
            if (last > 0) {
                val position = "${page + 1} / ${last + 1}"
                rows += TvItem("prev", stringResource(R.string.inspect_prev), position, locked = page <= 0) {
                    index = page - 1
                }
                rows += TvItem("next", stringResource(R.string.inspect_next), position, locked = page >= last) {
                    index = page + 1
                }
            }
            val percent = remember { NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 } }
            val info = rememberTvInfo(session, group, page)
            for (row in data.rows.drop(page * TV_RANK_PAGE).take(TV_RANK_PAGE)) {
                val name = row.optString("name").ifEmpty { getString(R.string.session_usage_unknown) }
                val rank = row.optInt("rank")
                val title = "#$rank  $name"
                val detail = percent.format(row.optDouble("share", 0.0)) + "   ·   " +
                    tvAmounts(UsageBytes(row.optLong("up"), row.optLong("down")))
                val show = { info("$title\n$detail") }
                rows += TvItem("rank:$rank", title, detail, longClick = show, click = show)
            }
        }
    }
    TvList(nav, rows, preferSelection = false, rememberPosition = !failed, animateChanges = true)
    confirm?.let { start ->
        TvConfirm(stringResource(if (start) R.string.session_usage_notice else R.string.session_usage_confirm),
            stringResource(if (start) R.string.session_usage_record else R.string.session_usage_stop)) {
            confirm = null
            if (it) change(start)
        }
    }
}
