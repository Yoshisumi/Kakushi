package app.yoshisumi.kakushi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

internal data class MissingPin(val source: String, val name: String)

internal data class ComposeProfileGroup(
    val name: String, val all: Boolean, val nodes: List<String> = emptyList(),
    // Draft only. A removed source's slot may already belong to another profile.
    val detached: List<MissingPin> = emptyList(),
    // Keep the interleaved priority only while some sources are detached.
    private val draftOrder: List<MissingPin> = emptyList(),
) {
    fun remap(sources: List<String>, ids: List<String>): ComposeProfileGroup {
        // Current selections determine membership. Removed pins stay removed,
        // and the stable sort appends new selections in their selection order.
        val selected = nodes.map { it.pin(sources) } + detached
        val ordered = if (draftOrder.isEmpty()) selected else {
            val rank = draftOrder.withIndex().associate { it.value to it.index }
            selected.sortedBy { rank[it] ?: Int.MAX_VALUE }
        }
        val missing = mutableListOf<MissingPin>()
        val active = ordered.mapNotNull { pin ->
            val slot = ids.indexOf(pin.source)
            if (slot < 0) { missing += pin; null } else "[${slot + 1}] ${pin.name}"
        }
        return copy(nodes = active, detached = missing, draftOrder = if (missing.isEmpty()) emptyList() else ordered)
    }

    fun edited(next: ComposeProfileGroup, sources: List<String>) =
        if (next.detached.isEmpty()) next.copy(draftOrder = emptyList())
        else next.copy(draftOrder = draftOrder).remap(sources, sources)
}

internal data class ComposeProfileRule(val type: String, val value: String, val target: String)

internal val composeRuleTypes = listOf("DOMAIN-SUFFIX", "DOMAIN", "DOMAIN-KEYWORD", "IP-CIDR", "IP-CIDR6", "PROCESS-NAME")
private const val PLAN_LIMIT = 256 * 1024
internal class CompositeTooLarge : IllegalArgumentException()
internal class MissingCompositeSource : IllegalArgumentException()
private val sourceId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

private fun checkSources(ids: List<String>) {
    require(ids.size in 1..16 && ids.distinct().size == ids.size)
    require(ids.all { it == "legacy" || sourceId.matches(it) })
}

internal fun validCompositeName(name: String) = name.isNotBlank() && cleanProfileName(name) == name

internal fun validComposeLabel(value: String) = value.isNotBlank() && value.trim() == value &&
    value.toByteArray().size <= 256 && "://" !in value && value.none { it in ",?@" || it.isISOControl() }

internal fun validComposeGroup(value: String) = validComposeLabel(value) && !value.startsWith('[') &&
    value !in setOf("DIRECT", "REJECT", "GLOBAL", "PASS", "COMPATIBLE", "REJECT-DROP")

private fun decimal(value: String, max: Int) = value.toIntOrNull()?.let { it in 0..max && it.toString() == value } == true

private fun ipv4(value: String) = value.split('.').let { it.size == 4 && it.all { part -> decimal(part, 255) } }

// Parse literals only: no DNS lookups, scope IDs, or IPv4-mapped address conversion.
private fun ipv6(value: String): Boolean {
    if (':' !in value || ":::" in value) return false
    val address = if ('.' in value) {
        if (!ipv4(value.substringAfterLast(':'))) return false
        value.substringBeforeLast(':') + ":0:0"
    } else value
    val sides = address.split("::")
    if (sides.size > 2) return false
    val parts = sides.filter(String::isNotEmpty).flatMap { it.split(':') }
    return (if (sides.size == 2) parts.size < 8 else parts.size == 8) &&
        parts.all { it.length in 1..4 && it.all { c -> c in "0123456789abcdefABCDEF" } }
}

internal fun validComposeRule(type: String, value: String): Boolean {
    if (type !in composeRuleTypes || !validComposeLabel(value)) return false
    if (!type.startsWith("IP-CIDR")) return value.none { it in " /\\()" }
    val v6 = type == "IP-CIDR6"
    val address = value.substringBefore('/')
    return decimal(value.substringAfter('/', ""), if (v6) 128 else 32) &&
        if (v6) ipv6(address) else ipv4(address)
}

