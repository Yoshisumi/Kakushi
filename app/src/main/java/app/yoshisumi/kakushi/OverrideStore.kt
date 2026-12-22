package app.yoshisumi.kakushi

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.nio.charset.CharacterCodingException

// Outside the core home and all profile directories. The UI is the only writer;
// readers in :concord open the current inode afresh, even on a warm service bind.
internal val File.overrideFile get() = File(this, "overrides.json")
private val Context.overrideFile get() = noBackupFilesDir.overrideFile
private const val OVERRIDE_LIMIT = 96 * 1024
internal class InvalidOverrides : Exception()
internal enum class OverrideIssue { CORRUPT, IO }

internal fun Context.readOverrides() = overrideFile.loadOverrides()

internal fun File.loadOverrides(): JSONObject {
    val input = openSetting() ?: return JSONObject()
    // Inspect the same inode we read. A failed open or read is not evidence
    // of corruption and must never authorize a destructive reset.
    val bytes = input.use {
        if (it.channel.size() > OVERRIDE_LIMIT) throw InvalidOverrides()
        it.readBytes()
    }
    try {
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        // Android's nextClean() uses NUL as end-of-input. A literal NUL can
        // otherwise hide a second document and let the next edit erase it.
        if ('\u0000' in text) throw InvalidOverrides()
        val json = JSONTokener(text)
        val values = json.nextValue() as? JSONObject ?: throw InvalidOverrides()
        if (json.nextClean() != '\u0000') throw InvalidOverrides()
        return values
    } catch (_: JSONException) {
        throw InvalidOverrides()
    } catch (_: CharacterCodingException) {
        throw InvalidOverrides()
    }
}

internal fun Context.writeOverrides(values: JSONObject) {
    val data = values.toString().encodeToByteArray()
    require(data.size <= OVERRIDE_LIMIT)
    overrideFile.atomicWrite { it.write(data) }
}

internal val overrideQueue = OverrideQueue(routingWrites)

// Identity binds an open dialog to one uninterrupted document or error state.
internal class OverrideState(val values: JSONObject?, val issue: OverrideIssue?)

// Only the UI process publishes snapshots. Never merge from the UI cache:
// another window may already have submitted a change to the same document.
internal class OverrideQueue(private val queue: SettingsQueue) {
    private val current = MutableStateFlow<JSONObject?>(null)
    val snapshot = current.asStateFlow()
    private val displayed = MutableStateFlow(OverrideState(null, null))
    val state = displayed.asStateFlow()
    private val ports = listOf("mixed-port", "port", "socks-port")

    private fun load(read: () -> JSONObject) = try {
        read()
    } catch (e: Exception) {
        val issue = if (e is InvalidOverrides) OverrideIssue.CORRUPT else OverrideIssue.IO
        if (displayed.value.issue != issue) displayed.value = OverrideState(current.value, issue)
        throw e
    }

    private fun publish(values: JSONObject) {
        current.value = values
        val previous = displayed.value
        if (previous.issue != null || previous.values?.toString() != values.toString()) {
            displayed.value = OverrideState(values, null)
        }
    }

    fun refresh(read: () -> JSONObject) = queue.read { publish(load(read)) }

    fun reset(expected: OverrideState, read: () -> JSONObject, write: (JSONObject) -> Unit) =
        resetChecked(expected, read, write) { true }

    fun resetChecked(expected: OverrideState, read: () -> JSONObject, write: (JSONObject) -> Unit,
        allowed: (JSONObject) -> Boolean) = queue.submit {
        if (expected !== displayed.value || expected.issue == OverrideIssue.IO ||
            expected.issue == null && expected.values == null) return@submit false
        try {
            publish(load(read))
        } catch (_: InvalidOverrides) {
            // load published CORRUPT. Only the original repair can still match.
        }
        if (expected !== displayed.value) return@submit false
        val empty = JSONObject()
        if (expected.issue == null && !allowed(empty)) return@submit false
        try {
            write(empty)
        } catch (e: Exception) {
            // Even a failed repair write requires a fresh confirmation.
            if (expected.issue == OverrideIssue.CORRUPT) displayed.value = OverrideState(expected.values, expected.issue)
            throw e
        }
        publish(empty)
        true
    }

    fun submit(path: String, value: Any?, read: () -> JSONObject, write: (JSONObject) -> Unit) =
        submitChecked(path, value, read, write) { true }

