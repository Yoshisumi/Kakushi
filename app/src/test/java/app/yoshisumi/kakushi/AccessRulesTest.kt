package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class AccessRulesTest {
    private val installed = listOf(
        AccessPackage("cn.example", 1, false, true),
        AccessPackage("shared.peer", 1, false, true),
        AccessPackage("org.telegram.example", 2, false, true),
        AccessPackage("com.tencentfake.app", 3, false, true),
        AccessPackage("cn.system", 4, true, true),
        AccessPackage("cn.offline", 5, false, false),
    )
    private val index = AccessIndex(installed)
    private val all = installed.map { it.name }

    @Test fun batchOnlyChangesResultsAndTheirUidPeers() {
        val saved = setOf("shared.peer", "hidden.app")
        val shown = listOf("cn.example", "cn.system")
        assertEquals(setOf("hidden.app"), index.batch(saved, shown, AccessBatch.REMOVE))
        assertEquals(saved + shown, index.batch(saved, shown, AccessBatch.SELECT))
        assertEquals(setOf("hidden.app", "cn.system"), index.batch(saved, shown, AccessBatch.INVERT))
    }

    @Test fun clipboardRequiresExactInstalledNamesAndExpandsUid() {
        assertEquals(setOf("cn.example", "shared.peer"),
            index.imported(" cn.example \r\ncn.example\nunknown.app\ncn.system extra"))
        assertTrue(index.imported("self\nmissing\n").isEmpty())
        assertTrue(index.imported("cn.example\n" + " ".repeat(524288)).isEmpty())
    }

    @Test fun suggestionsAddOnlyMatchesForTheTargetAndKeepExistingSelections() {
        val saved = mutableSetOf("hidden.app")
        val denied = index.addSuggestions(AccessMode.DENY, all, saved)
        assertEquals(setOf("hidden.app", "cn.example", "shared.peer"), denied)
        assertEquals(denied, index.addSuggestions(AccessMode.DENY, all, denied))
        assertEquals(saved + "org.telegram.example", index.addSuggestions(AccessMode.ALLOW, all, saved))
        assertEquals(saved, index.addSuggestions(AccessMode.ALLOW, all - "org.telegram.example", saved))
        assertEquals(saved, index.addSuggestions(AccessMode.ALL, all, saved))
        assertEquals(setOf("hidden.app"), saved)
    }

    @Test fun suggestionsSkipHiddenIneligibleAndAlreadySelectedUidGroups() {
        val saved = setOf("hidden.app")
        assertEquals(saved, index.addSuggestions(AccessMode.DENY, all - "shared.peer", saved))
        assertEquals(saved, index.addSuggestions(AccessMode.DENY, all - "cn.example", saved))
        val partial = saved + "shared.peer"
        assertEquals(partial, index.addSuggestions(AccessMode.DENY, all, partial))
        val peer = installed.single { it.name == "shared.peer" }
        for (invalid in listOf(peer.copy(system = true), peer.copy(internet = false))) {
            val restricted = AccessIndex(installed.map { if (it == peer) invalid else it })
            assertEquals(saved, restricted.addSuggestions(AccessMode.DENY, all, saved))
        }
    }

    @Test fun systemAndInternetFiltersAreIndependent() {
        assertEquals(4, installed.count { it.visible(false, false) })
        assertEquals(all - "cn.system", installed.filter { it.visible(false, true) }.map { it.name })
        assertEquals(all - "cn.offline", installed.filter { it.visible(true, false) }.map { it.name })
        assertEquals(6, installed.count { it.visible(true, true) })
    }
}
