package app.yoshisumi.kakushi

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal val deviceControlModes = listOf("rule", "global", "direct")
private const val PAGE_SIZE = 64
private const val IPC_ROWS = 256
private const val MAX_OFFSET = 1 shl 30
private val reference = Regex("[0-9a-f]{64}")

// The peer can only refer back to entries we offered. No peer string becomes
// a group name, node name, file name, Intent action, or inspection operation.
internal data class DeviceControlRequest(
    val op: String, val view: String? = null, val group: String? = null, val target: String? = null,
    val mode: String? = null, val offset: Int = 0, val membership: String? = null,
) {
    val needsGroups get() = op == "groups" || op == "nodes" || op == "select"

    fun json() = JSONObject().put("op", op).put("view", view).put("group", group)
        .put("target", target).put("mode", mode).put("membership", membership).also {
            if (offset != 0) it.put("offset", offset)
        }

    companion object {
        fun parse(input: JSONObject): DeviceControlRequest? {
            val op = input.opt("op") as? String ?: return null
            if (op == "status") return DeviceControlRequest(op).takeIf { input.length() == 1 }
            fun ref(key: String) = (input.opt(key) as? String)?.takeIf(reference::matches)
            val view = ref("view") ?: return null
            val request = when (op) {
                "start", "stop", "resume" -> DeviceControlRequest(op, view)
                "mode" -> {
                    val mode = input.opt("mode") as? String ?: return null
                    if (mode !in deviceControlModes) return null
                    DeviceControlRequest(op, view, mode = mode)
                }
                "profile" -> DeviceControlRequest(op, view, target = ref("target") ?: return null)
                "profiles", "groups", "nodes", "select" -> {
                    val offset = if (input.has("offset")) input.opt("offset") as? Int ?: return null else 0
                    if (offset !in 0..MAX_OFFSET) return null
                    val group = if (op == "nodes" || op == "select") ref("group") ?: return null else null
                    val target = if (op == "select") ref("target") ?: return null else null
                    val stamp = if (offset > 0 || op == "select" || input.has("membership"))
                        ref("membership") ?: return null else null
                    DeviceControlRequest(op, view, group, target, offset = offset, membership = stamp)
                }
                else -> return null
            }
            // Reject extra fields and explicit nulls, including unused command arguments.
            val expected = request.json()
            if (input.has("offset") && request.offset == 0 && op in listOf("profiles", "groups", "nodes", "select"))
                expected.put("offset", 0)
            return request.takeIf { expected.length() == input.length() &&
                expected.keys().asSequence().all { key -> expected.get(key) == input.opt(key) } }
        }
    }
}

// Process-local references also invalidate an old control screen on app restart.
// Transport authentication is independent of these revision checks.
private val processScope = UUID.randomUUID().toString()
internal fun controlRef(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(processScope.encodeToByteArray())
    for (value in fields) {
        val bytes = value.encodeToByteArray()
        for (shift in 24 downTo 0 step 8) digest.update((bytes.size ushr shift).toByte())
        digest.update(bytes)
    }
    return digest.digest().toHexString()
}

// Labels may be arbitrary provider text. Never forward raw RPC rows, metadata,
// diagnostics, URL-shaped labels, credential assignments or opaque long tokens.
private val sensitiveLabel = Regex(
    """(?i)(?:[a-z][a-z0-9+.-]*://|%[0-9a-f]{2}|[a-z0-9_+/-]{32,}|""" +
        """\b(?:authorization|bearer|password|passwd|secret|token|uuid|api[-_ ]?key|private[-_ ]?key)\b)"""
)

internal fun controlLabel(raw: String): String = if (
    raw.length !in 1..128 || raw.isBlank() || raw.any {
        it.isISOControl() || it in "@?#\\=&{}<>:/\u2028\u2029" || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    } || sensitiveLabel.containsMatchIn(raw)
) "[…]" else raw

internal fun ProfileInfo.controlId() = controlRef("profile", id, revision)
internal fun Group.controlId() = controlRef("group", title, type)

internal class DeviceControlFailure(val code: String) : Exception()
internal fun controlCheck(ok: Boolean, code: String = "stale") {
    if (!ok) throw DeviceControlFailure(code)
}

