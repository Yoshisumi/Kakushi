package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileFormsTest {
    @get:Rule val temp = TemporaryFolder()
    private val profile = ProfileInfo("id", "Example", "original", false, "example.org", 30, 0, 0, null, false)

    @Test fun reattachmentKeepsPartialInputAndCancelDropsIt() {
        val forms = ProfileForms()
        forms.open(ProfileFormKind.PROPERTIES, profile)
        val draft = checkNotNull(forms.draft)
        draft.name = "New"
        draft.interval = ""
        draft.source.edit { append("https://example.org/partial") }
        val restored = checkNotNull(forms.draft)
        assertSame(profile, restored.profile)
        assertEquals("New", restored.name)
        assertEquals("", restored.interval)
        assertEquals("https://example.org/partial", restored.source.text.toString())
        assertFalse(restored.valid)
        assertTrue(forms.dismiss(restored))
        assertNull(forms.draft)
        forms.open(ProfileFormKind.PROPERTIES, profile)
        assertFalse(forms.dismiss(restored))
        val fresh = checkNotNull(forms.draft)
        assertEquals("Example", fresh.name)
        assertEquals("30", fresh.interval)
        assertTrue(fresh.source.text.isEmpty())
        assertNull(ProfileForms().draft)
    }

    @Test fun defaultsAndOriginalNestedPath() {
        val forms = ProfileForms()
        forms.open(ProfileFormKind.MKDIR, profile, "rules")
        val mkdir = checkNotNull(forms.draft)
        assertEquals("", mkdir.name)
        assertFalse(mkdir.valid)
        forms.dismiss(mkdir)
        forms.open(ProfileFormKind.RENAME, profile, "rules/file")
        val rename = checkNotNull(forms.draft)
        assertEquals("file", rename.name)
        assertEquals("rules/file", rename.path)
        forms.dismiss(rename)
        forms.open(ProfileFormKind.DUPLICATE, profile)
        assertEquals("Example (2)", forms.draft?.name)
    }

    @Test fun confirmedOnceBeforeExitAndStaleRevisionRejected() = runBlocking {
        val store = ProfileStore(temp.root) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val original = store.list().single()
        val operations = ProfileOperations(this)
        val forms = ProfileForms()
        forms.open(ProfileFormKind.MKDIR, original, "")
        val draft = checkNotNull(forms.draft)
        draft.name = "rules"
        assertTrue(forms.save(draft, operations, store))
        assertNull(forms.draft)
        coroutineContext.job.children.toList().joinAll()
        assertNull(operations.error)
        assertFalse(forms.save(draft, operations, store))
        val updated = store.list().single()
        assertTrue(store.resolve(updated, "rules").isDirectory)
        forms.open(ProfileFormKind.RENAME, updated, "rules")
        val rename = checkNotNull(forms.draft)
        rename.name = "other"
        store.edit(updated, "Changed", 0)
        assertTrue(forms.save(rename, operations, store))
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.p_changed, operations.error)
        assertTrue(store.resolve(store.list().single(), "rules").isDirectory)
    }
}
