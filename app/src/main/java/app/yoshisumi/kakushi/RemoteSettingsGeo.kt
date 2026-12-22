package app.yoshisumi.kakushi

import java.io.File
import org.json.JSONObject

// Local only: the peer supplies neither the source profile nor a filename.
// Keep only the approved resource metadata while the confirmation is open.
internal class RemoteGeoSource private constructor(
    val label: String, private val request: GeoRequest, val metadata: GeoFile,
) {
    companion object {
        fun selected(store: ProfileStore, kind: String): RemoteGeoSource? {
            rsRequire(kind in geoFiles)
            val geo = store.geoResources() ?: return null
            // Runtime databases are status-only. Only the user's saved
            // resources are eligible for an explicit profile transfer.
            val file = geo.installed[kind]?.takeUnless { it.cached || it.global } ?: return null
            rsRequire(geoKind(file.name) == kind && file.bytes in 1L..REMOTE_GEO_LIMIT.toLong())
            return RemoteGeoSource(controlLabel(geo.profile.name), geo.request(kind), file)
        }
    }

    private fun current(store: ProfileStore): ProfileInfo {
        val profile = request.resolve(store)
        val actual = store.resolve(profile, "").geoDatabases()[request.name]
        if (actual != metadata) throw ProfileConflict()
        return profile
    }

    // Pin the inode under the snapshot lock, release it for the bounded copy
    // and native check, then recheck selection, revision and alias before send.
    fun stage(
        store: ProfileStore, kind: String, destination: File, checkActive: () -> Unit,
        verify: (File, String) -> Boolean = { file, name ->
            !ProfileBridge.query("verifyGeo", JSONObject().put("directory", file.path)
                .put("operation", name)).has("error")
        },
    ) {
        rsRequire(kind == request.name && kind in geoFiles && geoKind(metadata.name) == kind)
        checkActive()
        check(destination.canonicalFile == destination.absoluteFile && destination.createNewFile())
        store.snapshot {
            val profile = current(store)
            store.openForExport(profile, metadata.name)
        }.use { source ->
            destination.outputStream().use { out -> source.copyBounded(out, REMOTE_GEO_LIMIT, checkActive) }
        }
        checkActive()
        rsRequire(destination.length() == metadata.bytes && verify(destination, kind))
        checkActive()
        store.snapshot { current(store) }
        checkActive()
    }
}