internal fun String.pin(sources: List<String>): MissingPin {
    val slot = substringBefore("] ").removePrefix("[").toIntOrNull()
    require(slot != null && slot in 1..sources.size && startsWith("[$slot] "))
    val name = substringAfter("] ")
    require(validComposeLabel(name))
    return MissingPin(sources[slot - 1], name)
}

internal data class ComposeProfilePlan(
    val sources: List<String> = emptyList(),
    val groups: List<ComposeProfileGroup> = listOf(ComposeProfileGroup("Proxy", true)),
    val rules: List<ComposeProfileRule> = emptyList(),
    val target: String = "Proxy",
) {
    val targets get() = groups.map { it.name } + listOf("DIRECT", "REJECT")

    // A node's numeric prefix identifies its source slot. Never reassign a
    // pinned node to a different source when the source order changes.
    fun withSources(ids: List<String>) =
        copy(sources = ids, groups = groups.map { it.remap(sources, ids) })

    fun group(index: Int, next: ComposeProfileGroup?): ComposeProfilePlan {
        require(index in 0..groups.size)
        if (next != null) {
            require(validComposeGroup(next.name) && groups.indices.none { it != index && groups[it].name == next.name })
        }
        if (index == groups.size) {
            require(groups.size < 32)
            return copy(groups = groups + requireNotNull(next))
        }
        val old = groups[index].name
        if (next == null) {
            require(groups.size > 1 && target != old && rules.none { it.target == old })
            return copy(groups = groups.filterIndexed { i, _ -> i != index })
        }
        return copy(
            groups = groups.toMutableList().apply { set(index, groups[index].edited(next, sources)) },
            rules = rules.map { if (it.target == old) it.copy(target = next.name) else it },
            target = if (target == old) next.name else target,
        )
    }

    fun encode(): JSONObject {
        checkSources(sources)
        require(groups.size in 1..32 && groups.distinctBy { it.name }.size == groups.size)
        require(rules.size <= 256 && target in targets)
        val pinned = mutableSetOf<String>()
        var remaining = PLAN_LIMIT
        return JSONObject().put("sources", JSONArray(sources)).put("target", target)
            .put("groups", JSONArray(groups.map {
                require(validComposeGroup(it.name) && it.detached.isEmpty() && it.all == it.nodes.isEmpty())
                require(it.nodes.size <= 4096 && it.nodes.distinct().size == it.nodes.size)
                it.nodes.forEach { node ->
                    remaining -= node.toByteArray().size + 2
                    if (remaining < 0) throw CompositeTooLarge()
                    pinned += node
                    require(pinned.size <= 4096)
                    node.pin(sources)
                }
                JSONObject().put("name", it.name).put("all", it.all).put("nodes", JSONArray(it.nodes))
            })).put("rules", JSONArray(rules.map {
                require(validComposeRule(it.type, it.value) && it.target in targets)
                "${it.type},${it.value},${it.target}"
            })).also { if (it.toString().toByteArray().size > PLAN_LIMIT) throw CompositeTooLarge() }
    }

    companion object {
        fun decode(text: String): ComposeProfilePlan = try {
            parse(text)
        } catch (_: Exception) {
            // JSON exceptions can include the complete plan.
            throw IllegalArgumentException()
        }

        private fun parse(text: String): ComposeProfilePlan {
            require(text.length <= PLAN_LIMIT && text.toByteArray().size <= PLAN_LIMIT)
            // Bound recursion before Android's JSONTokener parses metadata.
            var depth = 0
            var members = 0
            var quoted = false
            var escape = false
            for (c in text) when {
                escape -> escape = false
                quoted && c == '\\' -> escape = true
                c == '"' -> quoted = !quoted
                !quoted && c in "[{" -> require(++depth <= 4)
                !quoted && c in "]}" -> require(--depth >= 0)
                !quoted && c == ':' -> members++
                !quoted -> require(c in " \t\r\n,truefals")
            }
            require(!quoted && depth == 0)
            val input = JSONTokener(text)
            val obj = JSONObject(input)
            require(input.nextClean() == '\u0000' && obj.length() == 4)
            val groups = obj.getJSONArray("groups")
            require(groups.length() in 1..32)
            // Android silently overwrites duplicate object members.
            require(members == 4 + 3 * groups.length())
            return ComposeProfilePlan(
                obj.getJSONArray("sources").strings(16),
                List(groups.length()) { i ->
                    val group = groups.getJSONObject(i)
                    require(group.length() == 3)
                    ComposeProfileGroup(group.get("name") as String, group.get("all") as Boolean,
                        group.getJSONArray("nodes").strings(4096))
                },
                obj.getJSONArray("rules").strings(256).map {
                    val fields = it.split(',', limit = 4)
                    require(fields.size == 3)
                    ComposeProfileRule(fields[0], fields[1], fields[2])
                },
                obj.get("target") as String,
            ).also { it.encode() }
        }
    }
}

