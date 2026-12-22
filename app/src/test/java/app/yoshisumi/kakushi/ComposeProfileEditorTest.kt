package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ComposeProfileEditorTest {
    @Test fun oversizedBatchRequiresReductionBeforeConfirmation() = runBlocking {
        val nodes = List(4096) { "[1] $it${"a".repeat(62)}" }
        val plan = ComposeProfilePlan(listOf("legacy"))
        val available = nodes.toSet()
        val draft = ComposeGroupDraft(0, plan.groups.single(), available)
        draft.all = false
        repeat(2) {
            draft.toggleMatches(nodes)
            assertThrows(CompositeTooLarge::class.java) { plan.group(0, draft.result()).encode() }
            val oversized = requireNotNull(draft.candidate)
            assertNull(oversized.checkedGroup(plan, available))
            draft.toggleMatches(nodes.takeLast(1024))
            val reduced = requireNotNull(draft.candidate)
            assertNotSame(oversized, reduced)
            assertEquals(nodes.take(3072), reduced.checkedGroup(plan, available)?.nodes)
            draft.toggleMatches(nodes.takeLast(1024))
            assertNull(draft.candidate!!.checkedGroup(plan, available))
            draft.all = true
            assertEquals(plan.groups.single(), draft.candidate!!.checkedGroup(plan, available))
            draft.all = false
            draft.clear()
            assertNull(draft.candidate)
        }
    }

    @Test fun budgetCountsEscapesRepeatedPinsAndRenamedRuleTargetsAndAllowsDeletion() = runBlocking {
        val nodes = List(2048) { "[1] $it${"\"".repeat(23)}" }
        val available = nodes.toSet()
        val other = ComposeProfileGroup("Other", false, nodes)
        val plan = ComposeProfilePlan(listOf("legacy"),
            rules = List(256) { ComposeProfileRule("DOMAIN", "example.org", "Proxy") }).group(1, other)
        val draft = ComposeGroupDraft(0, plan.groups.first(), available)
        draft.all = false
        draft.toggleMatches(nodes)
        assertEquals(draft.result(), draft.candidate!!.checkedGroup(plan, available))
        draft.name = "名".repeat(80)
        assertThrows(CompositeTooLarge::class.java) { plan.group(0, draft.result()).encode() }
        assertNull(draft.candidate!!.checkedGroup(plan, available))
        assertEquals(draft.result(), draft.candidate!!.checkedGroup(plan.group(1, null), available))
    }

    @Test fun exactLimitAllowsConfirmationAndSinglePinRemovalRestoresIt() = runBlocking {
        val plan = ComposeProfilePlan(listOf("legacy"))
        val base = List(4092) { "[1] $it".padEnd(61, 'x') }
        val bytes = plan.group(0, ComposeProfileGroup("Proxy", false, base)).encode().toString().toByteArray().size
        val last = "[1] last".padEnd(256 * 1024 - bytes - 3, 'y') // comma and two quotes
        val nodes = base + last
        val extra = "[1] extra"
        val available = nodes.toSet() + extra
        val draft = ComposeGroupDraft(0, plan.groups.single(), available)
        draft.all = false
        draft.toggleMatches(nodes)
        assertEquals(256 * 1024, plan.group(0, draft.result()).encode().toString().toByteArray().size)
        assertEquals(draft.result(), draft.candidate!!.checkedGroup(plan, available))
        draft.select(extra, true)
        assertNull(draft.candidate!!.checkedGroup(plan, available))
        draft.select(extra, false)
        assertEquals(nodes, draft.candidate!!.checkedGroup(plan, available)?.nodes)
    }

    @Test fun repairBudgetsOnlyLiveSiblingPinsWithoutChangingTheirDraft() = runBlocking {
        val nodes = List(4096) { "[1] $it${"x".repeat(32)}" }
        val available = nodes.toSet()
        val detached = listOf(MissingPin("removed", "x"))
        val stale = ComposeProfileGroup("Other", false, List(4096) { "[1] missing$it" }, detached)
        val plan = ComposeProfilePlan(listOf("legacy")).group(1, stale)
        val draft = ComposeGroupDraft(0, plan.groups.first(), available)
        draft.all = false
        draft.toggleMatches(nodes)
        val candidate = requireNotNull(draft.candidate)
        assertEquals(draft.result(), candidate.checkedGroup(plan, available))
        assertEquals(stale, plan.groups.last())
        val stillLarge = plan.copy(groups = listOf(plan.groups.first(), stale.copy(nodes = nodes)))
        assertNull(candidate.checkedGroup(stillLarge, available))
    }

    @Test fun confirmationSnapshotSurvivesSearchButNotSelectionChangesOrMissingPins() = runBlocking {
        val plan = ComposeProfilePlan(listOf("legacy"))
        val editor = ComposeProfileEditor()
        val profile = ProfileInfo("id", "Original", "rev", false, null, 0, 0, 0, null, false, true)
        editor.loaded(profile, plan)
        val nodes = listOf("[1] One", "[1] Two")
        val available = nodes.toSet()
        val draft = ComposeGroupDraft(0, plan.groups.first(), available)
        editor.group = draft
        draft.all = false
        draft.toggleMatches(nodes)
        val candidate = requireNotNull(draft.candidate)
        draft.search = "Two"
        assertSame(candidate, draft.candidate)
        draft.select(nodes.first(), false)
        draft.select(nodes.first(), true)
        assertNotSame(candidate, draft.candidate)
        assertEquals(nodes, candidate.checkedGroup(plan, available)?.nodes)
        assertEquals(nodes.reversed(), draft.candidate!!.checkedGroup(plan, available)?.nodes)
        editor.loaded(profile, plan)
        assertSame(draft, editor.group)
        draft.refresh(emptySet())
        assertNull(draft.candidate)
        draft.refresh(available)
        assertNotSame(candidate, draft.candidate)
        assertEquals("Two", draft.search)
        assertEquals(nodes.reversed(), draft.candidate!!.checkedGroup(plan, available)?.nodes)
        draft.detached = listOf(MissingPin("lost", "x"))
        assertNull(draft.candidate)
    }

    @Test fun partialMatchAppendsOnlyNewPinsThenRemovesOnlyMatches() {
        val nodes = listOf("[1] A", "[2] A", "[1] B", "[2] B", "[2] C")
        val initial = listOf(nodes[4], nodes[1], nodes[2])
        val draft = ComposeGroupDraft(0, ComposeProfileGroup("Proxy", false, initial), nodes.toSet())
        val matches = listOf(nodes[0], nodes[1], nodes[3])
        assertNull(draft.toggleMatches(emptyList()))
        assertFalse(draft.changed())
        assertEquals(1, draft.selectedCount(matches))
        assertEquals(true, draft.toggleMatches(matches))
        assertEquals(initial + nodes[0] + nodes[3], draft.result().nodes)
        assertEquals(3, draft.selectedCount(matches))
        assertEquals(false, draft.toggleMatches(matches))
        assertEquals(listOf(nodes[4], nodes[2]), draft.result().nodes)
        assertEquals(0, draft.selectedCount(matches))
        assertTrue(draft.validSelection)
    }

    @Test fun bulkChangesKeepMissingAndDetachedPinsInvalidUntilResolved() {
        val pin = MissingPin("A", "x")
        val old = ComposeProfileGroup("Proxy", false, listOf("[1] gone"), listOf(pin))
        val matches = listOf("[1] x")
        val draft = ComposeGroupDraft(0, old, matches.toSet())
        draft.toggleMatches(matches)
        draft.toggleMatches(matches)
        assertFalse(draft.changed())
        assertEquals(old.nodes, draft.missing.toList())
        assertEquals(old.detached, draft.detached)
        draft.toggleMatches(matches)
        draft.removeMissing(old.nodes.single())
        assertFalse(draft.validSelection)
        draft.detached = emptyList()
        assertTrue(draft.validSelection)
        draft.refresh(emptySet())
        assertFalse(draft.validSelection)
    }

    @Test fun selectingEveryCurrentNodeStillPinsOnlyThatSnapshot() {
        val nodes = List(4096) { "[1] node$it" }
        val draft = ComposeGroupDraft(0, null, nodes.toSet())
        assertFalse(draft.validSelection)
        draft.toggleMatches(nodes)
        draft.refresh(nodes.toSet() + "[1] new")
        assertFalse(draft.result().all)
        assertEquals(nodes, draft.result().nodes)
        draft.all = true
        assertNull(draft.toggleMatches(nodes))
        assertTrue(draft.result().all)
        assertTrue(draft.result().nodes.isEmpty())
        draft.all = false
        assertEquals(nodes, draft.result().nodes)
        draft.toggleMatches(nodes)
        assertFalse(draft.validSelection)
        assertEquals(0, draft.count)
    }

    @Test fun retainedDraftIgnoresReloadAndRestoringInitialValuesAllowsBack() {
        val editor = ComposeProfileEditor()
        assertTrue(editor.requestBack())
        val profile = ProfileInfo("id", "Original", "rev", false, null, 0, 0, 0, null, false, true)
        val plan = ComposeProfilePlan(listOf("legacy"))
        editor.loaded(profile, plan)
        assertFalse(editor.dirty)
        editor.name = "Draft"
        assertFalse(editor.requestBack())
        assertTrue(editor.confirming)
        editor.confirming = false
        editor.plan = plan.withSources(emptyList())
        editor.loaded(profile.copy(revision = "changed"), plan)
        assertEquals(profile, editor.original)
        assertEquals("Draft", editor.name)
        assertTrue(editor.plan.sources.isEmpty())
        editor.name = profile.name
        assertTrue(editor.dirty)
        editor.plan = editor.plan.withSources(plan.sources)
        assertTrue(editor.requestBack())
    }

    @Test fun sameNamedNodesKeepSourceAndPriorityAcrossDetachEditAndReattach() {
        val initial = ComposeProfilePlan(listOf("A", "B"), listOf(
            ComposeProfileGroup("Proxy", false, listOf("[1] x", "[2] x", "[1] y"))
        ))
        val single = initial.withSources(listOf("B"))
        val draft = ComposeGroupDraft(0, single.groups.single(), setOf("[1] x", "[1] y"))
        assertFalse(draft.changed())
        assertEquals(3, draft.count)
        draft.detached = draft.detached - MissingPin("A", "y")
        draft.select("[1] y", true)
        val restored = single.group(0, draft.result()).withSources(listOf("B", "A"))
        assertEquals(listOf("[2] x", "[1] x", "[1] y"), restored.groups.single().nodes)
        assertTrue(restored.groups.single().detached.isEmpty())
    }

    @Test fun refreshAndReselectRespectMissingPinsAndClickOrder() {
        val nodes = List(4096) { "[1] n$it" }
        val draft = ComposeGroupDraft(0, ComposeProfileGroup("Proxy", false, nodes), nodes.toSet())
        draft.search = "n12"
        assertFalse(draft.changed())
        draft.refresh(nodes.drop(2).toSet())
        assertEquals(nodes.take(2), draft.missing.toList())
        draft.removeMissing(nodes[0])
        draft.refresh(nodes.toSet())
        assertTrue(draft.missing.isEmpty())
        draft.select(nodes[1], false)
        draft.select(nodes[1], true)
        draft.select(nodes[1], true)
        assertEquals(nodes.drop(2) + nodes[1], draft.result().nodes)
        draft.clear()
        assertEquals(0, draft.count)
        assertTrue(draft.result().nodes.isEmpty())
    }

    @Test fun ruleEditMovesToFinalPositionAndDeleteUsesOriginalIndex() {
        val rules = listOf("a", "b", "c").map { ComposeProfileRule("DOMAIN", it, "Proxy") }
        val plan = ComposeProfilePlan(rules = rules)
        val draft = ComposeRuleDraft(0, plan)
        assertFalse(draft.changed())
        draft.position = 2
        assertTrue(draft.changed())
        draft.value = " d "
        assertEquals(listOf("b", "c", "d"), draft.applyTo(plan).rules.map { it.value })
        assertEquals(rules.drop(1), draft.applyTo(plan, delete = true).rules)
        assertEquals(rules, plan.rules)
    }

    @Test fun filteringPreservesSourceOrderAndMatchesAllTerms() = runBlocking {
        val nodes = listOf("[2] West Alpha", "[1] WEST", "[1] alpha West")
        assertSame(nodes, filterComposeNodes(nodes, "   "))
        assertEquals(listOf(nodes.first(), nodes.last()), filterComposeNodes(nodes, "west  ALPHA"))
    }
}
