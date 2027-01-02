package app.yoshisumi.kakushi

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

internal const val CONFIG = "config.yaml"
internal const val YAML_LIMIT = 16 * 1024 * 1024
internal const val EDIT_LIMIT = 512 * 1024
internal class EditorTooLarge : IllegalArgumentException()
private const val LEGACY = "legacy"
private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
private val incomingProfile = Regex("""\.incoming-${uuid.pattern}\.tmp""")
private fun newId() = UUID.randomUUID().toString()
private const val AGE_BEGIN = "-----BEGIN AGE ENCRYPTED FILE-----"
internal class EncryptedProfile : IllegalArgumentException()

// Recognize 0.3.2 profiles before migration or a background refresh. Keep the
// original bytes available for export, including binary age files.
internal fun File.isEncryptedProfile(): Boolean = inputStream().use { input ->
    val prefix = ByteArray(AGE_BEGIN.length)
    var size = 0
    while (size < prefix.size) {
        val count = input.read(prefix, size, prefix.size - size)
        if (count < 0) break
        size += count
    }
    val header = prefix.decodeToString(0, size)
    header == AGE_BEGIN || header.startsWith("age-encryption.org/v1")
}

internal data class SubscriptionUsage(val upload: Long, val download: Long, val total: Long, val expires: Long)

internal fun parseUsage(header: String?): SubscriptionUsage? {
    val fields = header?.split(';')?.mapNotNull {
        val key = it.substringBefore('=').trim().lowercase()
        val value = it.substringAfter('=', "").trim().toLongOrNull() ?: return@mapNotNull null
        if (value < 0) null else key to value
    }?.toMap() ?: return null
    if (fields.keys.none { it in setOf("upload", "download", "total", "expire") }) return null
    return SubscriptionUsage(fields["upload"] ?: 0, fields["download"] ?: 0, fields["total"] ?: 0,
        fields["expire"]?.takeIf { it <= Long.MAX_VALUE / 1000 }?.times(1000) ?: 0)
}

// Only non-secret fields leave the store. In particular, Compose, Intents and JobInfo
// never receive a persisted subscription URL.
internal data class ProfileInfo(
    val id: String, val name: String, val revision: String, val active: Boolean,
    val host: String?, val minutes: Int, val updated: Long, val bytes: Long,
    val usage: SubscriptionUsage?, val edited: Boolean, val composited: Boolean = false,
    val encrypted: Boolean = false,
) {
    fun due(now: Long) = !encrypted && host != null && minutes >= 15 &&
        (now < updated || now - updated >= minutes * 60_000L)
}

internal class ProfileConflict : Exception()
internal class ProfileBusy : Exception()
internal class ProfileReferenced : Exception()

internal fun cleanProfileName(raw: String): String =
    raw.trim().take(100).filterNot { it.isISOControl() }.takeUnless {
        it.isBlank() || "://" in it || '?' in it
    } ?: CONFIG

internal fun validLeaf(name: String) = name.isNotBlank() && !name.startsWith('.') &&
    name != "cache.db" && name.length <= 180 &&
    name.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun InputStream.copyBounded(out: FileOutputStream, limit: Int) = copyBounded(out, limit) {}

internal fun InputStream.copyBounded(out: FileOutputStream, limit: Int, checkActive: () -> Unit) {
    val buffer = ByteArray(32768)
    var total = 0L
    while (true) {
        checkActive()
        val count = read(buffer)
        checkActive()
        if (count < 0) break
        total += count
        require(total <= limit)
        out.write(buffer, 0, count)
    }
    require(total > 0)
}

// Reject binary files, captive portals and plain-text error messages before replacing a
// working subscription. Concord checks the converted candidate offline before
// publication; external provider contents are checked at connection time.
internal fun checkProfile(file: File) {
    require(file.length() in 1L..YAML_LIMIT.toLong())
    if (file.isEncryptedProfile()) throw EncryptedProfile()
    java.io.InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()).buffered().use { reader ->
        val block = CharArray(8192)
        var mapping = false
        var first = true
        while (true) {
            val n = reader.read(block)
            if (n < 0) break
            for (i in 0 until n) {
                val c = block[i]
                require(c != '\u0000')
                if (first && !c.isWhitespace() && c != '\uFEFF') {
                    require(c != '<')
                    first = false
                }
                if (c == ':') mapping = true
            }
        }
        require(mapping)
    }
}

private fun File.replace(beforePublish: () -> Unit = {}, write: (FileOutputStream) -> Unit) {
    val temp = File.createTempFile(".write-", null, parentFile)
    try {
        FileOutputStream(temp).use { write(it); it.fd.sync() }
        beforePublish()
        check(temp.renameTo(this))
    } finally {
        temp.delete()
    }
}

// Generated YAML can be 16 MiB. Compare a bounded block at a time so a
// reconnect with identical sources keeps the revision and any editing draft.
private fun sameYaml(a: File, b: File): Boolean {
    if (a.length() != b.length()) return false
    a.inputStream().use { left ->
        b.inputStream().use { right ->
            val x = ByteArray(32768)
            val y = ByteArray(x.size)
            while (true) {
                val n = left.read(x)
                if (n != right.read(y)) return false
                if (n < 0) return true
                if (!x.contentEquals(y)) return false
            }
        }
    }
}

internal enum class ProfileHistory { NONE, RESTORE, EXPORT }
internal enum class ImportMode { SELECT, ADD_ONLY }

internal class ProfileValidation(
    val subscription: Boolean, val resources: File? = null, val rules: List<String> = emptyList(),
    val overrides: JSONObject? = null,
)

