package app.yoshisumi.kakushi

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ExtraRulePreviewTest {
    private val input = "\r\nDOMAIN,x,DIRECT\r\n \t\rDOMAIN,x,REJECT-IMG\n\nRULE-SET,missing,DIRECT"

    @Test fun positionsCountPhysicalLinesIncludingWhitespace() {
        assertEquals(3, extraRuleLines(input).size)
        val result = JSONObject().put("error", "extra_rule").put("line", 3)
        assertEquals(6, extraRuleErrorLine(input, result))
        assertEquals(0, extraRuleErrorLine(input, JSONObject()))
    }

    @Test fun failedPreviewOnlyAllowsClearingWithoutConflict() {
        assertFalse(ExtraRulePreview(input, 0, null, line = 4).canSave)
        assertFalse(ExtraRulePreview(input, 0, null, error = R.string.p_failed).canSave)
        assertFalse(ExtraRulePreview("", 0, null, error = R.string.p_changed).canSave)
        assertFalse(ExtraRulePreview("", 0, null).canSave)
        assertTrue(ExtraRulePreview(" \n\t", 0, null, error = R.string.cp_missing_source).canSave)
    }

    @Test fun staleSuccessDoesNotAuthorizeAnotherEditOrSnapshot() {
        val version = ProfileStore.changes.value
        val overrides = overrideQueue.snapshot.value
        val preview = ExtraRulePreview(input, version, overrides, summary = JSONObject())
        assertTrue(preview.canSave)
        assertTrue(preview.accepts(input))
        assertFalse(preview.accepts(input + "\nDOMAIN,x,other"))
        assertFalse(ExtraRulePreview(input, version - 1, overrides, summary = JSONObject()).accepts(input))
        assertFalse(ExtraRulePreview(input, version, JSONObject(), summary = JSONObject()).accepts(input))
        assertFalse(ExtraRulePreview(input, version, overrides, summary = JSONObject(),
            routingVersion = routingWrites.changes.value - 1).accepts(input))
    }
}
