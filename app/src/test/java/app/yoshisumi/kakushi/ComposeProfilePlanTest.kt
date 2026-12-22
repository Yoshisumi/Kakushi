package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComposeProfilePlanTest {
    @get:Rule val temp = TemporaryFolder()
    private val source = "12345678-1234-1234-1234-123456789abc"

    @Test fun roundTripPreservesSourceOrderPinnedNamesAndRuleOrder() {
        val saved = ComposeProfilePlan(
            listOf(source, "legacy"),
            listOf(ComposeProfileGroup("Work", false, listOf("[2] Tokyo", "[1] [x] \"大阪\"")), ComposeProfileGroup("Proxy", true)),
            listOf(ComposeProfileRule("IP-CIDR6", "2001:db8::/32", "Work"), ComposeProfileRule("DOMAIN", "example.org", "DIRECT")),
            "REJECT",
        )
        val opened = ComposeProfilePlan.decode(saved.encode().toString())
        assertEquals(saved, opened)
        val changed = opened.withSources(listOf("legacy"))
        assertEquals(listOf(MissingPin(source, "[x] \"大阪\"")), changed.groups.first().detached)
        assertThrows(IllegalArgumentException::class.java) { changed.encode() }
        assertEquals(saved, changed.withSources(saved.sources))
    }

    @Test fun malformedPlansAndRuleInjectionAreRejected() {
        val plan = ComposeProfilePlan(listOf("legacy"))
        val text = plan.encode().toString()
        val invalid = listOf(
            text + "{}", "[".repeat(10000), " ".repeat(262145),
            "{\"target\":\"REJECT\"," + text.drop(1),
            text.replace("legacy", "../other"), text.replace("legacy", source.uppercase()),
            text.replace("true", "\"true\""), text.replace("\"legacy\"", "123"),
            plan.encode().put("target", "Missing").toString(),
            plan.encode().apply { getJSONArray("sources").put("legacy") }.toString(),
            plan.encode().apply { getJSONArray("rules").put("DOMAIN,x,DIRECT,REJECT") }.toString(),
            plan.encode().apply { getJSONArray("rules").put("DOMAIN,x,Unknown") }.toString(),
            plan.encode().apply { getJSONArray("rules").put("MATCH,x,DIRECT") }.toString(),
            plan.encode().apply { getJSONArray("groups").getJSONObject(0).put("all", false) }.toString(),
        )
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { ComposeProfilePlan.decode(it) } }
        listOf("[0] x", "[2] x", "[01] x", "[1] ", "[1] a,b", "x").forEach {
            assertThrows(IllegalArgumentException::class.java) {
                plan.group(0, ComposeProfileGroup("Proxy", false, listOf(it))).encode()
            }
        }
        val pin = ComposeProfileGroup("Proxy", false, listOf("[1] x", "[1] x"))
        assertThrows(IllegalArgumentException::class.java) { plan.group(0, pin).encode() }
        assertThrows(IllegalArgumentException::class.java) { plan.copy(groups = plan.groups + plan.groups).encode() }
        val rule = ComposeProfileRule("DOMAIN", "example.org", "Proxy")
        assertThrows(IllegalArgumentException::class.java) { plan.copy(rules = List(257) { rule }).encode() }
        val large = List(1200) { "[1] $it${"a".repeat(230)}" }
        assertThrows(CompositeTooLarge::class.java) { plan.group(0, pin.copy(nodes = large)).encode() }
    }

    @Test fun rulesMatchLiteralAddressFamiliesAndNativeSyntax() {
        assertTrue(validComposeRule("IP-CIDR", "192.0.2.1/32"))
        listOf("::/0", "::ffff:192.0.2.1/128", "1:2:3:4:5:6:7:8/64").forEach {
            assertTrue(validComposeRule("IP-CIDR6", it))
            assertFalse(validComposeRule("IP-CIDR", it))
        }
        listOf("example.org/24", "10.1/8", "1.2.3.4/33", "01.2.3.4/8", "256.0.0.0/8", "1.2.3.4/08",
            "1::2::3/8", "::1/129", "::1%zone/128", "1:2:3:4:5:6:7:8::/0").forEach {
            assertFalse(validComposeRule("IP-CIDR", it))
            assertFalse(validComposeRule("IP-CIDR6", it))
        }
        listOf("a b", "a/b", "a\\b", "(a)", "a,b", "a\nb").forEach { assertFalse(validComposeRule("DOMAIN", it)) }
    }

    @Test fun reopeningRenamingAndChangingSourcesKeepsOriginalIdSelectionAndExtraRules() {
        val store = ProfileStore(temp.root) { "Legacy" }
        fun add(name: String): ProfileInfo {
            store.stage("mode: direct".byteInputStream(), true) { store.install(it, name) }
            return store.list().single { it.active }
        }
        val a = add("A")
        val b = add("B")
        val initial = ComposeProfilePlan(listOf(a.id), rules = listOf(ComposeProfileRule("DOMAIN", "example.org", "Proxy")))
        store.saveComposite(null, "First", initial) { _, commit -> store.stage("mode: rule".byteInputStream(), true, block = commit) }
        val created = store.list().single { it.active }
        val extra = listOf("DOMAIN,example.net,DIRECT")
        store.setExtraRules(created, extra)
        store.select(a)
        val original = store.list().single { it.composited }
        val reopened = ComposeProfilePlan.decode(requireNotNull(store.composite(original)))
        val edited = reopened.withSources(listOf(b.id)).group(0, ComposeProfileGroup("Office", true))
        store.saveComposite(original, "Second", edited) { args, commit ->
            assertEquals(edited, ComposeProfilePlan.decode(args.toString()))
            store.stage("mode: rule\n# updated".byteInputStream(), true, block = commit)
        }
        val after = store.list()
        assertEquals(3, after.size)
        assertEquals(a.id, after.single { it.active }.id)
        val current = after.single { it.composited }
        assertEquals(created.id, current.id)
        assertEquals("Second", current.name)
        assertEquals("mode: rule\n# updated", store.read(current, CONFIG))
        assertEquals(extra, store.extraRules(current))
        assertEquals(edited, ComposeProfilePlan.decode(requireNotNull(store.composite(current))))
        assertThrows(ProfileConflict::class.java) { store.saveComposite(original, "Stale", edited) { _, _ -> fail() } }
        assertThrows(IllegalArgumentException::class.java) { store.saveComposite(current, " ", edited) { _, _ -> fail() } }
        assertThrows(IllegalArgumentException::class.java) { store.checkCompositeSources(listOf(current.id), current) }
        assertThrows(IllegalArgumentException::class.java) { store.checkCompositeSources(listOf(current.id)) }
        assertThrows(IllegalArgumentException::class.java) { store.checkCompositeSources(listOf(source)) }
        assertThrows(IllegalArgumentException::class.java) { store.saveComposite(a, "Other", edited) { _, _ -> fail() } }
    }

    @Test fun sourceRefreshDuringGenerationRejectsBothCreationAndEdit() {
        val store = ProfileStore(temp.root) { "Legacy" }
        val url = "https://source.invalid/"
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Remote", url) }
        val id = store.list().single().id
        val plan = ComposeProfilePlan(listOf(id))
        fun conflict(original: ProfileInfo?, mode: String) {
            val source = store.list().single { it.id == id }
            val stale = store.read(source, CONFIG)
            assertThrows(ProfileConflict::class.java) {
                store.saveComposite(original, "Stale", plan) { _, commit ->
                    store.stage(stale.byteInputStream(), true) { generated ->
                        store.stage("mode: $mode".byteInputStream(), true) {
                            store.refresh(source, it, url, null, source.name, 0)
                        }
                        commit(generated)
                    }
                }
            }
            assertEquals("mode: $mode", store.read(store.list().single { it.id == id }, CONFIG))
        }
        conflict(null, "direct")
        assertEquals(id, store.list().single().id)
        store.saveComposite(null, "Original", plan) { _, commit ->
            store.stage("mode: rule".byteInputStream(), true, block = commit)
        }
        val original = store.list().single { it.active }
        conflict(original, "global")
        assertEquals(original, store.list().single { it.active })
        assertEquals("mode: rule", store.read(original, CONFIG))
        assertFalse(store.canRestore(original))
    }

    @Test fun removingASourceCannotReassignItsPinnedNodes() {
        val original = ComposeProfilePlan(
            sources = listOf("first", "second"),
            groups = listOf(ComposeProfileGroup("Proxy", false, listOf("[1] Tokyo", "[2] Tokyo", "[2] [x] Osaka"))),
        )
        val changed = original.withSources(listOf("second"))
        assertEquals(listOf("[1] Tokyo", "[1] [x] Osaka"), changed.groups.single().nodes)
        assertTrue(changed.withSources(listOf("third")).groups.single().nodes.isEmpty())
    }

    @Test fun restoringInterleavedPinsInReverseOrderKeepsDefaultAndOriginalNames() {
        val third = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val original = ComposeProfilePlan(
            listOf(source, "legacy", third),
            listOf(ComposeProfileGroup("Proxy", false,
                listOf("[1] Tokyo", "[2] Tokyo", "[3] [1] Tokyo", "[1] Osaka", "[2] Kyoto"))),
        )
        val empty = original.withSources(listOf("legacy", third)).withSources(emptyList())
        val partial = empty.withSources(listOf(third)).withSources(listOf(third, "legacy"))
        assertEquals(listOf("[2] Tokyo", "[1] [1] Tokyo", "[2] Kyoto"), partial.groups.single().nodes)
        assertThrows(IllegalArgumentException::class.java) { partial.encode() }
        val restored = partial.withSources(listOf(third, "legacy", source))
        assertEquals(listOf("[3] Tokyo", "[2] Tokyo", "[1] [1] Tokyo", "[3] Osaka", "[2] Kyoto"),
            restored.groups.single().nodes)
        assertEquals(restored, ComposeProfilePlan.decode(restored.encode().toString()))
        assertEquals(original, restored.withSources(original.sources))
    }

    @Test fun editingWhileDetachedDropsRemovedPinsAndAppendsNewPinsAfterSurvivors() {
        val replacement = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        val initial = ComposeProfilePlan(
            listOf(source, "legacy"),
            listOf(ComposeProfileGroup("Proxy", false,
                listOf("[1] Tokyo", "[2] Drop", "[1] Remove", "[2] Keep", "[1] Osaka"))),
        )
        val draft = initial.withSources(listOf(replacement, "legacy"))
        assertEquals(listOf("[2] Drop", "[2] Keep"), draft.groups.single().nodes)
        val edited = draft.group(0, ComposeProfileGroup("Work", false,
            listOf("[2] Keep", "[1] Tokyo", "[2] New"),
            draft.groups.single().detached.filterNot { it.name == "Remove" }))
        assertThrows(IllegalArgumentException::class.java) { edited.encode() }
        val restored = edited.withSources(listOf(replacement)).withSources(listOf("legacy", source, replacement))
        assertEquals(listOf("[2] Tokyo", "[1] Keep", "[2] Osaka", "[3] Tokyo", "[1] New"),
            restored.groups.single().nodes)
        assertEquals(restored, ComposeProfilePlan.decode(restored.encode().toString()))
        val cleared = edited.group(0, ComposeProfileGroup("Work", true)).withSources(initial.sources)
        assertEquals(ComposeProfileGroup("Work", true), cleared.groups.single())
    }

    @Test fun renameUpdatesRulesAndMatchWithoutBreakingReferences() {
        val original = ComposeProfilePlan(rules = listOf(ComposeProfileRule("DOMAIN", "example.com", "Proxy")))
            .group(1, ComposeProfileGroup("Work", true))
        val changed = original.group(0, ComposeProfileGroup("Personal", true))
        assertEquals("Personal", changed.target)
        assertEquals("Personal", changed.rules.single().target)
        assertThrows(IllegalArgumentException::class.java) { changed.group(0, null) }
        assertEquals(1, changed.group(1, null).groups.size)
    }

    @Test fun labelsCannotInjectRulesOrImpersonateGeneratedNames() {
        listOf("REJECT", "[1] A", "a,b", "a\nb", "https://example.com", " ", "x".repeat(257)).forEach {
            assertFalse(validComposeGroup(it))
        }
        assertTrue(validComposeGroup("手动选择"))
    }
}
