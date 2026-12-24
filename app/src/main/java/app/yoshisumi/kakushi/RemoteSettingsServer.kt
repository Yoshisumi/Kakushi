package app.yoshisumi.kakushi

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.core.content.edit
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal const val REMOTE_GEO_LIMIT = 128 * 1024 * 1024
internal const val REMOTE_APP_PAGE = 64

internal class RemoteAccessApp(
    val rule: AccessPackage, val label: String, val installed: Long, val updated: Long,
) {
    val sortLabel = label.lowercase()
}

@Suppress("DEPRECATION")
private fun Context.installedForAccess(task: Job): List<RemoteAccessApp> {
    val pm = packageManager
    return pm.getInstalledPackages(PackageManager.GET_PERMISSIONS).mapNotNull { pkg ->
        task.ensureActive()
        val info = pkg.applicationInfo ?: return@mapNotNull null
        val name = info.packageName
        if (info.uid < 0 || info.uid == Process.myUid() || name == packageName || name.length > 255)
            return@mapNotNull null
        val rule = AccessPackage(name, info.uid, info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            info.uid < Process.FIRST_APPLICATION_UID || pkg.requestedPermissions?.contains(Manifest.permission.INTERNET) == true)
        val label = runCatching { controlLabel(info.loadLabel(pm).toString()) }.getOrDefault(name)
        RemoteAccessApp(rule, label, pkg.firstInstallTime, pkg.lastUpdateTime)
    }
}

// Bind every UID peer, including hidden apps and those on another page.
internal fun List<RemoteAccessApp>.accessIdentities(): String = sortedBy { it.rule.name }.joinToString(",") {
    "${it.rule.name}:${it.rule.uid}:${it.installed}:${it.updated}:${it.rule.system}:${it.rule.internet}"
}

internal fun NetworkSettings.remoteAccess(key: String, value: String, apps: List<AccessPackage>): NetworkSettings {
    val index = AccessIndex(apps)
    val next = when (key) {
        "mode" -> copy(mode = AccessMode.valueOf(value))
        "ALLOW", "DENY" -> editList(AccessMode.valueOf(key)) { saved ->
            val group = index.expand(listOf(value))
            rsRequire(group.isNotEmpty(), "stale")
            if (group.any { it in saved }) saved - group else saved + group
        }
        else -> rsInvalid()
    }
    rsRequire(next.mode != AccessMode.ALLOW || index.expand(next.allowPackages).isNotEmpty())
    return next
}

private fun KakushiApp.preferencesView(section: RemoteSection): JSONObject {
    val prefs = getSharedPreferences("appearance", Context.MODE_PRIVATE)
    return JSONObject().apply {
        when (section) {
            RemoteSection.LOOK -> {
                put("theme", listOf("system", "light", "dark")[appearance.theme])
                if (appearance.supportsDynamic) put("dynamic", appearance.dynamic)
                if (appearance.eligible) put("nothing", appearance.nothing)
                put("nodeColumns", readNodeColumns(prefs.all).toString())
                put("hideFailedNodes", prefs.getBoolean("hideFailedNodes", false))
                put("nodeOrder", NodeOrder.from(prefs.getString("nodeOrder", null)).value)
            }
            RemoteSection.WIDGETS -> {
                val selected = HomeMetric.decode(prefs.getString("home_widgets", null).orEmpty())
                for (metric in HomeMetric.entries) put(metric.id, metric in selected)
                put("order", selected.joinToString(",") { it.id })
            }
            RemoteSection.BOOT -> {
                put("boot", automationPreferences.getBoolean(BOOT, false))
                put("restore", automationPreferences.getBoolean(RESTORE_ONLY, true))
            }
            else -> rsInvalid()
        }
    }
}

