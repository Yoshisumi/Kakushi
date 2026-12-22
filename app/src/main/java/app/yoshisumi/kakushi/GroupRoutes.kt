package app.yoshisumi.kakushi

// Index only the group summaries. Each path is resolved once, without recursion
// or expanding the (potentially much larger) membership lists.
internal class GroupRoutes(groups: List<Group>) {
    private val byName = HashMap<String, Group>()
    private val resolved = HashMap<String, String?>()

    init {
        for (group in groups) {
            if (byName.put(group.title, group) != null || group.title.isBlank() ||
                group.selectedMember.isNullOrBlank() || group.type !in singleChoice
            ) resolved[group.title] = null
        }
        val path = ArrayList<String>()
        for (group in groups) {
            var name = group.title
            while (name !in resolved) {
                val next = byName[name] ?: break
                resolved[name] = null // Re-entering this path means a cycle.
                path.add(name)
                name = next.selected
            }
            // A name outside the snapshot is the last reported choice. It
            // might be a hidden group; never attempt to expand it further.
            val choice = if (name in resolved) resolved[name] else name
            for (title in path) resolved[title] = choice
            path.clear()
        }
    }

    fun selection(name: String, type: String): String? =
        if (byName[name]?.type == type) resolved[name] else null

    fun summary(group: Group): String {
        if (group.type !in singleChoice || group.selectedMember.isNullOrBlank()) return group.type
        val choice = resolved[group.title]
        return if (choice == null || choice == group.selected || byName[group.title] != group) group.selected
        else "${group.selected} → $choice"
    }

    private companion object {
        val singleChoice = setOf("Selector", "URLTest", "Fallback")
    }
}
