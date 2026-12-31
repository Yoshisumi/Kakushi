package app.yoshisumi.kakushi

import java.io.FileInputStream
import java.io.IOException

internal class GeoSendSnapshot(
    val profile: ProfileInfo?,
    val generation: Long,
    val installed: Map<String, GeoFile>,
)

internal fun ProfileStore.geoSendSnapshot(): GeoSendSnapshot = snapshot {
    val geo = geoResources()
    GeoSendSnapshot(geo?.profile, ProfileStore.selectionGeneration, geo?.installed ?: globalGeoStore().installed())
}

// Pin every default before opening any document. Publication replaces files by
// rename, so the descriptors remain valid after releasing the snapshot lock.
internal fun <T> withGeoSendDefaults(
    selected: Set<String>, expected: GeoSendSnapshot?, store: () -> ProfileStore,
    block: (Map<String, FileInputStream>) -> T,
): T {
    val names = geoFiles - selected
    if (names.isEmpty()) return block(emptyMap())
    if (expected == null) throw ProfileConflict()
    val local = store()
    val opened = mutableMapOf<String, FileInputStream>()
    try {
        local.snapshot {
            val current = local.geoSendSnapshot()
            val profile = current.profile
            if (profile?.id != expected.profile?.id || profile?.revision != expected.profile?.revision ||
                current.generation != expected.generation ||
                names.any { it !in current.installed || current.installed[it] != expected.installed[it] }
            ) throw ProfileConflict()
            for (name in names) {
                val file = current.installed.getValue(name)
                opened[name] = if (file.global) local.globalGeoStore().open(name) else {
                    checkNotNull(profile)
                    val dir = if (file.cached) local.concordGeoHome(profile) else local.resolve(profile, "")
                    val path = dir.resolve(file.name)
                    require(path.canonicalFile == path && geoKind(path.name) == name)
                    path.inputStream()
                }
            }
        }
        return block(opened)
    } finally {
        for (input in opened.values) try { input.close() } catch (_: IOException) { }
    }
}
