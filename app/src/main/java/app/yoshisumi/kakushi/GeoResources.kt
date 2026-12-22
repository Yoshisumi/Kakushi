package app.yoshisumi.kakushi

import java.io.DataInputStream
import java.io.File
import org.json.JSONObject

// Capture on the UI thread when the user opens the picker or submits rules.
// Idle requests retain the session lease requirement across service rebinds.
// A running request can only commit in the same confirmed service session.
internal class ProfileEditSession private constructor(
    private val state: Dashboard,
    private val session: Long?,
    private val generation: Long,
) {
    val online get() = session != null

    fun checkCurrent() {
        val sameSession = if (session == null) state.idle else state.running && state.sessionId == session
        if (!sameSession || !state.canEditSettings || generation != ProfileStore.selectionGeneration)
            throw ProfileConflict()
    }

    companion object {
        fun available(state: Dashboard) = state.canEditSettings && (state.idle || state.sessionId > 0L)

        fun capture(state: Dashboard): ProfileEditSession? {
            if (!available(state)) return null
            val session = state.sessionId.takeIf { state.running }
            return ProfileEditSession(state, session, ProfileStore.selectionGeneration)
        }
    }
}

internal val geoFiles = listOf("GeoSite.dat", "Country.mmdb", "ASN.mmdb")

internal data class GeoFile(
    val name: String, val bytes: Long, val modified: Long,
    // Both automatic and shared resources are status-only for remote clients.
    val cached: Boolean = false, val global: Boolean = false,
)

private val geoKinds = geoFiles.associateBy { it.lowercase() } + mapOf(
    "geoip.metadb" to "Country.mmdb", "geoip.db" to "Country.mmdb", "geoip.mmdb" to "Country.mmdb",
)

internal fun geoKind(name: String): String? = geoKinds[name.lowercase()]

// Match the converter’s raw filename order. Never skip a winning link
// and silently present a different database as the one in use.
internal fun File.geoDatabases(): Map<String, GeoFile> = buildMap {
    require(canonicalFile == absoluteFile)
    for (name in checkNotNull(list()).sorted()) {
        val kind = geoKind(name) ?: continue
        if (kind in this) continue
        val file = File(this@geoDatabases, name)
        require(file.canonicalFile == file.absoluteFile)
        if (file.isDirectory) continue
        require(file.isFile)
        put(kind, GeoFile(name, file.length(), file.lastModified()))
    }
}

// profile/concord.go can leave a managed copy after the user removes an
// import, including either side of an interrupted publication. Only the
// converter may reconcile those files and the hidden originals.
private fun File.snapshotNames(): Set<String> {
    val marker = resolve(".kakushi-snapshots-v1")
    if (!marker.exists()) return emptySet()
    check(marker.canonicalFile == marker && marker.isFile)
    val size = marker.length()
    check(size in 1L..(4L shl 20))
    val data = ByteArray(size.toInt())
    DataInputStream(marker.inputStream()).use { it.readFully(data) }
    val records = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
    return records.keys().asSequence().filterTo(mutableSetOf()) { name ->
        val record = records.optJSONObject(name) ?: return@filterTo records.has(name)
        record.optString("Old").isNotEmpty() || record.optString("Next").isNotEmpty()
    }
}

private fun File.concordGeoCache(manual: Map<String, GeoFile>): Map<String, GeoFile> {
    if (manual.size == geoFiles.size || canonicalFile != this || !isDirectory) return emptyMap()
    val snapshots = try { snapshotNames() } catch (_: Exception) { return emptyMap() }
    val seen = manual.keys.toMutableSet()
    return buildMap {
        // GeoStore::path sorts raw names, then matches its ASCII candidates.
        // geoip.mmdb is accepted by the importer only.
        for (name in list().orEmpty().sorted()) {
            if (name.any { it.code > 127 } || name.equals("geoip.mmdb", ignoreCase = true)) continue
            val kind = geoKind(name) ?: continue
            if (kind in seen || name in snapshots) continue
            val file = File(this@concordGeoCache, name)
            val safe = file.canonicalFile == file
            if (safe && file.isDirectory) continue
            seen.add(kind)
            if (!safe || !file.isFile) continue
            val bytes = file.length()
            if (bytes !in 1L..(128L shl 20)) continue
            put(kind, GeoFile(name, bytes, file.lastModified(), cached = true))
        }
    }
}

internal data class GeoResources(
    val profile: ProfileInfo,
    val generation: Long,
    val installed: Map<String, GeoFile>,
) {
    fun request(name: String, edit: ProfileEditSession? = null): GeoRequest {
        require(name in geoFiles)
        // Pin absence in the profile even when Concord has a live cache.
        return GeoRequest(profile.id, profile.revision, generation, name, installed[name]?.takeUnless { it.cached || it.global }, edit)
    }
}

internal fun ProfileStore.geoResources(): GeoResources? = snapshot {
    val profile = list().singleOrNull { it.active } ?: return@snapshot null
    val manual = resolve(profile, "").geoDatabases()
    val home = concordGeoHome(profile)
    val shared = globalGeoStore().installed()
    val overrides = shared + manual
    GeoResources(profile, ProfileStore.selectionGeneration, overrides + home.concordGeoCache(overrides))
}

internal class GeoRequest(
    private val id: String,
    private val revision: String,
    val generation: Long,
    val name: String,
    val target: GeoFile?,
    val edit: ProfileEditSession? = null,
) {
    // Selecting another profile and returning does not change the original revision.
    fun resolve(store: ProfileStore): ProfileInfo {
        val profile = store.revision(id, revision)
        edit?.checkCurrent()
        if (!profile.active || ProfileStore.selectionGeneration != generation) throw ProfileConflict()
        return profile
    }

    fun install(store: ProfileStore, staged: File, checkActive: () -> Unit = {}) {
        // Repeat both checks under the commit lock, including an A → B → A switch.
        store.installGeo(this, staged, checkActive)
    }
}
