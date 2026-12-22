package app.yoshisumi.kakushi

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileValidationTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun requireAdapters() {
        assumeTrue(!System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        assumeTrue(!System.getenv("KAKUSHI_CONCORD_JNI").isNullOrBlank())
    }

    private val base = "proxies: [{type: socks5, name: node, server: example.test, port: 1080}]\n"

    @Test fun rejectBrokenRulesAndDroppedOutboundsBeforeSubscriptionPublication() {
        val file = temp.newFile(CONFIG)
        fun validate(source: String): JSONObject {
            file.writeText(source)
            return ProfileBridge.query("validate", JSONObject().put("directory", file.canonicalPath)
                .put("subscription", true))
        }
        assertEquals(0, validate(base + "rules: ['MATCH,node']").length())
        for (line in listOf("DOMAIN,only", "MATCH,missing", "DOMAIN-SUFFIX,+.example.test,REJECT",
            "NETWORK,icmp,DIRECT", "IP-CIDR,10.0.0.0/33,DIRECT", "DOMAIN-REGEX,(abc,DIRECT")) {
            val result = validate(base + "rules: ['$line', 'MATCH,node']")
            assertEquals(1, result.length())
            assertTrue(result.optString("error") in setOf("profile", "concord_incompatible"))
        }
        assertTrue(validate(base.replace("socks5", "not-a-protocol")).has("error"))
        val generated = ByteArray(16).also(java.security.SecureRandom()::nextBytes).toHexString()
        fun ss(method: String) = validate(base.replace("type: socks5",
            "type: ss, cipher: $method, password: '$generated'"))
        assertEquals(0, ss("aes-128-gcm").length())
        assertEquals("concord_incompatible", ss("aes-192-gcm").optString("error"))
        assertEquals(listOf(CONFIG), temp.root.list()?.toList())
    }

    @Test fun automaticRefreshKeepsLastGoodFileHistoryAndMetadataOnValidationFailure() {
        val store = ProfileStore(temp.root, ::validateProfile) { "Legacy" }
        val source = "https://source.invalid/nodes"
        val initial = base + "rules: ['MATCH,node']"
        store.stageLinks(initial.byteInputStream(), subscription = true) { store.install(it, "Local", source) }
        store.setExtraRules(store.list().single(), listOf("DOMAIN,app.example.test,node"))
        fun refresh(text: String) {
            val profile = store.list().single()
            store.stageLinks(text.byteInputStream(), subscription = true, replacing = profile) {
                store.refresh(profile, it, source, null, "Refreshed", 30)
            }
        }
        fun candidate(normal: String = "sites,other", proxy: String = "other,sites") = base + """
            dns:
              enable: true
              nameserver: [127.0.0.1]
              proxy-server-nameserver: [127.0.0.1]
              nameserver-policy: {'rule-set:$normal': [127.0.0.1]}
              proxy-server-nameserver-policy: {'rule-set:$proxy': [127.0.0.1]}
        """.trimIndent() + "\n" + inlineRules
        val valid = candidate()
        refresh(valid)
        val before = store.list().single()
        val previous = File(temp.root, "profiles/${before.id}.previous")
        val local = base + "rule-providers: {p: {type: file, path: ./rules.yaml, behavior: domain}}\n" +
            "rules: ['RULE-SET,p,REJECT', 'MATCH,node']"
        val invalid = listOf(
            local, base + "rules: ['DOMAIN,only']", valid.replace("name: node", "name: gone"),
            candidate(normal = "missing"), candidate(normal = "sites,missing"),
            candidate(proxy = "missing"), candidate(proxy = "other,missing"),
        )
        for (text in invalid + mixedInvalidRules(valid)) {
            assertThrows(IllegalArgumentException::class.java) { refresh(text) }
            assertEquals(before, store.list().single())
            assertEquals(valid, store.read(before, CONFIG))
            assertEquals(initial, previous.readText())
        }
        store.write(before, "rules.yaml", "payload: [example.test]".byteInputStream(), create = true)
        refresh(local)
        val after = store.list().single()
        assertEquals(local, store.read(after, CONFIG))
        assertEquals(valid, previous.readText())
    }

    @Test fun refreshChecksCurrentPortOverridesRatherThanDefaults() {
        val store = ProfileStore(temp.root, ::validateProfile) { "Legacy" }
        val source = "https://source.invalid/nodes"
        store.stageLinks(base.byteInputStream(), subscription = true) { store.install(it, "Active", source) }
        val current = store.list().single()
        File(temp.root, "overrides.json").writeText("""{"mixed-port":7890}""")
        val candidate = base + "authentication: [invalid]"
        assertThrows(IllegalArgumentException::class.java) {
            store.stageLinks(candidate.byteInputStream(), subscription = true, replacing = current) {
                store.refresh(current, it, source, null, "New", 30)
            }
        }
        assertEquals(current, store.list().single())
        assertEquals(base, store.read(current, CONFIG))
        assertFalse(store.canRestore(current))
    }

    @Test fun manualEditAndUndoMustKeepTargetsOfRetainedRules() {
        val store = ProfileStore(temp.root, ::validateProfile) { "Legacy" }
        val old = base.replace("name: node", "name: other")
        store.stage(old.byteInputStream(), true) { store.install(it, "Local") }
        val edited = store.write(store.list().single(), CONFIG, base.byteInputStream(), false)
        store.setExtraRules(edited, listOf("DOMAIN,app.example.test,node"))
        val current = store.list().single()
        assertThrows(IllegalArgumentException::class.java) {
            store.write(current, CONFIG, old.byteInputStream(), false)
        }
        assertThrows(IllegalArgumentException::class.java) { store.restore(current) }
        assertEquals(current, store.list().single())
        assertEquals(base, store.read(current, CONFIG))
        assertEquals(old, File(temp.root, "profiles/${current.id}.previous").readText())
    }

    @Test fun invalidCompositesCannotReplaceTheSavedOrActiveSnapshot() {
        val store = ProfileStore(temp.root, ::validateProfile) { "Legacy" }
        store.stage(base.byteInputStream(), true) { store.install(it, "Source") }
        val source = store.list().single()
        val plan = ComposeProfilePlan(listOf(source.id))
        val bad = base + "rules: ['DOMAIN-SUFFIX,+.example.test,REJECT']"
        fun save(original: ProfileInfo?, text: String) {
            store.saveComposite(original, "Composite", plan) { _, commit ->
                commit(temp.newFile().apply { writeText(text) })
            }
        }
        assertThrows(IllegalArgumentException::class.java) { save(null, bad) }
        assertEquals(listOf(source), store.list())
        save(null, base)
        store.setExtraRules(store.list().single { it.active }, listOf("DOMAIN,app.example.test,node"))
        val current = store.list().single { it.active }
        val removed = base.replace("name: node", "name: other")
        assertThrows(IllegalArgumentException::class.java) { save(current, removed) }
        store.beginSession()
        store.snapshot {
            for (text in listOf(removed, bad)) {
                val candidate = temp.newFile().apply { writeText(text) }
                assertThrows(IllegalArgumentException::class.java) { store.publishSessionComposite(current, candidate) }
            }
        }
        assertEquals(current, store.list().single { it.active })
        assertEquals(base, store.read(current, CONFIG))
        assertFalse(store.canRestore(current))
    }

    @Test fun extraRulePreviewReportsFirstInvalidLineWithoutEchoingInput() {
        val file = temp.newFile(CONFIG)
        file.writeText(base + "rules: ['MATCH,node']")
        val args = JSONObject().put("directory", temp.root.canonicalPath)
        val ok = "DOMAIN,example.test,REJECT"
        for (line in listOf("DOMAIN-SUFFIX,+.example.test,REJECT", "IP-CIDR,10.0.0.0/33,DIRECT",
            "DST-PORT,70000,DIRECT", "NETWORK,icmp,DIRECT", "DOMAIN-REGEX,(abc,DIRECT")) {
            val result = ProfileBridge.query("preview", args.put("rules", JSONArray().put(ok).put(line)))
            assertEquals(2, result.length())
            assertEquals("extra_rule", result.optString("error"))
            assertEquals(2, result.optInt("line"))
        }
        assertEquals(3, ProfileBridge.query("preview", args.put("rules", JSONArray()
            .put(ok).put("DST-PORT,80/443,node"))).getInt("rules"))
        assertEquals(listOf(CONFIG), temp.root.list()?.toList())
    }
}