// Appearance and automation use main-thread edits in the local UI too. Read,
// compare and apply without suspension so a local toggle cannot interleave.
private fun KakushiApp.changePreference(edit: RemoteEdit, view: JSONObject) {
    val field = edit.field ?: rsInvalid()
    val key = field.key
    rsRequire(view.has(key), "local")
    val value = edit.value
    if (view.opt(key) == value) return
    when (edit.section) {
        RemoteSection.LOOK -> when (key) {
            "theme" -> appearance.changeTheme(field.choices.indexOf(value as String))
            "nothing" -> appearance.changeNothing()
            "dynamic" -> appearance.changeDynamic()
            "nodeOrder" -> NodePreferences(getSharedPreferences("appearance", Context.MODE_PRIVATE))
                .sortBy(NodeOrder.from(value as String))
            "nodeColumns" -> getSharedPreferences("appearance", Context.MODE_PRIVATE)
                .edit { putInt(key, (value as String).toInt()) }
            "hideFailedNodes" -> getSharedPreferences("appearance", Context.MODE_PRIVATE)
                .edit { putBoolean(key, value as Boolean) }
            else -> rsInvalid()
        }
        RemoteSection.WIDGETS -> {
            val metric = HomeMetric.entries.single { it.id == key }
            val old = HomeMetric.decode(view.getString("order"))
            val next = if (value == true) old + metric else old - metric
            getSharedPreferences("appearance", Context.MODE_PRIVATE).edit {
                putString("home_widgets", next.joinToString(",") { it.id })
            }
        }
        RemoteSection.BOOT -> automationPreferences.edit {
            when (key) {
                "boot" -> { putBoolean(BOOT, value as Boolean); remove(BOOT_FAILURE) }
                "restore" -> putBoolean(RESTORE_ONLY, value as Boolean)
                else -> rsInvalid()
            }
        }
        else -> rsInvalid()
    }
}

private val Context.speedsFile get() = File(noBackupFilesDir, "traffic-notification")

private fun NetworkSettings.canEditProxy(api: Int, mixedPort: () -> Int) =
    useVpn && api >= 29 && mixedPort() in 1024..65535

internal fun NetworkSettings.remoteProxy(enabled: Boolean, api: Int, mixedPort: Int): NetworkSettings {
    rsRequire(canEditProxy(api) { mixedPort }, "local")
    return copy(systemProxy = enabled)
}

internal fun NetworkSettings.remoteNetworkView(api: Int, mixedPort: () -> Int): JSONObject = JSONObject().apply {
    // Capture methods and all elevation paths remain local. In particular a
    // disabled Root configuration cannot be reactivated through the TUN flag.
    if (!captureMode.requiresRoot) put("route", routeSystemTraffic)
    put("lan", bypassLan)
    put("hijack", dnsHijacking)
    if (useRoot) put("proxyRcsVoWifi", proxyRcsVoWifi)
    put("ipv6", ipv6)
    if (!captureMode.requiresRoot) {
        put("bypass", allowBypass)
        if (api >= 29) put("metered", metered)
    }
    if (canEditProxy(api, mixedPort)) put("proxy", systemProxy)
}

