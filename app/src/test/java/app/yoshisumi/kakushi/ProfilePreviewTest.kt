package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class ProfilePreviewTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { ProfileStore(temp.root) { "Legacy" } }
    private val source by lazy {
        store.stage("mode: direct".byteInputStream(), true) { store.install(it, "Source") }
        store.list().single()
    }
    private val combined by lazy {
        val plan = ComposeProfilePlan(listOf(source.id))
        store.saveComposite(null, "Combined", plan, ::generate)
        store.list().single { it.composited }
    }

    // Stand in for JNI with a deterministic transformation of the current source.
    private fun generate(args: JSONObject, use: (File) -> Unit) {
        val id = ComposeProfilePlan.decode(args.toString()).sources.single()
        val current = store.list().single { it.id == id }
        ProfileStaging.withOperation(temp.root) { operation ->
            val file = File(temp.root, ".composite-$operation")
            file.writeText(store.read(current, CONFIG) + "\n# generated")
            use(file)
        }
    }

    @Test fun currentSourceIsUsedWithoutPublishingOrSelectingThePreview() {
        val extra = listOf("DOMAIN,example.invalid,DIRECT")
        store.setExtraRules(combined, extra)
        store.select(source)
        store.write(source, CONFIG, "mode: global".byteInputStream(), create = false)
        val before = store.list()
        val profile = before.single { it.composited }
        val metadata = store.composite(profile)
        val version = ProfileStore.changes.value
        lateinit var temporary: File
        val result = store.previewProfile(profile, ::generate) { dir ->
            temporary = dir
            assertEquals(temp.root.canonicalFile, checkNotNull(dir.parentFile).canonicalFile)
            ProfileStaging.cleanup(temp.root)
            assertEquals(listOf(CONFIG), dir.list()!!.toList())
            assertEquals("mode: global\n# generated", File(dir, CONFIG).readText())
            assertEquals("mode: direct\n# generated", store.read(profile, CONFIG))
            JSONObject().put("tcp", true).put("delay", false).put("process", "strict")
        }
        assertTrue(result.getBoolean("tcp"))
        assertFalse(result.getBoolean("delay"))
        assertEquals("strict", result.getString("process"))
        assertFalse(temporary.exists())
        assertEquals(before, store.list())
        assertEquals(version, ProfileStore.changes.value)
        assertEquals(metadata, store.composite(profile))
        assertEquals(extra, store.extraRules(profile))
        assertFalse(store.canRestore(profile))
        assertEquals("mode: direct\n# generated", store.read(profile, CONFIG))
    }

    @Test fun overlappingQueriesHaveSeparateDirectoriesAndCleanUpOnCancellation() {
        lateinit var outer: File
        lateinit var inner: File
        assertThrows(CancellationException::class.java) {
            store.previewProfile(combined, ::generate) { first ->
                outer = first
                store.previewProfile(combined, ::generate) { second ->
                    inner = second
                    assertNotEquals(first, second)
                    JSONObject().put("error", "profile")
                }
                assertFalse(inner.exists())
                assertTrue(File(first, CONFIG).isFile)
                throw CancellationException()
            }
        }
        assertFalse(outer.exists())
    }

    @Test fun aSourceChangeBetweenPreviewAndWriteCannotAuthorizeOldRules() {
        val profile = combined
        val text = "DOMAIN,example.invalid,Proxy"
        val preview = ExtraRulePreview(text, ProfileStore.changes.value, overrideQueue.snapshot.value,
            summary = store.previewProfile(profile, ::generate) { JSONObject() })
        assertTrue(preview.accepts(text))
        store.write(source, CONFIG, "mode: global".byteInputStream(), false)
        assertThrows(ProfileConflict::class.java) {
            store.setExtraRules(profile, extraRuleLines(text), preview::current)
        }
        assertTrue(store.extraRules(profile).isEmpty())
    }

    @Test fun writersCanRunDuringGenerationAndQueryAndStaleResultsAreRejected() {
        val profile = combined
        assertThrows(ProfileConflict::class.java) {
            store.previewProfile(profile, { args, use ->
                generate(args) { file ->
                    store.write(source, CONFIG, "mode: rule".byteInputStream(), create = false)
                    use(file)
                }
            }) { JSONObject() }
        }
        assertThrows(ProfileConflict::class.java) {
            store.previewProfile(profile, ::generate) {
                store.setExtraRules(profile, listOf("DOMAIN,example.invalid,REJECT"))
                JSONObject()
            }
        }
        assertFalse(temp.root.list()!!.any { it.startsWith(".preview-") })
    }

    @Test fun unavailableSourceFailsBeforeGenerationWithoutUsingStaleYaml() {
        val profile = combined
        assertTrue(store.resolve(source, CONFIG).renameTo(File(temp.root, "offline.yaml")))
        assertThrows(MissingCompositeSource::class.java) {
            store.previewProfile(profile, { _, _ -> fail() }) { error("Unexpected query") }
        }
    }

    @Test fun incompleteStoredPlanCannotFallBackToInstalledYaml() {
        val id = source.id
        val incomplete = JSONObject().put("sources", org.json.JSONArray(listOf(id)))
        store.stage("mode: rule".byteInputStream(), true) {
            store.install(it, "Incomplete", composite = incomplete.toString(),
                sourceRevisions = mapOf(id to source.revision))
        }
        val profile = store.list().single { it.composited }
        assertThrows(InvalidPreviewPlan::class.java) {
            store.previewProfile(profile, { _, _ -> fail() }) { error("Unexpected query") }
        }
    }

    @Test fun plainProfileUsesItsOwnDirectoryAndChecksTheRevision() {
        val profile = source
        assertThrows(ProfileConflict::class.java) {
            store.previewProfile(profile, { _, _ -> fail() }) { directory ->
                assertEquals(store.resolve(profile, CONFIG), File(directory, CONFIG))
                store.write(profile, CONFIG, "mode: global".byteInputStream(), create = false)
                JSONObject()
            }
        }
    }

    @Test fun reloadingDoesNotReplaceDraftOrRebaseItsRevision() {
        val draft = ProfileEffectsDraft()
        draft.loaded(source, "")
        assertTrue(draft.requestBack())
        draft.rules = "DOMAIN,example.invalid,DIRECT"
        draft.loaded(source.copy(revision = "new"), "other")
        assertEquals(source, draft.profile)
        assertEquals("DOMAIN,example.invalid,DIRECT", draft.rules)
        assertFalse(draft.requestBack())
        assertTrue(draft.confirming)
        draft.confirming = false
        draft.rules = ""
        assertTrue(draft.requestBack())
    }
}
