package app.yoshisumi.kakushi

import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

private val profileRef = Regex("[0-9a-f]{64}")
internal const val REMOTE_PROFILE_PAGE = 128

internal fun validRemoteProfileName(value: String) = value == cleanProfileName(value) &&
    controlLabel(value) == value && value != "[…]" && value !in setOf(".", "..") &&
    value.toByteArray().decodeToString() == value

internal fun validRemoteSubscription(value: String) = value.length in 1..8192 &&
    value == value.trim() && value.none { it.isISOControl() } && subscriptionHost(value) != null

internal fun remoteProfileText(file: File): String {
    controlCheck(file.length() in 1L..EDIT_LIMIT.toLong(), "invalid")
    val text = file.readBytes().decodeToString(throwOnInvalidSequence = true)
    controlCheck(text.withinEditorLines() && '\u0000' !in text && text.isNotBlank(), "invalid")
    return text
}

// No paths, service identifiers, source URLs or raw revisions in the catalogue.
internal class RemoteProfileList(
    val rows: List<ProfileInfo>, val idle: Boolean, generation: Long, lastSession: Long,
) {
    val view = controlRef("profiles", idle.toString(), generation.toString(), lastSession.toString(),
        rows.joinToString("") { it.controlId() + if (it.active) "1" else "0" })

    fun page(offset: Int): JSONObject {
        controlCheck(offset == 0 || offset in rows.indices, "invalid")
        val result = JSONArray()
        for (p in rows.asSequence().drop(offset).take(REMOTE_PROFILE_PAGE)) {
            result.put(JSONObject().put("id", p.controlId()).put("name", controlLabel(p.name))
                .put("active", p.active).put("subscription", p.host != null)
                .put("encrypted", p.encrypted).put("composite", p.composited)
                .put("edited", p.edited).put("minutes", p.minutes).put("bytes", p.bytes))
        }
        return JSONObject().put("view", view).put("idle", idle).put("total", rows.size).put("rows", result)
    }
}

internal class RemoteProfileRequest(val op: String, args: JSONObject, val input: File?) {
    val append = op == "profiles.add" || op == "profiles.subscribe"
    val listing = op == "profiles.list"
    val view = args.opt("view") as? String
    val target = args.opt("id") as? String
    val name = args.opt("name") as? String
    val minutes = args.opt("minutes") as? Int
    val offset = args.opt("offset") as? Int ?: 0
    private val backupIds: List<String>?
    val backupResources: Boolean

    init {
        val fields = when (op) {
            "profiles.list" -> if (args.length() == 0) emptyList() else listOf("view", "offset")
            "profiles.add" -> listOf("name")
            "profiles.subscribe" -> emptyList()
            "profiles.restore" -> listOf("view")
            "profiles.backup" -> if (args.length() == 1) listOf("view") else listOf("view", "ids", "resources")
            "profiles.properties" -> listOf("view", "id", "name", "minutes")
            "profiles.read", "profiles.write", "profiles.select", "profiles.delete",
            "profiles.update" -> listOf("view", "id")
            else -> throw DeviceControlFailure("invalid")
        }
        controlCheck(args.length() == fields.size && fields.all {
            when (it) {
                "view" -> view != null && profileRef.matches(view)
                "id" -> target != null && profileRef.matches(target)
                "name" -> name != null && validRemoteProfileName(name)
                "minutes" -> minutes != null && (minutes == 0 || minutes in 15..525600)
                "offset" -> offset > 0 && offset % REMOTE_PROFILE_PAGE == 0
                "ids" -> args.opt("ids") is JSONArray
                "resources" -> args.opt("resources") is Boolean
                else -> false
            }
        }, "invalid")
        controlCheck((input != null) == (append || op == "profiles.write" || op == "profiles.restore"), "invalid")
        backupResources = args.opt("resources") as? Boolean ?: true
        backupIds = args.optJSONArray("ids")?.let { ids ->
            controlCheck(ids.length() in 1..MAX_PROFILES, "invalid")
            val seen = HashSet<String>()
            List(ids.length()) { index ->
                val id = ids.opt(index) as? String ?: throw DeviceControlFailure("invalid")
                controlCheck(profileRef.matches(id) && seen.add(id), "invalid")
                id
            }
        }
    }

    fun backupRows(list: RemoteProfileList): List<ProfileInfo> {
        controlCheck(op == "profiles.backup", "invalid")
        controlCheck(list.idle, "busy")
        controlCheck(view == list.view)
        val ids = backupIds ?: return list.rows.also { controlCheck(it.size in 1..MAX_PROFILES, "invalid") }
        val current = list.rows.associateBy { it.controlId() }
        return ids.map { current[it] ?: throw DeviceControlFailure("stale") }
    }

    fun resolve(list: RemoteProfileList): ProfileInfo? {
        if (op == "profiles.backup") {
            backupRows(list)
            return null
        }
        controlCheck(list.idle || append || listing, "busy")
        if (view != null) controlCheck(view == list.view)
        if (target == null) return null
        val p = list.rows.singleOrNull { it.controlId() == target } ?: throw DeviceControlFailure("stale")
        controlCheck(!p.encrypted || op in listOf("profiles.delete", "profiles.properties"), "local")
        if (op == "profiles.update") controlCheck(p.host != null && !p.composited, "invalid")
        if (op == "profiles.properties") controlCheck(minutes == 0 || p.host != null && !p.encrypted, "invalid")
        if (op == "profiles.read" || op == "profiles.write")
            controlCheck(p.bytes in 1L..EDIT_LIMIT.toLong(), "local")
        return p
    }
}

