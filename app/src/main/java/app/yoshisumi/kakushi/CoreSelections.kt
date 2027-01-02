package app.yoshisumi.kakushi

import org.json.JSONObject
import java.io.File

// Import only manual choices from the legacy cache, once per profile.
internal class CoreSelections(
    base: File, private val profile: File, private val sources: List<String> = emptyList(),
    kernel: Kernel = Kernel.CONCORD,
) {
    private val directory = File(base.canonicalFile, "concord/${profile.name}")
    private val original = File(directory, ".kakushi-selections.json")
    private val file = when (kernel) {
        Kernel.CONCORD -> original
        Kernel.KAKUSU -> File(directory, ".kakushi-selections-kakusu.json")
    }
    private var values = JSONObject()

    fun open(legacy: () -> JSONObject = {
        ProfileBridge.query("cachedSelections", JSONObject().put("directory", profile.path))
            .checkedCoreResult().getJSONObject("selections")
    }) {
        try {
            require(file.canonicalFile == file.absoluteFile)
            val migrate = !file.exists()
            // Seed Kakusu once from the old snapshot. Never copy a later
            // Naive-only choice back into Concord or erase it on a switch.
            val source = if (migrate) original else file
            val saved = if (!source.exists()) legacy() else {
                require(source.canonicalFile == source && source.isFile && source.length() in 2..LIMIT)
                JSONObject(source.readText())
            }
            require(saved.length() <= 4096)
            values = JSONObject()
            saved.keys().forEach { group ->
                require(group.isNotEmpty())
                val target = when (val value = saved.get(group)) {
                    is String -> value.also {
                        // A detached profile may have been edited and then
                        // restored. Never guess which source owned a bare slot.
                        require(it.isNotEmpty() && (sources.isEmpty() || !it.startsWith('[')))
                    }
                    is JSONObject -> {
                        val index = sources.indexOf(value.get("source") as String)
                        val name = value.get("name") as String
                        require(index >= 0 && value.length() == 2 && validComposeLabel(name))
                        "[${index + 1}] $name"
                    }
                    else -> throw CoreFailure("selection")
                }
                values.put(group, target)
            }
            if (migrate) save(values)
        } catch (failure: CoreFailure) {
            throw failure
        } catch (_: Exception) {
            throw CoreFailure("selection")
        }
    }

    fun current() = values

    fun select(group: String, node: String) {
        require(group.isNotEmpty() && node.isNotEmpty())
        val next = JSONObject(values.toString()).put(group, node)
        save(next)
    }

    // Writing an explicit empty snapshot also suppresses a stale pre-0.3
    // cache.db on the next startup. Never delete unrelated core caches.
    fun reset() = save(JSONObject())

    private fun save(next: JSONObject) {
        try {
            // The [n] labels exist only in the generated YAML. Store a stable
            // source ID alongside the original name so a later reorder/undo
            // cannot silently select a different provider's same-named node.
            val snapshot = if (sources.isEmpty()) next else JSONObject().apply {
                next.keys().forEach { group ->
                    val target = next.getString(group)
                    if (!target.startsWith('[')) put(group, target) else {
                        val pin = target.pin(sources)
                        put(group, JSONObject().put("source", pin.source).put("name", pin.name))
                    }
                }
            }
            val data = snapshot.toString().encodeToByteArray()
            require(next.length() <= 4096 && data.size <= LIMIT)
            require(file.canonicalFile == file.absoluteFile)
            check(directory.isDirectory || directory.mkdirs())
            file.atomicWrite { it.write(data) }
            values = next
        } catch (_: Exception) {
            throw CoreFailure("selection")
        }
    }

    private companion object { const val LIMIT = 512 * 1024L }
}