internal data class DeviceControlRow(
    val id: String, val name: String, val checked: Boolean, val enabled: Boolean, val detail: String = "",
) {
    fun json() = JSONObject().put("id", id).put("name", controlLabel(name))
        .put("checked", checked).put("enabled", enabled).also {
            if (detail.isNotEmpty()) it.put("detail", controlLabel(detail))
        }
}

internal class DeviceControlPage(
    val rows: List<DeviceControlRow>, val offset: Int, val total: Int, val membership: String,
) {
    val next get() = offset + rows.size

    init {
        controlCheck(offset in 0..total && total <= MAX_OFFSET && rows.size <= IPC_ROWS &&
            rows.size <= total - offset && (rows.isNotEmpty() || total == 0) && reference.matches(membership))
    }

    fun json() = JSONObject().put("ok", true).put("rows", JSONArray(rows.map { it.json() }))
        .put("offset", offset).put("total", total).put("membership", membership)

    companion object {
        fun read(reply: JSONObject, request: DeviceControlRequest): DeviceControlPage {
            val data = reply.getJSONArray("rows")
            val stamp = reply.getString("membership")
            controlCheck(data.length() <= IPC_ROWS && reply.getInt("offset") == request.offset &&
                (request.membership == null || request.membership == stamp))
            val rows = List(data.length()) { index ->
                val row = data.getJSONObject(index)
                val id = row.getString("id")
                controlCheck(reference.matches(id))
                DeviceControlRow(id, controlLabel(row.getString("name")), row.getBoolean("checked"),
                    row.getBoolean("enabled"), row.optString("detail").takeIf { it.isNotEmpty() }
                        ?.let(::controlLabel).orEmpty())
            }
            return DeviceControlPage(rows, request.offset, reply.getInt("total"), stamp)
        }
    }
}

// Order was already resolved by ProfileOrder or ConcordInspect, before slicing.
private fun DeviceControlRequest.slice(rows: List<DeviceControlRow>): DeviceControlPage {
    val stamp = controlRef(op, rows.joinToString("") { it.id })
    controlCheck(offset <= rows.size && (membership == null || membership == stamp))
    return DeviceControlPage(rows.subList(offset, minOf(rows.size, offset + PAGE_SIZE)), offset, rows.size, stamp)
}

internal fun DeviceControlRequest.profiles(profiles: List<ProfileInfo>) = slice(profiles.map {
    DeviceControlRow(it.controlId(), it.name, it.active, !it.encrypted)
})

internal fun DeviceControlRequest.groups(groups: List<Group>) = slice(groups.map {
    DeviceControlRow(it.controlId(), it.title, false, it.selectable, it.selectedMember.orEmpty())
})

// One Binder page per request. Its byte budget can stop before the row limit;
// offsets count returned members, never a guessed fixed number of rows.
internal fun DeviceControlRequest.nodes(live: Group, result: JSONObject): DeviceControlPage {
    controlCheck(live.selectable && live.controlId() == group)
    controlCheck(!result.has("error"), "failed")
    val data = result.getJSONArray("rows")
    val total = result.getInt("total")
    controlCheck(data.length() <= IPC_ROWS && result.getInt("next") == offset + data.length())
    val selected = live.selectedMember
    val rows = List(data.length()) { index ->
        val row = data.getJSONObject(index)
        val name = row.getString("name")
        val id = controlRef("node", live.title, (offset + index).toString(), name, row.getString("type"))
        DeviceControlRow(id, name, selected == name, true)
    }
    val version = if (offset != 0 || rows.size < total) {
        (result.opt("membership") as? String)?.takeIf(reference::matches) ?: throw DeviceControlFailure("stale")
    } else rows.joinToString("") { it.id }
    // The core's membership covers names and types only. Bind the picker to
    // the selection at open, even when that member is on a different page.
    val stamp = controlRef("members", live.title, total.toString(), version,
        if (selected == null) "missing" else "selected", selected.orEmpty())
    controlCheck(membership == null || membership == stamp)
    return DeviceControlPage(rows, offset, total, stamp)
}