internal fun ProfileStore.appendRemoteYaml(source: File, name: String, checkActive: () -> Unit) {
    source.inputStream().use { stream ->
        stage(stream, true, false, checkActive) {
            installImport(ImportMode.ADD_ONLY, it, name, checkActive = checkActive)
        }
    }
}

// A blocking HTTPS read uses a different socket from the paired transport.
// Close it on service shutdown, revocation or timeout, not just on the next
// successful read. The child remains cancellable while the caller is blocked.
internal suspend fun <T> withRemoteDownload(block: (SubscriptionCancellation) -> T): T = coroutineScope {
    val cancellation = SubscriptionCancellation()
    val guard = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { cancellation.cancel() }
    }
    try {
        ensureActive()
        block(cancellation)
    } finally {
        guard.cancel()
    }
}

internal suspend fun KakushiApp.manageProfiles(
    op: String, args: JSONObject, input: File?, output: File, confirmCommit: () -> Unit,
): JSONObject {
    val request = RemoteProfileRequest(op, args, input)
    val state = proxy.state
    controlCheck(state.canEditSettings && (state.idle || request.append || request.listing), "busy")
    val idle = state.idle
    val generation = ProfileStore.selectionGeneration
    val reserve = !request.listing && op != "profiles.read"
    if (reserve) {
        state.importing = true
        if (request.append && state.running) state.appendSession = state.sessionId
    }
    try {
        return withContext(Dispatchers.IO) {
            val store = profileStore()
            val session = lastStartedSession()
            val checkActive = {
                ensureActive()
                if (!request.append) {
                    controlCheck(state.idle == idle && (idle || state.running), "busy")
                    controlCheck(generation == ProfileStore.selectionGeneration && session == lastStartedSession())
                    ensureActive() // lastStartedSession reads the cross-process phase file.
                }
            }
            checkActive()
            when (op) {
                "profiles.add" -> store.appendRemoteYaml(input!!, request.name!!, checkActive)
                "profiles.subscribe" -> {
                    controlCheck(input!!.length() in 1L..32768L, "invalid")
                    val url = input.readBytes().decodeToString(throwOnInvalidSequence = true)
                    controlCheck(validRemoteSubscription(url), "invalid")
                    withRemoteDownload { cancel ->
                        ProfileImporter(this@manageProfiles, ImportMode.ADD_ONLY)
                            .importSubscription(url, null, cancellation = cancel, checkActive = checkActive)
                    }
                }
                else -> {
                    val list = RemoteProfileList(store.displayOrder.load().rows, idle, generation, session)
                    if (op == "profiles.backup") {
                        val selected = request.backupRows(list)
                        checkActive()
                        store.writeBackup(output, selected, null, request.backupResources,
                            this@manageProfiles::generateComposite)
                        checkActive()
                        return@withContext JSONObject()
                    }
                    val p = request.resolve(list)
                    checkActive()
                    when (op) {
                        "profiles.list" -> return@withContext list.page(request.offset)
                        "profiles.read" -> {
                            val text = store.read(p!!, CONFIG)
                            checkActive()
                            controlCheck(text.withinEditorLines(), "local")
                            output.writeText(text)
                        }
                        "profiles.write" -> {
                            remoteProfileText(input!!)
                            input.inputStream().use { store.write(p!!, CONFIG, it, false, checkActive) }
                        }
                        "profiles.select" -> store.select(p!!, generation, checkActive)
                        "profiles.delete" -> store.delete(p!!, checkActive)
                        "profiles.properties" -> store.edit(p!!, request.name!!, request.minutes!!, checkActive)
                        "profiles.update" -> {
                            // Download outside the session lease. Only the final
                            // offline publication may modify this subscription.
                            val url = store.source(p!!)
                            val agent = profilePreferences.getString(AGENT_KEY, null)
                                ?.takeIf { it.isNotBlank() && validDownloadAgent(it) } ?: defaultAgent
                            // Keep per-buffer checks cheap; refreshOffline performs the disk-backed
                            // session check under the publication lock.
                            val checkJob = { ensureActive() }
                            withRemoteDownload { cancel ->
                                downloadProfile(url, agent, checkJob, cancel) { stream, usage ->
                                    store.stageLinks(stream, true, checkJob, replacing = p) {
                                        store.refreshOffline(p, it, url, usage, checkActive)
                                    }
                                }
                            }
                        }
                        "profiles.restore" -> return@withContext withBackupWork(noBackupFilesDir) {
                            val result = store.mergeBackup(input!!, it, beforePublish = confirmCommit, checkActive = checkActive)
                            controlCheck(result.count > 0, "invalid")
                            JSONObject().put("count", result.count)
                        }
                        else -> throw DeviceControlFailure("invalid")
                    }
                    if (reserve) {
                        // A JobScheduler failure must not report the committed change as rejected.
                        try { scheduleProfiles(store.list()) } catch (_: Exception) { }
                    }
                }
            }
            JSONObject()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: DeviceControlFailure) {
        throw e
    } catch (_: ProfileBusy) {
        throw DeviceControlFailure("busy")
    } catch (_: ProfileConflict) {
        throw DeviceControlFailure("stale")
    } catch (_: ProfileReferenced) {
        throw DeviceControlFailure("local")
    } catch (_: IllegalArgumentException) {
        throw DeviceControlFailure("invalid")
    } catch (_: Exception) {
        throw DeviceControlFailure("failed")
    } finally {
        if (reserve) {
            state.appendSession = null
            state.importing = false
            proxy.refreshProfile()
        }
    }
}