// Metadata and staging files are siblings, never children, of the core's home.
// Keep the previous single-profile installation in place, including its providers.
internal class ProfileStore(
    baseDirectory: File, private val validate: (File, ProfileValidation) -> Unit = { _, _ -> },
    private val legacyName: () -> String,
) {
    private val base = baseDirectory.canonicalFile
    internal fun selectedKernel() = CoreFile(File(base, "core.properties")).read().kernel
    private val root = File(base, "profiles").apply {
        check((isDirectory || mkdirs() || isDirectory) && canonicalFile == this)
    }
    private val active = File(root, "active")
    private val lease = File(root, "session.lock")
    private val snapshotLease = File(root, "snapshot.lock")
    private val transaction = File(root, ".transaction")
    private val ready = File(transaction, "ready")
    val displayOrder get() = ProfileOrder(this, File(root, "display-order"))

    companion object {
        val changes = MutableStateFlow(0L)
        // Only the UI process changes the selected profile. Unlike cache
        // invalidations this counter must survive a service rebind unchanged.
        @Volatile internal var selectionGeneration = 0L
            private set
        private val monitor = Any()
        private val sessions = ConcurrentHashMap<File, FileLock>()
        private val snapshotGate = ReentrantLock(true)
        private var lockedRoot: File? = null
    }

    // :concord exits at the end of each session, releasing the kernel lock even on a
    // crash. The background job runs in the UI process, where Dashboard may be stale.
    fun beginSession() {
        if (sessions.containsKey(lease)) return
        if (snapshotGate.isHeldByCurrentThread) throw ProfileBusy()
        synchronized(sessions) {
            if (sessions.containsKey(lease)) return
            val channel = RandomAccessFile(lease, "rw").channel
            try { sessions[lease] = channel.lock() } catch (e: Exception) {
                channel.close()
                if (e is OverlappingFileLockException) throw ProfileBusy()
                throw e
            }
        }
    }

    // A JVM cannot take overlapping FileLocks, even via separate store instances.
    // Never hold the readers' monitor while waiting for the service to start.
    fun <T> snapshot(block: () -> T): T = snapshotGate.withLock {
        if (lockedRoot != null) {
            check(lockedRoot == root)
            return block()
        }
        RandomAccessFile(snapshotLease, "rw").channel.use { channel ->
            val lock = try { channel.lock() } catch (_: OverlappingFileLockException) { throw ProfileBusy() }
            try {
                lockedRoot = root
                synchronized(monitor) { recover() }
                block()
            } finally {
                lockedRoot = null
                lock.release()
            }
        }
    }

    // Individual profile reads need no startup lock. A killed writer leaves a marker;
    // acquire the lock outside the monitor and recheck before exposing its files.
    private fun <T> readState(block: () -> T): T {
        synchronized(monitor) {
            if (!ready.exists()) return block()
        }
        return snapshot { synchronized(monitor) { block() } }
    }

    // Keep both writer locks for the full snapshot. Read-only exports can do
    // expensive native work and file I/O without holding the readers' monitor.
    internal fun <T> exclusiveSnapshot(block: () -> T): T {
        if (snapshotGate.isHeldByCurrentThread) throw ProfileBusy()
        return synchronized(sessions) {
            if (sessions.containsKey(lease)) throw ProfileBusy()
            RandomAccessFile(lease, "rw").channel.use { channel ->
                val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    ?: throw ProfileBusy()
                try { snapshot(block) } finally {
                    lock.release()
                    changes.update { it + 1 }
                }
            }
        }
    }

    private fun <T> mutate(block: () -> T): T = exclusiveSnapshot { synchronized(monitor) { block() } }

    internal fun <T> exclusive(block: () -> T): T = mutate { block() }

    // Only publish changes to the saved profile. The service has copied its
    // inputs by the time it releases the startup snapshot. Nested reads are
    // fine, but a callback during backup must not publish a new revision.
    internal fun publishSnapshot(block: () -> Unit) = snapshot {
        if (Thread.holdsLock(sessions)) throw ProfileBusy()
        synchronized(monitor) { block() }
        changes.update { it + 1 }
    }

    private fun mutateSettings(profile: ProfileInfo, edit: ProfileEditSession?, block: () -> Unit) {
        if (edit == null || !edit.online) return mutate {
            edit?.checkCurrent()
            block()
        }
        if (snapshotGate.isHeldByCurrentThread) throw ProfileBusy()
        publishSnapshot {
            edit.checkCurrent()
            if (!profile.active || profile.id != currentId()) throw ProfileConflict()
            block()
        }
    }

    // Only while holding the session lease. An abrupt process exit may have
    // interrupted staging, even before the core was ready to read the copy.
    internal fun clearConcordStaging() {
        val parent = File(base, "concord")
        if (!parent.isDirectory || parent.canonicalFile != parent) return
        for (dir in parent.listFiles().orEmpty()) {
            if (dir.name != "mihomo" && !uuid.matches(dir.name)) continue
            if (dir.canonicalFile != dir || !dir.isDirectory) continue
            for (file in dir.listFiles().orEmpty()) {
                if (file.name != CONFIG && !file.name.startsWith(".staged-")) continue
                if (file.canonicalFile == file && file.isFile) file.delete()
            }
        }
    }

    private fun currentId(): String = if (!active.exists()) LEGACY else active.readText().also {
        require(it == LEGACY || uuid.matches(it))
    }

    private fun directory(id: String): File {
        require(id == LEGACY || uuid.matches(id))
        return if (id == LEGACY) File(base, "mihomo") else File(root, id)
    }

    fun current() = directory(currentId())

    // A missing active file can mean the last profile was moved to an
    // uncommitted removal. Only that case needs recovery before automation
    // decides whether to start the service; never block ordinary probes.
    fun hasActiveConfig(): Boolean = try {
        fun present() = File(current(), CONFIG).let { it.isFile && it.canonicalFile == it }
        present() || (ready.isFile && File(transaction, "selection").isFile && snapshot { present() })
    } catch (_: java.io.IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: ProfileBusy) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    private fun writeSelection(id: String, beforePublish: () -> Unit = {}) {
        active.replace(beforePublish) { it.write(id.encodeToByteArray()) }
    }

    private fun selectId(id: String, beforePublish: () -> Unit = {}) {
        writeSelection(id, beforePublish)
        selectionGeneration++
    }
    private fun meta(id: String) = File(root, "$id.properties")
    private fun properties(id: String) = Properties().apply {
        val source = meta(id)
        if (source.exists()) source.inputStream().use { load(it) }
    }

    private fun save(id: String, props: Properties, beforePublish: () -> Unit = {}) {
        props.setProperty("revision", newId())
        meta(id).replace(beforePublish) { props.store(it, null) }
    }

    private fun info(id: String, selected: String, committed: Properties? = null): ProfileInfo? {
        val config = File(directory(id), CONFIG)
        if (!config.isFile) return null
        val p = committed ?: properties(id)
        val name = p.getProperty("name") ?: if (id == LEGACY) legacyName() else CONFIG
        return ProfileInfo(id, cleanProfileName(name), p.getProperty("revision", ""), id == selected,
            p.getProperty("url")?.let(::subscriptionHost), p.getProperty("minutes")?.toIntOrNull() ?: 0,
            config.lastModified(), config.length(), parseUsage(p.getProperty("usage")),
            p.getProperty("edited").toBoolean(), p.containsKey("composite"),
            config.canonicalFile == config && config.isEncryptedProfile())
    }

    fun currentName(): String? = readState { currentId().let { info(it, it)?.name } }

    internal fun revision(id: String, revision: String): ProfileInfo = snapshot {
        info(id, currentId())?.takeIf { it.revision == revision } ?: throw ProfileConflict()
    }

    // Directory enumeration must not straddle a batch publication in another process.
    fun list(): List<ProfileInfo> = snapshot {
        check(!ready.exists())
        val selected = currentId()
        (listOf(LEGACY) + checkNotNull(root.list()).filter { uuid.matches(it) })
            .mapNotNull { info(it, selected) }
            .sortedWith(compareByDescending<ProfileInfo> { it.active }.thenBy { it.name.lowercase() })
    }

    private fun checked(profile: ProfileInfo): Properties {
        val p = properties(profile.id)
        if (p.getProperty("revision", "") != profile.revision || !File(directory(profile.id), CONFIG).isFile)
            throw ProfileConflict()
        return p
    }

    // Remote downloads do not require stopping a session; the service already
    // owns an in-memory config once it releases its startup snapshot.
    fun source(profile: ProfileInfo): String = readState {
        checkNotNull(checked(profile).getProperty("url"))
    }

    @JvmOverloads
    fun select(profile: ProfileInfo, generation: Long? = null, checkActive: () -> Unit = {}) = mutate {
        checked(profile)
        if (resolve(profile, CONFIG).isEncryptedProfile()) throw EncryptedProfile()
        selectId(profile.id) {
            checkActive()
            if (generation != null && generation != selectionGeneration) throw ProfileConflict()
        }
    }

    // Legacy profiles use "mihomo" here, just as in ConcordBackend.start.
    internal fun concordGeoHome(profile: ProfileInfo) = File(base, "concord/${directory(profile.id).name}")
    internal fun globalGeoStore() = GlobalGeoStore(base)

    // Android may expose the private directory through an alias. Create the
    // file under the canonical base; commit must still reject linked leaves.
    internal fun createGeoStaging(): File = File.createTempFile("geo-", ".tmp", base)

    internal fun installGeo(
        profile: ProfileInfo, name: String, staged: File, generation: Long? = null,
        expected: GeoFile? = null, checkActive: () -> Unit = {},
    ) = installGeo(profile, name, staged, generation, expected, null, checkActive)

    internal fun installGeo(picker: GeoRequest, staged: File, checkActive: () -> Unit) =
        installGeo(picker.resolve(this), picker.name, staged, picker.generation, picker.target, picker.edit, checkActive)

    private fun installGeo(
        profile: ProfileInfo, name: String, staged: File, generation: Long?,
        expected: GeoFile?, edit: ProfileEditSession?, checkActive: () -> Unit,
    ) = mutateSettings(profile, edit) {
        checkActive()
        if (edit?.online == true) {
            // Only a pinned picker result staged outside both profile trees.
            require(generation != null && name in geoFiles && staged.canonicalFile.parentFile == base)
        }
        val p = checked(profile)
        if (!profile.active || profile.id != currentId() ||
            generation != null && generation != selectionGeneration) throw ProfileConflict()
        val kind = requireNotNull(geoKind(name))
        require(staged.isFile && staged.length() > 0)
        val dir = directory(profile.id)
        val existing = dir.geoDatabases()[kind]
        // Picker requests pin absence too. Direct installs select under this lock.
        if (generation != null && existing != expected) throw ProfileConflict()
        val target = resolve(profile, existing?.name ?: name)
        require(!target.exists() || target.isFile)
        commit(profile, p, staged, target, checkActive = {
            checkActive()
            if (dir.geoDatabases()[kind] != existing) throw ProfileConflict()
            edit?.checkCurrent()
        })
    }

    fun edit(profile: ProfileInfo, name: String, minutes: Int): Unit = edit(profile, name, minutes) {}

    fun edit(profile: ProfileInfo, name: String, minutes: Int, checkActive: () -> Unit) = mutate {
        checkActive()
        require(minutes == 0 || (profile.host != null && minutes in 15..525600))
        val p = checked(profile)
        p.setProperty("name", cleanProfileName(name))
        p.setProperty("minutes", minutes.toString())
        save(profile.id, p, checkActive)
    }

    fun delete(profile: ProfileInfo): Unit = delete(profile) {}

    fun delete(profile: ProfileInfo, checkActive: () -> Unit): Unit = mutate {
        checkActive()
        checked(profile)
        if ((currentId() == profile.id) != profile.active) throw ProfileConflict()
        ensureUnreferenced(profile.id)
        // A 0.3.2 legacy directory can itself contain ciphertext. In that
        // case keep the deleted ID as an empty selection instead of activating it.
        val next = if (profile.active) {
            val remaining = list().filterNot { it.active }
            remaining.firstOrNull { !it.encrypted }?.id
                ?: if (remaining.any { it.id == LEGACY }) profile.id else LEGACY
        } else null
        val files = removalFiles(profile.id)
        check(files.all { it.canonicalFile == it })
        check(transaction.mkdir())
        try {
            // The active pointer must always name a usable profile while
            // there is one. Stage all files until the single commit point.
            if (next != null) File(transaction, "selection").replace { it.write(profile.id.toByteArray()) }
            ready.replace(checkActive) { it.write("remove\n${profile.id}\n${next ?: "-"}".toByteArray()) }
            // The replacement selection belongs to this transaction. Publish its
            // generation only once removal commits; a veto restores the old pointer.
            if (next != null) writeSelection(next, checkActive)
            for ((i, file) in files.withIndex()) {
                if (file.exists()) check(file.renameTo(File(transaction, "removed-$i")))
            }
            checkActive()
            check(ready.delete())
            if (next != null) selectionGeneration++
        } finally {
            recover()
        }
    }

    private fun removalFiles(id: String): List<File> {
        val dir = directory(id)
        return listOf(meta(id), backup(id), backupPlan(id), File(base, "concord/${dir.name}"), dir)
    }

    private fun rollbackRemoval(lines: List<String>) {
        check(lines.size == 3)
        val id = lines[1]
        val next = lines[2]
        check(id == LEGACY || uuid.matches(id))
        val selection = File(transaction, "selection")
        val current = currentId()
        if (next == "-") check(!selection.exists() && current != id)
        else {
            check((next == LEGACY || uuid.matches(next)) && (current == id || current == next))
            if (selection.exists()) check(selection.canonicalFile == selection && selection.isFile &&
                selection.length() <= 36 && selection.readText() == id)
            else check(current == id) // A previous rollback restored the pointer.
        }
        val moves = removalFiles(id).mapIndexedNotNull { i, file ->
            val staged = File(transaction, "removed-$i")
            check(file.canonicalFile == file && staged.canonicalFile == staged)
            if (!staged.exists()) return@mapIndexedNotNull null
            check(!file.exists() && if (i < 3) staged.isFile else staged.isDirectory)
            staged to file
        }
        // Preflight every destination before restoring any file. A second
        // crash simply leaves fewer participants for the next recovery.
        for ((staged, file) in moves) check(staged.renameTo(file))
        if (selection.exists()) check(selection.renameTo(active))
    }

    private fun removeTree(node: File) {
        if (node.canonicalFile == node.absoluteFile && node.isDirectory)
            checkNotNull(node.listFiles()).forEach(::removeTree)
        check(node.delete())
    }

    fun <T> stage(input: InputStream, config: Boolean, subscription: Boolean = false, block: (File) -> T): T =
        stage(input, config, subscription, {}, block = block)

    fun <T> stage(
        input: InputStream, config: Boolean, subscription: Boolean, checkActive: () -> Unit,
        replacing: ProfileInfo? = null, block: (File) -> T,
    ): T =
        ProfileStaging.withOperation(base) { id ->
            val file = File(root, ".incoming-$id.tmp")
            check(file.createNewFile())
            file.outputStream().use { input.copyBounded(it, YAML_LIMIT, checkActive); it.fd.sync() }
            checkActive()
            if (config) {
                validateCandidate(file, replacing, subscription)
                checkActive()
            }
            block(file)
        }

    // Stage against the same inputs as preview and config.apply. A concurrent
    // edit of this profile invalidates the revision checked again at commit.
    internal fun validateCandidate(
        file: File, replacing: ProfileInfo?, subscription: Boolean = false,
        overrides: JSONObject = base.overrideFile.loadOverrides(),
    ) {
        val resources = replacing?.let { resolve(it, "") }
        val rules = replacing?.let(::extraRules).orEmpty()
        validateGenerated(file, ProfileValidation(subscription, resources, rules, overrides))
    }

    // An inactive backup is portable and does not inherit this device's ports.
    internal fun validateGenerated(file: File, context: ProfileValidation) {
        require(file.isFile && file.canonicalFile == file.absoluteFile)
        checkProfile(file)
        validate(file, context)
    }

    fun composite(profile: ProfileInfo): String? = readState { checked(profile).getProperty("composite") }

    fun extraRules(profile: ProfileInfo): List<String> =
        readState { checked(profile).getProperty("extraRules")?.lines().orEmpty() }

    fun setExtraRules(profile: ProfileInfo, rules: List<String>, stillCurrent: () -> Boolean = { true }) =
        setExtraRules(profile, rules, null, stillCurrent)

    internal fun setExtraRules(
        profile: ProfileInfo, rules: List<String>, edit: ProfileEditSession?, stillCurrent: () -> Boolean,
    ) = mutateSettings(profile, edit) {
        require(rules.size <= 256 && rules.all { rule ->
            rule.isNotBlank() && rule.length <= 1024 && rule.none(Char::isISOControl)
        })
        val text = rules.joinToString("\n")
        require(text.toByteArray().size <= 64 * 1024)
        val p = checked(profile)
        if (!stillCurrent()) throw ProfileConflict()
        if (rules.isEmpty()) p.remove("extraRules") else p.setProperty("extraRules", text)
        save(profile.id, p) {
            if (!stillCurrent()) throw ProfileConflict()
            edit?.checkCurrent()
        }
    }

    private fun sources(plan: String): List<String> {
        require(plan.toByteArray().size in 1..256 * 1024)
        // JSONExceptions may include the complete private plan in their message.
        return try {
            val ids = JSONObject(plan).getJSONArray("sources")
            require(ids.length() in 1..16)
            List(ids.length()) { requireNotNull(ids.get(it) as? String) }
                .also { require(it.distinct().size == it.size) }
        } catch (_: org.json.JSONException) {
            throw IllegalArgumentException()
        }
    }

    private fun ensureUnreferenced(id: String) {
        for (other in list()) {
            if (other.id == id) continue
            if (other.composited && id in sources(checkNotNull(properties(other.id).getProperty("composite"))))
                throw ProfileReferenced()
            if (backup(other.id).isFile && previousPlan(other.id)?.let { id in sources(it) } == true)
                throw ProfileReferenced()
        }
    }

    private fun validateSources(id: String, plan: String, expected: Map<String, String>? = null) {
        for (source in sources(plan)) {
            val config = File(directory(source), CONFIG)
            require(source != id && config.canonicalFile == config)
            val exists = config.isFile
            val metadata = properties(source)
            if (expected != null && (!exists || expected[source] != metadata.getProperty("revision", "")))
                throw ProfileConflict()
            require(exists && !metadata.containsKey("composite"))
            if (config.isEncryptedProfile()) throw EncryptedProfile()
        }
    }

    fun updateComposite(
        profile: ProfileInfo, file: File, name: String, composite: String,
        sourceRevisions: Map<String, String>? = null,
    ) = mutate {
        val p = checked(profile)
        require(p.containsKey("composite") && !p.containsKey("url"))
        validateSources(profile.id, composite, sourceRevisions)
        p.setProperty("name", cleanProfileName(name))
        p.setProperty("composite", composite)
        commit(profile, p, file, resolve(profile, CONFIG))
    }

    // Only the service may publish a regenerated profile. It already holds
    // both leases. A fresh revision invalidates old editors, but an automatic
    // refresh must not replace the user's previous version or its source plan.
    internal fun publishSessionComposite(
        profile: ProfileInfo, file: File, overrides: JSONObject = base.overrideFile.loadOverrides(),
    ) {
        check(snapshotGate.isHeldByCurrentThread && lockedRoot == root && sessions.containsKey(lease))
        val target = resolve(profile, CONFIG)
        val p = checked(profile)
        require(currentId() == profile.id && p.containsKey("composite") && !p.containsKey("url"))
        require(file.isFile && file.canonicalFile == file.absoluteFile && file.length() in 1L..YAML_LIMIT.toLong())
        if (sameYaml(target, file)) return
        validateCandidate(file, profile, overrides = overrides)
        synchronized(monitor) { commit(profile, p, file, target, keepHistory = true) }
    }

    fun install(
        file: File, name: String, url: String? = null, usage: String? = null, composite: String? = null,
        sourceRevisions: Map<String, String>? = null, beforePublish: () -> Unit = {}, checkActive: () -> Unit = {},
    ): String = mutate {
        checkActive()
        require(file.isFile && file.canonicalFile == file.absoluteFile)
        if (file.isEncryptedProfile()) throw EncryptedProfile()
        val id = newId()
        if (composite != null) {
            require(url == null)
            validateSources(id, composite, sourceRevisions)
        }
        val dir = directory(id)
        val label = cleanProfileName(name)
        check(dir.mkdir())
        try {
            val p = Properties().apply {
                setImport(label, url, usage)
                if (composite != null) setProperty("composite", composite)
            }
            save(id, p)
            check(file.renameTo(File(dir, CONFIG)))
            checkActive()
            // A cancellable import may still roll back until selection is published.
            beforePublish()
            selectId(id)
            label
        } catch (e: Exception) {
            dir.deleteRecursively()
            meta(id).delete()
            throw e
        }
    }

    // Only independent imports can bypass selection. ADD_ONLY must not open
    // session.lock: closing a second descriptor can release a process-owned lease.
    // The snapshot still serializes startup, backup, recovery and publication.
    fun installImport(
        mode: ImportMode, file: File, name: String, url: String? = null, usage: String? = null,
        beforePublish: () -> Unit = {}, checkActive: () -> Unit = {},
    ): String {
        if (mode == ImportMode.SELECT)
            return install(file, name, url, usage, beforePublish = beforePublish, checkActive = checkActive)
        if (snapshotGate.isHeldByCurrentThread) throw ProfileBusy()
        val label = cleanProfileName(name)
        publishSnapshot {
            checkActive()
            // A rename must never consume an existing profile, one of its
            // dependencies, a saved revision, or a service working copy.
            require(file.parentFile == root && incomingProfile.matches(file.name) &&
                file.isFile && file.canonicalFile == file && file.length() in 1L..YAML_LIMIT.toLong())
            if (file.isEncryptedProfile()) throw EncryptedProfile()
            publishInactive(1, checkActive, beforePublish) { _, values ->
                values.setImport(label, url, usage)
                File(transaction, "import").also { dir ->
                    check(dir.mkdir())
                    check(file.renameTo(File(dir, CONFIG)))
                }
            }
        }
        return label
    }

    private fun Properties.setImport(label: String, url: String?, usage: String?) {
        setProperty("name", label)
        if (url != null) setProperty("url", url)
        setUsage(usage)
    }

    private fun Properties.setUsage(header: String?) {
        remove("usage")
        parseUsage(header)?.let {
            setProperty("usage", "upload=${it.upload};download=${it.download};total=${it.total};expire=${it.expires / 1000}")
        }
    }

    fun refresh(
        profile: ProfileInfo, file: File, url: String, usage: String?, name: String, minutes: Int,
        checkActive: () -> Unit = {},
    ) = publishSnapshot {
        commitRefresh(profile, file, url, usage, name, minutes, checkActive)
    }

    // A remote update needs the offline lease even if the dashboard still
    // shows idle while another process has already begun a session.
    internal fun refreshOffline(
        profile: ProfileInfo, file: File, url: String, usage: String?, checkActive: () -> Unit,
    ) = mutate {
        commitRefresh(profile, file, url, usage, profile.name, profile.minutes, checkActive)
    }

    private fun commitRefresh(
        profile: ProfileInfo, file: File, url: String, usage: String?, name: String, minutes: Int,
        checkActive: () -> Unit,
    ) {
        // The blocking JVM and process locks can outlive a JobScheduler
        // cancellation. Recheck here, and once more at the commit point.
        checkActive()
        val p = checked(profile)
        require(p.containsKey("url") && !p.containsKey("composite"))
        require(minutes == 0 || minutes in 15..525600)
        p.setProperty("name", cleanProfileName(name))
        p.setProperty("minutes", minutes.toString())
        p.setProperty("url", url)
        p.setUsage(usage)
        p.remove("edited")
        commit(profile, p, file, resolve(profile, CONFIG), checkActive)
    }

    private fun backup(id: String) = File(root, "$id.previous")
    private fun backupPlan(id: String) = File(root, "$id.previous.plan")
    private fun previousPlan(id: String): String? {
        val plan = backupPlan(id)
        if (!plan.exists()) return null
        require(plan.isFile && plan.canonicalFile == plan && plan.length() in 1L..256 * 1024L)
        return plan.readBytes().decodeToString(throwOnInvalidSequence = true)
    }

    fun history(profile: ProfileInfo): ProfileHistory = readState {
        checked(profile)
        val previous = backup(profile.id)
        when {
            !previous.isFile || previous.canonicalFile != previous -> ProfileHistory.NONE
            resolve(profile, CONFIG).isEncryptedProfile() || previous.isEncryptedProfile() -> ProfileHistory.EXPORT
            else -> ProfileHistory.RESTORE
        }
    }

    fun canRestore(profile: ProfileInfo) = history(profile) == ProfileHistory.RESTORE

    fun openPreviousForExport(profile: ProfileInfo): InputStream = snapshot {
        // Pin the history inode before a refresh can rotate it. The caller
        // opens the SAF destination only after this revision check succeeds.
        if (history(profile) != ProfileHistory.EXPORT) throw ProfileConflict()
        backup(profile.id).inputStream()
    }

    private fun Properties.manualChange() {
        remove("composite")
        if (containsKey("url")) {
            setProperty("minutes", "0")
            setProperty("edited", "true")
        }
    }

    fun restore(profile: ProfileInfo) = mutate {
        val p = checked(profile)
        p.manualChange()
        previousPlan(profile.id)?.let { text ->
            require(!p.containsKey("url"))
            validateSources(profile.id, text)
            // A detached profile may have become a source since the edit.
            ensureUnreferenced(profile.id)
            p.setProperty("composite", text)
        }
        val old = backup(profile.id)
        require(old.canonicalFile == old)
        old.inputStream().use { input ->
            stage(input, true, subscription = false, checkActive = {}, replacing = profile) {
                commit(profile, p, it, resolve(profile, CONFIG))
            }
        }
    }

    // Only the YAML and plan participate in user-visible undo/redo. The journal
    // also preserves the exact metadata (including revision) for failed writes.
    private fun participants(id: String, main: Boolean) = if (main)
        listOf(meta(id), backup(id), backupPlan(id)) else listOf(meta(id))

    internal fun checkBackupWork(work: File) {
        require(work.parentFile == base && work != root && work != directory(LEGACY) && work.name != "identities" &&
            work.isDirectory && work.canonicalFile == work)
    }

    internal fun publishBackup(pending: List<PendingProfile>, checkActive: () -> Unit) = exclusive {
        checkActive()
        require(pending.size in 1..MAX_PROFILES)
        val work = checkNotNull(pending.first().directory.parentFile)
        checkBackupWork(work)
        publishInactive(pending.size, checkActive) { index, values ->
            val profile = pending[index]
            val dir = profile.directory
            require(dir == File(work, "profile-$index") && dir.canonicalFile == dir && dir.isDirectory)
            values.setProperty("name", profile.name)
            if (profile.rules.isNotEmpty()) values.setProperty("extraRules", profile.rules)
            dir
        }
    }

    // Callers own their respective writer locks. Publish metadata first: its
    // revision proves ownership until rollback removes the directory. The
    // same journal protects a single inactive import and a full backup merge.
    private fun publishInactive(
        count: Int, checkActive: () -> Unit, beforePublish: () -> Unit = {},
        prepare: (Int, Properties) -> File,
    ) {
        val occupied = checkNotNull(root.list()).mapTo(mutableSetOf()) { it.substringBefore('.') }
        occupied += currentId()
        check(transaction.mkdir())
        try {
            val entries = List(count) { index ->
                val values = Properties()
                val dir = prepare(index, values)
                val id = newId()
                check(occupied.add(id))
                val revision = newId()
                File(transaction, id).replace { it.write(revision.toByteArray()) }
                values.setProperty("revision", revision)
                File(transaction, "$id.properties").replace { values.store(it, null) }
                id to dir
            }
            val marker = entries.joinToString("\n", prefix = "merge\n") { it.first }
            ready.replace { it.write(marker.toByteArray()) }
            for ((id, dir) in entries) {
                checkActive()
                check(!meta(id).exists() && !directory(id).exists())
                check(File(transaction, "$id.properties").renameTo(meta(id)))
                check(dir.renameTo(directory(id)))
            }
            checkActive()
            beforePublish()
            check(ready.delete()) // commit the whole batch
        } finally {
            recover()
        }
    }

    private fun rollbackBackup(ids: List<String>) {
        check(ids.size in 1..MAX_PROFILES && ids.distinct().size == ids.size)
        val selected = currentId()
        for (id in ids) {
            check(uuid.matches(id) && id != selected)
            val owner = File(transaction, id)
            check(owner.isFile && owner.canonicalFile == owner && owner.length() == 36L)
            val revision = owner.readText()
            check(uuid.matches(revision))
            val dir = directory(id)
            val metadata = meta(id)
            check(dir.canonicalFile == dir && metadata.canonicalFile == metadata)
            check(!dir.exists() || dir.isDirectory && metadata.isFile)
            check(!metadata.exists() || metadata.isFile && properties(id).getProperty("revision") == revision)
        }
        for (id in ids) {
            val dir = directory(id)
            if (dir.exists()) removeTree(dir)
            val metadata = meta(id)
            if (metadata.exists()) check(metadata.delete())
        }
    }

    private fun recover() {
        if (!transaction.exists()) return
        check(transaction.canonicalFile == transaction && transaction.isDirectory)
        if (ready.exists()) {
            check(ready.isFile && ready.canonicalFile == ready && ready.length() in 1L..8192L)
            val lines = ready.readLines()
            if (lines.first() == "merge" || lines.first() == "remove") {
                if (lines.first() == "merge") rollbackBackup(lines.drop(1)) else rollbackRemoval(lines)
                check(ready.delete())
                removeTree(transaction)
                return
            }
            val id = lines.first()
            directory(id) // validate before constructing sibling paths
            // Existing 2/4-line transactions remain readable. A fifth line
            // identifies the optional local copy of the encrypted previous slot.
            check(lines.size in setOf(2, 4, 5))
            val archive = lines.getOrNull(4)
            val files = participants(id, lines.size >= 4)
            check(files.indices.all { lines[it + 1] in setOf("0", "1") })
            // The final atomic rename consumes incoming. Until then roll back;
            // moving a saved file back is safe to repeat after another crash.
            if (File(transaction, "incoming").exists()) {
                if (archive != null) {
                    check(archive != id)
                    rollbackBackup(listOf(archive))
                }
                for ((index, file) in files.withIndex()) {
                    val saved = File(transaction, "old-$index")
                    if (saved.exists()) check(saved.renameTo(file))
                    else if (lines[index + 1] == "0" && file.exists()) check(file.delete())
                }
            }
            check(ready.delete())
        }
        removeTree(transaction)
    }

    // The previous slot rotates on every main-file commit. Publish an AGE
    // predecessor as a normal private, inactive local profile first. Use the
    // merge journal's ownership proof so cancellation and crash recovery can
    // roll it back together with the original metadata and previous slot.
    private fun stageEncryptedHistory(profile: ProfileInfo, previous: File): String {
        val id = newId()
        check(id != currentId() && !directory(id).exists() && !meta(id).exists())
        val revision = newId()
        val dir = File(transaction, "archive")
        check(dir.mkdir())
        File(dir, CONFIG).replace { out -> previous.inputStream().use { it.copyBounded(out, YAML_LIMIT) } }
        val values = Properties().apply {
            setProperty("name", cleanProfileName("${profile.name.take(94)} (AGE)"))
            setProperty("revision", revision)
        }
        File(transaction, "archive.properties").replace { values.store(it, null) }
        File(transaction, id).replace { it.write(revision.toByteArray()) }
        return id
    }

    private fun commit(
        profile: ProfileInfo, p: Properties, file: File, target: File, checkActive: () -> Unit = {},
        keepHistory: Boolean = false,
    ) {
        val id = profile.id
        val config = target == File(directory(id), CONFIG)
        val main = !keepHistory && config
        val files = participants(id, main)
        require(file.isFile && file.canonicalFile == file.absoluteFile &&
            file.absoluteFile != target && file.absoluteFile !in files)
        require(files.all { !it.exists() || it.isFile && it.canonicalFile == it })
        if (config && (target.isEncryptedProfile() || file.isEncryptedProfile())) throw EncryptedProfile()
        check(transaction.mkdir())
        try {
            val incoming = File(transaction, "incoming")
            check(file.renameTo(incoming))
            p.setProperty("revision", newId())
            File(transaction, "new-0").replace { p.store(it, null) }
            if (main) {
                File(transaction, "new-1").replace { out ->
                    target.inputStream().use { it.copyBounded(out, YAML_LIMIT) }
                }
                properties(id).getProperty("composite")?.let { plan ->
                    File(transaction, "new-2").replace { it.write(plan.toByteArray()) }
                }
            }
            val previous = backup(id)
            val archive = if (main && previous.isFile && previous.isEncryptedProfile())
                stageEncryptedHistory(profile, previous) else null
            val marker = files.joinToString("\n", prefix = "$id\n", postfix = archive?.let { "\n$it" }.orEmpty()) {
                if (it.exists()) "1" else "0"
            }
            ready.replace { it.write(marker.toByteArray()) }
            if (archive != null) {
                check(File(transaction, "archive.properties").renameTo(meta(archive)))
                check(File(transaction, "archive").renameTo(directory(archive)))
            }
            for ((index, destination) in files.withIndex()) {
                if (destination.exists()) {
                    val old = File(transaction, "old-$index")
                    // For a service refresh, metadata is the only participant.
                    // Keep it readable in the UI process up to atomic replacement.
                    if (keepHistory) old.replace { out -> destination.inputStream().use { it.copyTo(out) } }
                    else check(destination.renameTo(old))
                }
                val next = File(transaction, "new-$index")
                if (next.exists()) check(next.renameTo(destination))
            }
            checkActive()
            check(incoming.renameTo(target))
        } finally {
            recover()
        }
    }

    fun duplicate(profile: ProfileInfo, name: String) = mutate {
        val source = checked(profile)
        val id = newId()
        val staging = File(root, ".copy-$id")
        try {
            fun copy(from: File, to: File) {
                check(to.mkdir())
                for (child in checkNotNull(from.listFiles())) {
                    if (!validLeaf(child.name) || child.canonicalFile != child.absoluteFile) continue
                    val out = File(to, child.name)
                    if (child.isDirectory) copy(child, out) else if (child.isFile) child.copyTo(out)
                }
            }
            copy(directory(profile.id), staging)
            save(id, Properties().apply {
                setProperty("name", cleanProfileName(name))
                source.getProperty("extraRules")?.let { setProperty("extraRules", it) }
            })
            check(staging.renameTo(directory(id)))
        } finally {
            staging.deleteRecursively()
        }
    }

    fun resolve(profile: ProfileInfo, path: String): File {
        val dir = directory(profile.id)
        if (path.isEmpty()) return dir
        require(path.split('/').all(::validLeaf))
        val target = File(dir, path)
        require(target.canonicalFile == target.absoluteFile)
        return target
    }

    fun files(profile: ProfileInfo, path: String): List<File> = readState {
        checked(profile)
        checkNotNull(resolve(profile, path).listFiles())
            .filter { validLeaf(it.name) && it.canonicalFile == it.absoluteFile && (it.isFile || it.isDirectory) }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name })
    }

    // Pin the selected revision before a document provider is allowed to
    // truncate the destination. Do not hold a lock during the SAF transfer.
    fun openForExport(profile: ProfileInfo, path: String): InputStream = snapshot {
        checked(profile)
        val file = resolve(profile, path)
        require(file.isFile)
        file.inputStream()
    }

    fun read(profile: ProfileInfo, path: String): String = snapshot {
        checked(profile)
        val file = resolve(profile, path)
        require(file.isFile)
        if (path == CONFIG && file.isEncryptedProfile()) throw EncryptedProfile()
        if (file.length() > EDIT_LIMIT) throw EditorTooLarge()
        file.readBytes().decodeToString(throwOnInvalidSequence = true).also { require('\u0000' !in it) }
    }

    fun write(profile: ProfileInfo, path: String, input: InputStream, create: Boolean) =
        write(profile, path, input, create) {}

    fun write(profile: ProfileInfo, path: String, input: InputStream, create: Boolean, checkActive: () -> Unit): ProfileInfo =
        stage(input, path == CONFIG, subscription = false, checkActive = checkActive, replacing = profile) { file ->
            checkActive()
            mutate {
                checkActive()
                val p = checked(profile)
                val target = resolve(profile, path)
                require(if (create) !target.exists() else target.isFile)
                val selected = currentId()
                if (path == CONFIG) p.manualChange()
                commit(profile, p, file, target, checkActive)
                // A later read could already reflect another window's edits.
                checkNotNull(info(profile.id, selected, p))
            }
        }

    fun manage(profile: ProfileInfo, path: String, newName: String? = null, mkdir: Boolean = false) = mutate {
        require(path.isNotEmpty() && path != CONFIG)
        val p = checked(profile)
        // Android's private storage limits each component in bytes, not UTF-16 units.
        if (mkdir || newName != null) {
            val leaf = newName ?: path.substringAfterLast('/')
            check(leaf.encodeToByteArray(throwOnInvalidSequence = true).size <= 255)
        }
        val target = resolve(profile, path)
        val parent = checkNotNull(target.parentFile)
        check(parent.isDirectory)
        val to = newName?.let {
            require(!mkdir && validLeaf(it))
            File(parent, it).also { dest ->
                check(dest.canonicalFile == dest && !dest.exists())
            }
        }
        check(target.exists() != mkdir)
        if (!mkdir && to == null && target.isDirectory) check(checkNotNull(target.list()).isEmpty())
        // An interrupted or failed metadata write must never leave a reused
        // path writable with the previous editor's revision.
        val metadata = meta(profile.id)
        metadata.takeIf { it.exists() }?.inputStream().use { previous ->
            save(profile.id, p)
            val changed = when {
                mkdir -> target.mkdir()
                to != null -> target.renameTo(to)
                else -> target.delete() // folders must be empty
            }
            if (!changed) {
                // Still under both writer locks. Keep the new revision on exceptions
                // or ambiguous state; exists() alone can hide a failed lookup.
                val entries = parent.list()
                if (entries != null && (target.name in entries) != mkdir && (to == null || to.name !in entries)) {
                    if (previous == null) check(metadata.delete())
                    else metadata.replace { previous.copyTo(it) }
                }
                error("Profile file operation failed")
            }
        }
    }
}
