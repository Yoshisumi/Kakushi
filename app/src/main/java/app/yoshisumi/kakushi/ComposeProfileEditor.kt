package app.yoshisumi.kakushi

import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal val compositeIO = Dispatchers.IO.limitedParallelism(1)

// Memory only: neither the plan nor the text in open dialogs belongs in saved state.
internal class ComposeProfileEditor : ViewModel() {
    var original by mutableStateOf<ProfileInfo?>(null)
        private set
    private var baseline = ComposeProfilePlan()
    var name by mutableStateOf("")
    var plan by mutableStateOf(baseline)
    val dirty by derivedStateOf { name != original?.name.orEmpty() || plan != baseline }
    var group by mutableStateOf<ComposeGroupDraft?>(null)
    var rule by mutableStateOf<ComposeRuleDraft?>(null)
    var confirming by mutableStateOf(false)
    var error by mutableStateOf<Int?>(null)
    var busy by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    var activeName: String? = null
        private set

    fun loaded(profile: ProfileInfo, savedPlan: ComposeProfilePlan) {
        if (original != null) return
        baseline = savedPlan
        plan = savedPlan
        name = profile.name
        original = profile
    }

    fun requestBack(): Boolean {
        if (busy || confirming || group != null || rule != null || error != null) return false
        if (!dirty) return true
        confirming = true
        return false
    }

    fun save(context: Context) {
        if (busy || confirming || group != null || rule != null || error != null) return
        val app = context.applicationContext
        val editing = original
        val label = name.trim()
        val snapshot = plan
        busy = true
        viewModelScope.launch {
            try {
                activeName = withContext(compositeIO) {
                    app.saveComposite(editing, label, snapshot)
                    if (editing == null) label else app.profileName()
                }
                saved = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: ProfileBusy) {
                error = R.string.p_disconnect
            } catch (_: ProfileConflict) {
                error = R.string.p_changed
            } catch (_: CompositeTooLarge) {
                error = R.string.cp_size
            } catch (_: LinkageError) {
                error = R.string.library_failed
            } catch (_: Exception) {
                error = R.string.cp_error
            } finally {
                // Keep both Save and Back locked until the current Activity finishes.
                if (!saved) busy = false
            }
        }
    }
}

internal class ComposeGroupDraft(val index: Int, private val old: ComposeProfileGroup?, available: Set<String>) {
    var name by mutableStateOf(old?.name.orEmpty())
    var all by mutableStateOf(old?.all ?: false)
    var search by mutableStateOf("")
    var detached by mutableStateOf(old?.detached.orEmpty())
    // Snapshot maps do not preserve insertion order. Keep priority separate from membership.
    private var sequence = old?.nodes.orEmpty().size.toLong()
    private val ranks = old?.nodes.orEmpty().mapIndexed { i, node -> node to i.toLong() }.toMutableStateMap()
    val count get() = ranks.size + detached.size
    val missing = mutableStateListOf<String>()
    val validSelection get() = all || (ranks.isNotEmpty() && missing.isEmpty() && detached.isEmpty())
    // toMap() returns the immutable backing snapshot in O(1). Searching alone
    // doesn't invalidate the candidate, even when it contains thousands of pins.
    val candidate by derivedStateOf {
        if (validSelection) ComposeGroupCandidate(index, name.trim(), all, ranks.toMap()) else null
    }

    init { missing.addAll(old?.nodes.orEmpty().filterNot(available::contains)) }

    fun refresh(available: Set<String>) {
        missing.clear()
        missing.addAll(ranks.keys.filterNot(available::contains).sortedBy { ranks[it] })
    }

    operator fun contains(node: String) = node in ranks

    fun select(node: String, checked: Boolean) {
        if (checked) {
            if (node !in ranks) ranks[node] = sequence++
        } else ranks.remove(node)
    }

    fun selectedCount(matches: List<String>) = matches.count(ranks.toMap()::containsKey)

    // The preview is unique and ordered. Only newly pinned nodes get a new priority.
    fun toggleMatches(matches: List<String>): Boolean? {
        if (all || matches.isEmpty()) return null
        val selected = ranks.toMap()
        val additions = buildMap {
            for (node in matches) if (node !in selected) put(node, sequence++)
        }
        if (additions.isEmpty()) ranks.keys.removeAll(matches.toSet()) else ranks.putAll(additions)
        return additions.isNotEmpty()
    }

    fun removeMissing(node: String) {
        select(node, false)
        missing.remove(node)
    }

    fun clear() {
        ranks.clear()
        missing.clear()
        detached = emptyList()
    }

    private fun ordered() = ranks.toMap().orderedPins()
    fun result() = if (all) ComposeProfileGroup(name.trim(), true)
        else ComposeProfileGroup(name.trim(), false, ordered(), detached)

    fun changed() = name != old?.name.orEmpty() || all != (old?.all ?: false) ||
        detached != old?.detached.orEmpty() || ordered() != old?.nodes.orEmpty()
}

private fun Map<String, Long>.orderedPins() = entries.sortedBy { it.value }.map { it.key }

internal class ComposeGroupCandidate(
    private val index: Int, private val name: String, private val all: Boolean,
    private val ranks: Map<String, Long>,
) {
    // Null means the actual serialized plan would exceed the metadata limit.
    suspend fun checkedGroup(plan: ComposeProfilePlan, available: Set<String>): ComposeProfileGroup? =
        withContext(Dispatchers.Default) {
            val group = ComposeProfileGroup(name, all, if (all) emptyList() else ranks.orderedPins())
            val next = plan.group(index, group)
            // Other groups can be repaired independently. Budget their surviving
            // pins only; the projection is never applied to the editor's plan.
            val budget = next.copy(groups = next.groups.mapIndexed { i, other ->
                if (i == index || other.all) other else {
                    val pins = other.nodes.filter(available::contains)
                    ComposeProfileGroup(other.name, pins.isEmpty(), pins)
                }
            })
            ensureActive()
            try {
                budget.encode()
                group
            } catch (_: CompositeTooLarge) {
                null
            }
        }
}

internal class ComposeRuleDraft(val index: Int, plan: ComposeProfilePlan) {
    private val old = plan.rules.getOrNull(index)
    private val initial = old ?: ComposeProfileRule(composeRuleTypes.first(), "", plan.target)
    var type by mutableStateOf(initial.type)
    var value by mutableStateOf(initial.value)
    var target by mutableStateOf(initial.target)
    var position by mutableIntStateOf(index)

    fun changed() = position != index || type != initial.type || value != initial.value || target != initial.target

    fun applyTo(plan: ComposeProfilePlan, delete: Boolean = false): ComposeProfilePlan {
        val updated = plan.rules.toMutableList()
        if (old != null) updated.removeAt(index)
        if (!delete) updated.add(position, ComposeProfileRule(type, value.trim(), target))
        return plan.copy(rules = updated)
    }
}

internal suspend fun filterComposeNodes(nodes: List<String>, query: String): List<String> {
    val terms = SearchTerms(query)
    if (terms.isEmpty) return nodes
    delay(150)
    return withContext(Dispatchers.Default) {
        nodes.filter {
            ensureActive()
            terms.matches(it)
        }
    }
}