    fun submitChecked(path: String, value: Any?, read: () -> JSONObject, write: (JSONObject) -> Unit,
        allowed: (JSONObject) -> Boolean) =
        queue.submit edit@{
            require(path != "reset" && path != "repair")
            val latest = load(read)
            if (displayed.value.issue != null) publish(latest)
            if (path in ports && value != null) {
                val occupied = ports.filterNot { it == path }.map { latest.optInt(it, 0) }.toSet()
                // Invalid input is not an I/O failure and should not poison flush().
                if (value !is Int || value == 0 || overridePort(value.toString(), occupied) == null) {
                    return@edit false
                }
            }
            val next = latest.updatedOverride(path, value)
            if (!allowed(next)) return@edit false
            write(next)
            publish(next)
            true
        }
}

// Match only labels and public YAML keys. Do not use values: a hosts entry
// or a nameserver URL may contain private names or credentials.
internal class OverrideFilter(
    private val current: JSONObject,
    query: String?, changedOnly: Boolean,
) {
    private val searching = query != null
    private val onlyChanges = searching && changedOnly
    private val terms = SearchTerms(query.orEmpty())
    private val builtin = current.overrideValue("dns.enable") == false
    private val noSniffing = current.overrideValue("sniffer.enable") == false

    fun matches(path: String, section: String, title: String): Boolean {
        if (path == "reset") return !searching
        if (path == "geodata-mode" ||
            builtin && (path.startsWith("dns.") && path != "dns.enable" || path.startsWith("clash-for-android.")) ||
            noSniffing && path.startsWith("sniffer.") && path != "sniffer.enable") return false
        return (!onlyChanges || current.overrideValue(path) != null) && terms.matches(section, title, path)
    }
}

internal fun JSONObject.overrideValue(path: String): Any? {
    var result: Any? = this
    for (key in path.split('.')) result = (result as? JSONObject)?.opt(key)
    return result
}

// A null selection removes the field, including empty ancestors. Never persist
// a default as an explicit override; false and an empty list have real meaning.
internal fun JSONObject.updatedOverride(path: String, value: Any?): JSONObject {
    fun JSONObject.update(key: String) {
        val name = key.substringBefore('.')
        if (name == key) {
            if (value == null) remove(name) else put(name, value)
            return
        }
        val child = optJSONObject(name) ?: JSONObject()
        child.update(key.substringAfter('.'))
        if (child.length() == 0) remove(name) else put(name, child)
    }
    return JSONObject(toString()).apply { update(path) }
}

internal fun overridePort(text: String, occupied: Set<Int>): Int? {
    val number = text.trim().takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull() ?: return null
    return number.takeIf { it == 0 || it in 1024..65535 && it !in occupied }
}

internal fun validSniffPort(text: String): Boolean {
    val range = text.split('-', limit = 2)
    val start = range.first().toIntOrNull() ?: return false
    val end = range.last().toIntOrNull() ?: return false
    return start in 1..65535 && end in start..65535
}

private val spaces = Regex("\\s+")

internal fun overridePairs(lines: List<String>): Map<String, List<String>> {
    val values = linkedMapOf<String, List<String>>()
    for (line in lines) {
        val key = line.substringBefore('=').trim()
        val entry = line.substringAfter('=', "").trim()
        require(key.isNotEmpty() && !key.contains(spaces) && key !in values && entry.isNotEmpty())
        values[key] = entry.split(spaces)
    }
    return values
}

internal fun overrideText(value: Any?): String = when (value) {
    null -> ""
    is JSONArray -> if (value.length() == 0) "[]" else
        (0 until value.length()).joinToString("\n") { value.getString(it) }
    is JSONObject -> value.keys().asSequence().joinToString("\n") {
        "$it = ${overrideText(value.get(it)).replace('\n', ' ')}"
    }
    else -> value.toString()
}

internal fun overrideMapping(lines: List<String>) = JSONObject().apply {
    for ((key, entries) in overridePairs(lines)) {
        put(key, if (entries.size == 1) entries.first() else JSONArray(entries))
    }
}

private val yamlRoots = setOf(
    "mode", "ipv6", "unified-delay", "tcp-concurrent", "geodata-mode", "find-process-mode", "hosts",
    "keep-alive-idle", "keep-alive-interval", "disable-keep-alive", "etag-support", "profile",
    "experimental", "dns", "sniffer", "clash-for-android",
)

// Quick feedback for pasted profiles. The native decoder checks the entire
// document (including nested fields, types and aliases) before applying it.
internal fun validOverrideHeader(input: String): Boolean {
    val seen = mutableSetOf<String>()
    for (line in input.lineSequence()) {
        if (line.isBlank() || line.trimStart().startsWith('#')) continue
        if (line.startsWith(' ')) {
            if (line.trimStart().substringBefore(':').trim() in setOf("listen", "listen-routing-mark", "<<")) return false
            continue
        }
        val name = line.substringBefore(':').trim()
        if (':' !in line || name !in yamlRoots || !seen.add(name)) return false
    }
    return seen.isNotEmpty()
}