private fun Context.networkView(n: NetworkSettings): JSONObject = n.remoteNetworkView(Build.VERSION.SDK_INT) {
    readOverrides().optInt("mixed-port")
}.apply {
    if (Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        put("speed", speedsFile.isFile)
}

internal fun RemoteEdit.accessView(n: NetworkSettings, apps: List<RemoteAccessApp>): JSONObject {
    val index = AccessIndex(apps.map { it.rule })
    val allowed = index.expand(n.allowPackages)
    val denied = index.expand(n.denyPackages)
    val query = SearchTerms(search)
    val order = when (n.sort) {
        AccessSort.NAME -> compareBy<RemoteAccessApp> { it.sortLabel }
        AccessSort.PACKAGE -> compareBy<RemoteAccessApp> { it.rule.name }
        AccessSort.INSTALLED -> compareBy<RemoteAccessApp> { it.installed }
        AccessSort.UPDATED -> compareBy<RemoteAccessApp> { it.updated }
    }.thenBy { it.rule.name }
    val matches = apps.filter {
        it.rule.visible(n.showSystem, n.showOffline) && (query.isEmpty || query.matches(it.label, it.rule.name))
    }.sortedWith(if (n.reverse) order.reversed() else order)
    val rows = JSONArray()
    for (app in matches.drop(offset).take(REMOTE_APP_PAGE)) {
        val name = app.rule.name
        rows.put(JSONObject().put("package", name).put("label", app.label)
            .put("ALLOW", name in allowed).put("DENY", name in denied))
    }
    return JSONObject().put("mode", n.mode.name).put("sort", n.sort.name).put("system", n.showSystem)
        .put("offline", n.showOffline).put("reverse", n.reverse).put("apps", rows).put("total", matches.size)
        .put("ALLOW", allowed.size).put("DENY", denied.size)
}

private fun Context.diskView(edit: RemoteEdit, apps: List<RemoteAccessApp>): JSONObject = when (edit.section) {
    RemoteSection.NETWORK -> networkView(networkSettings())
    RemoteSection.ACCESS -> edit.accessView(networkSettings(), apps)
    RemoteSection.CORE -> coreFile().read().let {
        JSONObject().put("congestion", it.congestion).put("mtu", it.mtu).put("close", it.closeOnSwitch)
    }
    RemoteSection.WIFI -> {
        val routing = networkSettings()
        rsRequire(routing.routeSystemTraffic, "local")
        readWifiPolicy(routing.useVpn).let {
            JSONObject().put("enabled", it.enabled).put("connected", it.connected)
                .put("disconnected", it.disconnected).put("match", it.match).put("allow", it.allowList)
                .put("ssids", it.ssids.isNotEmpty()).put("bssids", it.bssids.isNotEmpty())
        }
    }
    else -> edit.section.publicOverrides(readOverrides())
}

private fun Context.writeDisk(
    edit: RemoteEdit, view: JSONObject, apps: List<RemoteAccessApp>, checkCurrent: () -> Unit,
) {
    val key = edit.field?.key ?: rsInvalid()
    val v = edit.value
    rsRequire(view.has(key), "local")
    when (edit.section) {
        RemoteSection.NETWORK, RemoteSection.ACCESS -> {
            if (key == "speed") {
                checkCurrent()
                if (v == true) speedsFile.createNewFile() else speedsFile.delete()
                check(speedsFile.isFile == v)
                return
            }
            val n = networkSettings()
            val next = when (key) {
                "route" -> {
                    rsRequire(!n.captureMode.requiresRoot, "local")
                    n.copy(routeSystemTraffic = v as Boolean).also {
                        connectionSettings().let { old ->
                            ConnectionSettings(it, old.core, old.overrides, old.wifi, old.speeds)
                                .checkBeforeStop(Process.myUid()) { name ->
                                    try { packageManager.getPackageUid(name, 0) }
                                    catch (_: PackageManager.NameNotFoundException) { null }
                                }
                        }
                    }
                }
                "lan" -> n.copy(bypassLan = v as Boolean)
                "hijack" -> n.copy(dnsHijacking = v as Boolean)
                "proxyRcsVoWifi" -> {
                    rsRequire(n.useRoot, "local")
                    n.copy(proxyRcsVoWifi = v as Boolean)
                }
                "ipv6" -> n.copy(ipv6 = v as Boolean)
                "bypass" -> n.copy(allowBypass = v as Boolean)
                "metered" -> n.copy(metered = v as Boolean)
                "proxy" -> n.remoteProxy(v as Boolean, Build.VERSION.SDK_INT, readOverrides().optInt("mixed-port"))
                "sort" -> n.copy(sort = AccessSort.valueOf(v as String))
                "system" -> n.copy(showSystem = v as Boolean)
                "offline" -> n.copy(showOffline = v as Boolean)
                "reverse" -> n.copy(reverse = v as Boolean)
                "mode", "ALLOW", "DENY" -> {
                    if (key != "mode") {
                        val rows = view.getJSONArray("apps")
                        rsRequire((0 until rows.length()).any { rows.getJSONObject(it).getString("package") == v }, "stale")
                    }
                    n.remoteAccess(key, v as String, apps.map { it.rule })
                }
                else -> rsInvalid()
            }
            checkCurrent()
            if (next != n) networkFile().write(next)
        }
        RemoteSection.CORE -> coreFile().update { old ->
            checkCurrent()
            when (key) {
                "mtu" -> old.copy(mtu = v as Int)
                "close" -> old.copy(closeOnSwitch = v as Boolean)
                "congestion" -> old.copy(congestion = v as String)
                else -> rsInvalid()
            }
        }
        RemoteSection.WIFI -> {
            val routing = networkSettings()
            rsRequire(routing.routeSystemTraffic, "local")
            val old = readWifiPolicy(routing.useVpn)
            val next = when (key) {
                "enabled" -> old.copy(enabled = v as Boolean)
                "connected" -> old.copy(connected = v as Boolean)
                "disconnected" -> old.copy(disconnected = v as Boolean)
                "match" -> old.copy(match = v as Boolean)
                "allow" -> old.copy(allowList = v as Boolean)
                "ssids" -> old.copy(ssids = (v as List<*>).map { it as String })
                "bssids" -> old.copy(bssids = (v as List<*>).map { it as String })
                else -> rsInvalid()
            }
            rsRequire(next.valid())
            checkCurrent()
            writeWifiPolicy(next, routing.useVpn)
        }
        else -> {
            val next = edit.mergeOverrides(readOverrides(), networkSettings())
            checkCurrent()
            writeOverrides(next)
        }
    }
}

internal fun RemoteEdit.reply(view: JSONObject, vararg context: String): JSONObject {
    val stamp = controlRef("settings", section.name, offset.toString(), search, view.toString(), *context)
    rsRequire(version == null || version == stamp, "stale")
    return JSONObject().put("version", stamp).put("values", view)
}

// A start followed by a stop can leave the dashboard idle again during a
// long native check. Compare the last live session again inside the commit.
private fun KakushiApp.sessionStamp(session: ProfileEditSession): Long =
    if (session.online) proxy.state.sessionId else lastStartedSession()

// ProfileStore.changes also advances on an idle service rebind. Only use it
// inside one preview/commit transaction. setExtraRules rotates the profile
// revision on every save, including replacements with the same rule count.
internal fun RemoteEdit.rulesReply(
    active: ProfileInfo, count: Int, online: Boolean, stamp: Long, settingsVersion: Long,
): JSONObject {
    val view = JSONObject().put("profile", controlLabel(active.name)).put("extra", count)
    return reply(view, active.controlId(), ProfileStore.selectionGeneration.toString(),
        settingsVersion.toString(), online.toString(), stamp.toString())
}

private fun KakushiApp.editRules(edit: RemoteEdit, session: ProfileEditSession, task: Job): JSONObject {
    val store = profileStore()
    val stamp = sessionStamp(session)
    val generation = ProfileStore.changes.value
    val (profile, response) = store.snapshot {
        session.checkCurrent()
        val active = store.list().singleOrNull { it.active } ?: throw DeviceControlFailure("local")
        rsRequire(!active.encrypted, "local")
        active to edit.rulesReply(active, store.extraRules(active).size, session.online, stamp, routingWrites.changes.value)
    }
    if (edit.field == null) return response
    val rules = (edit.value as List<*>).map { it as String }
    task.ensureActive()
    if (rules.isNotEmpty()) rsRequire(!previewProfile(profile, rules).has("error"))
    task.ensureActive()
    session.checkCurrent()
    store.setExtraRules(profile, rules, session) {
        task.isActive && generation == ProfileStore.changes.value && sessionStamp(session) == stamp
    }
    return JSONObject()
}

// The upload belongs to serveRemote's live lease. Offline installs can consume
// it directly. Online installs require a direct child of the private base;
// transfer ownership by rename into ProfileStaging's leased root-level slot.
internal fun <T> withRemoteGeoInput(base: File, input: File, online: Boolean, block: (File) -> T): T {
    val root = base.canonicalFile
    val work = input.parentFile ?: rsInvalid()
    val lease = File(work, ".lease")
    rsRequire(input.name == "input" && work.parentFile == root &&
        work.name.matches(Regex("""\.backup-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}""")) &&
        work.canonicalFile == work && lease.canonicalFile == lease && lease.isFile &&
        input.canonicalFile == input && input.isFile && input.length() in 1L..REMOTE_GEO_LIMIT.toLong())
    if (!online) return block(input)
    return ProfileStaging.withOperation(root) { id ->
        val staged = File(root, ".composite-$id")
        check(staged.canonicalFile == staged && staged.createNewFile())
        check(input.renameTo(staged))
        block(staged)
    }
}

internal fun RemoteEdit.geoReply(geo: GeoResources, online: Boolean, stamp: Long): JSONObject {
    val view = JSONObject().put("profile", controlLabel(geo.profile.name))
    for (name in geoFiles) {
        val file = geo.installed[name]
        view.put(name, if (file == null) JSONObject.NULL else
            JSONObject().put("size", file.bytes).put("time", file.modified)
                .put("cached", file.cached || file.global).apply { if (file.global) put("global", true) })
    }
    // Pin the actual winning alias even if another database has identical
    // metadata. The transport only exposes the three logical database names.
    return reply(view, geo.profile.controlId(), geo.generation.toString(), stamp.toString(), online.toString(),
        *geoFiles.map { geo.installed[it]?.name.orEmpty() }.toTypedArray())
}

private suspend fun KakushiApp.resourceAction(
    edit: RemoteEdit, session: ProfileEditSession, input: File?, confirmCommit: () -> Unit,
) =
    withContext(Dispatchers.IO) {
        val store = profileStore()
        val geo = store.geoResources() ?: throw DeviceControlFailure("local")
        session.checkCurrent()
        val stamp = sessionStamp(session)
        val response = edit.geoReply(geo, session.online, stamp)
        if (input == null) return@withContext response
        val request = geo.request(edit.field?.key ?: rsInvalid(), session)
        val task = currentCoroutineContext()
        task.ensureActive()
        withRemoteGeoInput(noBackupFilesDir, input, session.online) { staged ->
            task.ensureActive()
            java.io.RandomAccessFile(staged, "rw").use { it.fd.sync() }
            task.ensureActive()
            val result = ProfileBridge.query("verifyGeo", JSONObject()
                .put("directory", staged.path).put("operation", request.name))
            rsRequire(!result.has("error"))
            task.ensureActive()
            session.checkCurrent()
            confirmCommit()
            task.ensureActive()
            request.install(store, staged) {
                task.ensureActive()
                rsRequire(sessionStamp(session) == stamp, "stale")
            }
            JSONObject()
        }
    }

private suspend fun KakushiApp.diskAction(edit: RemoteEdit, session: ProfileEditSession): JSONObject {
    val task = currentCoroutineContext()
    val action = {
        // SettingsQueue is app-owned. Don't let cancelled requests commit after
        // the peer has gone away or rejection poison a later foreground start.
        runCatching {
            task.ensureActive()
            if (edit.section == RemoteSection.RULES) return@runCatching editRules(edit, session, task.job)
            val apps = if (edit.section == RemoteSection.ACCESS) installedForAccess(task.job) else emptyList()
            val identities = apps.accessIdentities()
            task.ensureActive()
            profileStore().snapshot {
                session.checkCurrent()
                val view = diskView(edit, apps)
                val stamp = sessionStamp(session)
                val response = edit.reply(view, routingWrites.changes.value.toString(), identities,
                    ProfileStore.selectionGeneration.toString(), session.online.toString(), stamp.toString())
                if (edit.field == null) response else {
                    task.ensureActive()
                    session.checkCurrent()
                    writeDisk(edit, view, apps) {
                        task.ensureActive()
                        session.checkCurrent()
                        rsRequire(sessionStamp(session) == stamp, "stale")
                    }
                    JSONObject()
                }
            }
        }
    }
    if (edit.field == null) return routingWrites.read(action).await().getOrThrow()
    val result = routingWrites.submit(action)
    result.invokeOnCompletion {
        if (edit.section.isOverride) overrideQueue.refresh(::readOverrides)
        if (edit.section == RemoteSection.NETWORK || edit.section == RemoteSection.ACCESS)
            NetworkEditor.update(this)
    }
    return result.await().getOrThrow()
}

// Only the transport can provide input, a private temporary upload. No path
// or content URI is accepted over the wire.
internal suspend fun KakushiApp.manageSettings(
    op: String, args: JSONObject, input: File?, confirmCommit: () -> Unit,
): JSONObject {
    try {
        currentCoroutineContext().ensureActive()
        val edit = remoteEdit(op, args, input != null)
        val state = proxy.state
        val session = ProfileEditSession.capture(state) ?: throw DeviceControlFailure("busy")
        val result = when {
            edit.section.preference -> {
                val view = preferencesView(edit.section)
                val response = edit.reply(view)
                if (edit.field == null) response else {
                    currentCoroutineContext().ensureActive()
                    session.checkCurrent()
                    changePreference(edit, view)
                    JSONObject()
                }
            }
            edit.section == RemoteSection.GEO -> resourceAction(edit, session, input, confirmCommit)
            else -> diskAction(edit, session)
        }
        val applied = state.appliedSettings
        val pending = session.online && withContext(Dispatchers.IO) {
            runCatching {
                val store = profileStore()
                store.snapshot { connectionSettings().stamp(store.launchInputs(), Build.VERSION.SDK_INT) != applied }
            }.getOrDefault(true)
        }
        return result.put("restart", pending)
    } catch (e: CancellationException) {
        throw e
    } catch (e: DeviceControlFailure) {
        throw e
    } catch (_: ProfileBusy) {
        throw DeviceControlFailure("busy")
    } catch (_: ProfileConflict) {
        throw DeviceControlFailure("stale")
    } catch (_: CoreFailure) {
        throw DeviceControlFailure("local")
    } catch (_: Exception) {
        throw DeviceControlFailure("failed")
    }
}
