package app.yoshisumi.kakushi

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

class CoreSettingsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun defaultAndUpdatedCoreVisibleToANewProcess() {
        val file = File(temp.root, "core.properties")
        assertEquals(CoreOptions(), CoreFile(file).read())
        val options = CoreOptions("reno", true, 1300)
        CoreFile(file).write(options)
        assertEquals(options, CoreFile(file).read())
        file.writeText("kind=UNKNOWN\n")
        assertThrows(IllegalArgumentException::class.java) { CoreFile(file).read() }
        assertThrows(IllegalArgumentException::class.java) { CoreOptions(mtu = 1279) }
        assertThrows(IllegalArgumentException::class.java) { CoreOptions(congestion = "other") }
    }

    @Test fun legacyCoreChoicesKeepSettingsUntilNextAtomicEdit() {
        val file = File(temp.root, "core.properties")
        val core = CoreFile(file)
        for (kind in listOf("MIHOMO", "CONCORD")) {
            file.writeText("kind=$kind\n")
            assertEquals(CoreOptions(), core.read())
            val legacy = "kind=$kind\ncongestion=bbr\ncloseOnSwitch=true\nmtu=1360\n"
            file.writeText(legacy)
            val options = CoreOptions("bbr", true, 1360)
            assertEquals(options, core.read())
            assertEquals(legacy, file.readText())
            core.update { it.copy(mtu = 1400) }
            assertFalse(file.readText().contains("kind="))
            assertEquals(options.copy(mtu = 1400), CoreFile(file).read())
        }
    }

    @Test fun overlappingCoreEditorsApplyOnlyTheirOwnField() {
        val file = File(temp.root, "core.properties")
        val first = CoreFile(file)
        val second = CoreFile(file)
        val displayed = second.read()
        first.update { it.copy(congestion = "bbr") }
        val result = second.update { it.copy(mtu = displayed.mtu + 10) }
        assertEquals(CoreOptions("bbr", false, 1510), result)
        assertEquals(result, first.read())
        file.writeText("kind=UNKNOWN\n")
        assertThrows(IllegalArgumentException::class.java) { second.update { it.copy(mtu = 1280) } }
        assertEquals("kind=UNKNOWN\n", file.readText())
    }

    @Test fun unreadableSettingsRequireExplicitReset() = runBlocking {
        val file = File(temp.root, "core.properties")
        val store = ProfileStore(temp.root) { "Legacy" }
        val queue = SettingsQueue()
        val editor = CoreEditor(queue)
        val core = CoreFile(file)
        for (bad in listOf("", "mtu=1400", "kind=INVALID", "kind=MIHOMO\nmtu=oops", "kind=CONCORD\nmtu=9001",
            "kind=MIHOMO\ncongestion=invalid", "kind=MIHOMO\ncloseOnSwitch=yes", "kind=\\uZZZZ")) {
            file.writeText(bad)
            editor.refresh { core }.await()
            assertNull(editor.snapshot.value?.options)
            assertTrue(editor.snapshot.value!!.damaged)
            queue.flush()
            assertTrue(queue.readyForAutomation())
            assertThrows(IllegalArgumentException::class.java) { core.update { CoreOptions() } }
            assertEquals(bad, file.readText())
            editor.reset({ store }) { core }
            queue.flush()
            assertEquals(CoreOptions(), editor.snapshot.value?.options)
            assertEquals(CoreOptions(), CoreFile(file).read())
        }
    }

    @Test fun staleResetKeepsAnotherWindowsRepairAndQueuedEdits() = runBlocking {
        val file = temp.newFile("core.properties").apply { writeText("kind=INVALID") }
        val store = ProfileStore(temp.root) { "Legacy" }
        val editor = CoreEditor(SettingsQueue())
        val first = CoreFile(file)
        val second = CoreFile(file)
        editor.refresh { second }.await()
        editor.reset({ store }) { first }
        val repaired = CoreOptions("bbr", true, 1400)
        editor.update({ store }, { first }) { repaired }
        editor.reset({ store }) { second }.await()
        assertEquals(repaired, editor.snapshot.value?.options)
        assertEquals(repaired, first.read())
        file.appendText("\nfutureKey=keep\n")
        val original = file.readText()
        editor.reset({ store }) { second }.await()
        assertEquals(original, file.readText())
    }

    @Test fun activeSessionBlocksResetEvenWithStaleDashboard() {
        val file = temp.newFile("core.properties").apply { writeText("kind=INVALID") }
        val editor = CoreEditor(SettingsQueue())
        ProfileStore(temp.root) { "Legacy" }.beginSession()
        assertThrows(ProfileBusy::class.java) {
            runBlocking { editor.reset({ ProfileStore(temp.root) { "Legacy" } }) { CoreFile(file) }.await() }
        }
        assertEquals("kind=INVALID", file.readText())
    }

    @Test fun runningSessionAllowsQueuedCoreEditsAndOnlyConfirmedOnlineRepair() = runBlocking {
        val file = temp.newFile("core.properties").apply { writeText("kind=INVALID") }
        val core = CoreFile(file)
        val store = { ProfileStore(temp.root) { "Legacy" } }
        val queue = SettingsQueue()
        val editor = CoreEditor(queue)
        val profiles = temp.newFolder("profiles")
        RandomAccessFile(File(profiles, "session.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                editor.refresh { core }.await()
                val offline = editor.reset(store) { core }
                val importing = editor.reset(store, { false }, online = true) { core }
                assertTrue(runCatching { offline.await() }.exceptionOrNull() is ProfileBusy)
                assertTrue(runCatching { importing.await() }.exceptionOrNull() is ProfileBusy)
                assertTrue(editor.snapshot.value!!.damaged)
                assertEquals("kind=INVALID", file.readText())
                editor.reset(store, online = true) { core }.await()
                assertEquals(CoreOptions(), core.read())
                val first = editor.update(store, { core }) { it.copy(congestion = "bbr") }
                val second = editor.update(store, { core }) { it.copy(mtu = 1400) }
                first.await()
                second.await()
                editor.reset(store, online = true) { core }.await()
                val expected = CoreOptions(congestion = "bbr", mtu = 1400)
                assertEquals(expected, core.read())
                assertEquals(CoreSnapshot(expected), editor.snapshot.value)
            }
        }
        assertFalse(queue.readyForAutomation())
    }

    @Test fun onlineCoreEditsAndResetsStillRequireStartupSnapshotLock() = runBlocking {
        val file = temp.newFile("core.properties").apply { writeText("kind=INVALID") }
        val core = CoreFile(file)
        val store = { ProfileStore(temp.root) { "Legacy" } }
        val editor = CoreEditor(SettingsQueue())
        editor.refresh { core }.await()
        val profiles = temp.newFolder("profiles")
        RandomAccessFile(File(profiles, "snapshot.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                val edit = editor.update(store, { core }) { it.copy(mtu = 1400) }
                val reset = editor.reset(store, online = true) { core }
                assertTrue(runCatching { edit.await() }.exceptionOrNull() is ProfileBusy)
                assertTrue(runCatching { reset.await() }.exceptionOrNull() is ProfileBusy)
            }
        }
        assertEquals("kind=INVALID", file.readText())
        assertTrue(editor.snapshot.value!!.damaged)
    }

    @Test fun failedReadDoesNotAuthorizeReplacingAnUnreadableFile() {
        val directory = temp.newFolder("unreadable")
        val link = File(temp.root, "core.properties")
        Files.createSymbolicLink(link.toPath(), directory.toPath())
        val core = CoreFile(link)
        val store = ProfileStore(temp.root) { "Legacy" }
        val editor = CoreEditor(SettingsQueue())
        runBlocking { editor.refresh { core }.await() }
        assertThrows(IOException::class.java) {
            runBlocking { editor.reset({ store }) { core }.await() }
        }
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertNull(editor.snapshot.value?.options)
        assertFalse(editor.snapshot.value!!.damaged)
    }

    @Test fun brokenLinkCannotBecomeAFirstInstallOrAuthorizeReset() {
        val link = File(temp.root, "core.properties")
        Files.createSymbolicLink(link.toPath(), File(temp.root, "missing").toPath())
        assertThrows(IOException::class.java) { CoreFile(link).read() }
        assertThrows(IOException::class.java) { link.loadOverrides() }
        assertThrows(IOException::class.java) { NetworkFile(link).read() }
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test fun lostFileAccessDuringConfirmationRequiresFreshConfirmation() = runBlocking {
        val bad = temp.newFile("core.properties").apply { writeText("kind=INVALID") }
        val core = CoreFile(bad)
        val editor = CoreEditor(SettingsQueue())
        val store = ProfileStore(temp.root) { "Legacy" }
        editor.refresh { core }.await()
        editor.reset({ store }) { CoreFile(File(bad, "child")) }.join()
        assertFalse(editor.snapshot.value!!.damaged)
        editor.reset({ store }) { core }.join()
        assertEquals("kind=INVALID", bad.readText())
        editor.refresh { core }.await()
        assertTrue(editor.snapshot.value!!.damaged)
        editor.reset({ store }, { false }) { core }.join()
        assertEquals("kind=INVALID", bad.readText())
        editor.reset({ store }) { core }.await()
        assertEquals(CoreOptions(), core.read())
    }

    @Test fun failedResetDoesNotPublishDefaultsOrLeavePendingFiles() {
        val directory = temp.newFolder("core.properties")
        val core = CoreFile(directory)
        val store = ProfileStore(temp.root) { "Legacy" }
        val editor = CoreEditor(SettingsQueue())
        runBlocking { editor.refresh { core }.await() }
        val failure = checkNotNull(editor.snapshot.value)
        assertNull(failure.options)
        assertThrows(IOException::class.java) {
            runBlocking { editor.reset({ store }) { core }.await() }
        }
        assertEquals(failure, editor.snapshot.value)
        assertTrue(directory.isDirectory)
        assertTrue(temp.root.listFiles()!!.none { it.name.startsWith(".pending-") })
    }

    @Test fun rulesSurviveRefreshAndRespectRevisions() {
        val store = ProfileStore(temp.root) { "Legacy" }
        val url = "https://example.org/profile"
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Test", url) }
        val old = store.list().single()
        val rules = extraRuleLines("DOMAIN, example.test, REJECT\n\nIP-CIDR,192.0.2.0/24,DIRECT,no-resolve")
        assertEquals("DOMAIN,example.test,REJECT", rules.first())
        store.setExtraRules(old, rules)
        assertThrows(ProfileConflict::class.java) { store.setExtraRules(old, emptyList()) }
        store.stage("mode: global".byteInputStream(), true) {
            store.refresh(store.list().single(), it, url, null, "Test", 15)
        }
        assertEquals(rules, store.extraRules(store.list().single()))
        store.setExtraRules(store.list().single(), emptyList())
        assertTrue(store.extraRules(store.list().single()).isEmpty())
    }

    @Test fun manualEditDetachesCompositeAndDeleteDropsItsRuntime() {
        val store = ProfileStore(temp.root) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Source") }
        val plan = ComposeProfilePlan(sources = listOf(store.list().single().id)).encode().toString()
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Plan", composite = plan) }
        val original = store.list().single { it.active }
        assertEquals(plan, store.composite(original))
        val home = File(temp.root, "concord/${original.id}").apply { mkdirs() }
        File(home, "cache.db").writeText("sample")
        store.write(original, CONFIG, "mode: global".byteInputStream(), false)
        assertNull(store.composite(store.list().single { it.active }))
        store.delete(store.list().single { it.active })
        assertFalse(home.exists())
    }

    @Test fun invalidRulesGiveAnExactLineAndLimit() {
        assertEquals(2, assertThrows(InvalidExtraRule::class.java) {
            extraRuleLines("DOMAIN,example.test,DIRECT\nMATCH,DIRECT")
        }.line)
        assertEquals(257, assertThrows(InvalidExtraRule::class.java) {
            extraRuleLines("DOMAIN,example.test,DIRECT\n".repeat(257))
        }.line)
    }
}
