package app.yoshisumi.kakushi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class InvalidPreviewPlan : IllegalArgumentException()

// The native preview opens directory/config.yaml. Only the generated file
// moves; the installed profile and the service's working copy stay untouched.
internal fun ProfileStore.previewProfile(
    profile: ProfileInfo,
    generate: (JSONObject, (File) -> Unit) -> Unit,
    query: (File) -> JSONObject,
): JSONObject {
    val metadata = composite(profile)
    if (profile.composited != (metadata != null)) throw ProfileConflict()
    if (metadata == null) {
        val directory = checkNotNull(resolve(profile, CONFIG).parentFile)
        val result = if (File(directory, CONFIG).isEncryptedProfile())
            JSONObject().put("error", "concord_encrypted") else query(directory)
        return result.also {
            if (composite(profile) != null) throw ProfileConflict()
        }
    }

    val plan = try {
        ComposeProfilePlan.decode(metadata)
    } catch (_: IllegalArgumentException) {
        throw InvalidPreviewPlan()
    }
    // Capture and recheck revisions in short snapshots. Neither native call
    // holds a snapshot or needs the session lease.
    val revisions = checkCompositeSources(plan.sources, profile)
    var result: JSONObject? = null
    generate(plan.encode()) { staged ->
        // Share the generator's staging lease across the rename and query.
        val directory = File(checkNotNull(staged.parentFile), ".preview-${staged.name.removePrefix(".composite-")}")
        check(directory.mkdir())
        val config = File(directory, CONFIG)
        try {
            check(staged.renameTo(config))
            result = query(directory)
        } finally {
            config.delete()
            directory.delete()
        }
    }
    if (checkCompositeSources(plan.sources, profile) != revisions) throw ProfileConflict()
    return checkNotNull(result)
}

internal fun Context.previewProfile(profile: ProfileInfo, rules: List<String>): JSONObject {
    val overrides = try {
        readOverrides()
    } catch (_: Exception) {
        return JSONObject().put("error", "overrides")
    }
    val network = networkSettings()
    val kernel = coreFile().read().kernel
    val args = JSONObject().put("kernel", kernel.id).put("args", overrides).put("rules", JSONArray(rules))
        .put("previewRootDns", network.useRoot && network.dnsHijacking)
    return profileStore().previewProfile(profile, this::generateComposite) { directory ->
        ProfileBridge.query("preview", args.put("directory", directory.canonicalPath))
            .put("kernel", kernel.id)
    }
}