private fun JSONArray.strings(max: Int): List<String> {
    require(length() <= max)
    return List(length()) { get(it) as String }
}

private fun Context.composeRequest(operation: String, args: JSONObject): JSONObject {
    val options = JSONObject().put("directory", noBackupFilesDir.canonicalPath)
        .put("kernel", coreFile().read().kernel.id)
        .put("operation", operation).put("args", args)
    return ProfileBridge.query("composite", options).checkedCoreResult()
}

internal fun ProfileStore.checkCompositeSources(
    ids: List<String>, original: ProfileInfo? = null,
): Map<String, String> {
    checkSources(ids)
    val available = list().associateBy { it.id }
    if (original != null) {
        if (available[original.id]?.revision != original.revision) throw ProfileConflict()
        require(original.host == null && composite(original) != null)
    }
    return ids.associateWith { id ->
        val source = available[id] ?: throw MissingCompositeSource()
        if (id == original?.id || source.composited) throw MissingCompositeSource()
        if (source.encrypted) throw EncryptedProfile()
        source.revision
    }
}

internal fun Context.composeNodes(ids: List<String>, original: ProfileInfo? = null): List<String> {
    profileStore().checkCompositeSources(ids, original)
    return composeRequest("preview", JSONObject().put("sources", JSONArray(ids))).getJSONArray("nodes").strings(4096)
}

internal fun Context.generateComposite(args: JSONObject, commit: (File) -> Unit) {
    val root = noBackupFilesDir.canonicalFile
    ProfileStaging.withOperation(root) { operation ->
        val staged = File(root, ".composite-$operation")
        composeRequest(operation, args)
        require(staged.canonicalFile == staged && staged.isFile)
        commit(staged)
    }
}

internal fun ProfileStore.saveComposite(
    original: ProfileInfo?, name: String, plan: ComposeProfilePlan,
    generate: (JSONObject, (File) -> Unit) -> Unit,
) {
    require(validCompositeName(name))
    val args = plan.encode()
    val metadata = args.toString()
    val revisions = checkCompositeSources(plan.sources, original)
    generate(args) {
        validateCandidate(it, original)
        if (original == null) install(it, name, composite = metadata, sourceRevisions = revisions)
        else updateComposite(original, it, name, metadata, revisions)
    }
}

internal fun Context.saveComposite(original: ProfileInfo?, name: String, plan: ComposeProfilePlan) =
    profileStore().saveComposite(original, name, plan, this::generateComposite)

internal fun Context.createComposite(name: String, plan: ComposeProfilePlan) = saveComposite(null, name, plan)

// Called by the service with the session lease held. Only profile metadata
// written by saveComposite grants authority to read other configurations.
internal fun Context.refreshCompositeBeforeSession(
    store: ProfileStore, active: ProfileInfo, overrides: JSONObject,
): List<String> {
    val metadata = store.composite(active) ?: return emptyList()
    val plan = ComposeProfilePlan.decode(metadata)
    store.checkCompositeSources(plan.sources, active)
    generateComposite(plan.encode()) { store.publishSessionComposite(active, it, overrides) }
    return plan.sources
}
