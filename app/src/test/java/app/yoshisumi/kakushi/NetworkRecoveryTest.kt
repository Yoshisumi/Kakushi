package app.yoshisumi.kakushi

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val path get() = File(temp.root, "network.properties")
    private val file = { NetworkFile(path) }
    private val store = { ProfileStore(temp.root) { "Legacy" } }
    private val queue = SettingsQueue()
    private val editor = NetworkRecovery(queue)
    private val policy = NetworkSettings(routeSystemTraffic = false, mode = AccessMode.ALLOW,
        allowPackages = setOf("a.b"), denyPackages = setOf("c.d"))

    private fun damage() = runBlocking {
        file().write(policy)
        path.writeText(path.readLines().filterNot { it.startsWith("sort=") }.joinToString("\n"))
        val before = path.readBytes()
        assertThrows(IllegalArgumentException::class.java) { file().read() }
        editor.refresh(file).join()
        assertEquals(NetworkSnapshot.Damaged, editor.snapshot.value)
        assertArrayEquals(before, path.readBytes())
        assertTrue(queue.readyForAutomation())
    }

    @Test fun onlyConfirmedDamageRestoresDefaults() = runBlocking {
        damage()
        editor.reset(store, file) { true }.await()
        assertEquals(NetworkSettings(), file().read())
        assertEquals(NetworkSnapshot.Ready(NetworkSettings()), editor.snapshot.value)
        assertTrue(queue.readyForAutomation())
    }

    @Test fun malformedEscapeAndInvalidValuesAreFormatErrors() {
        for (line in listOf("tun=maybe", "hijack=unknown", "mode=unknown", "sort=\\uZZZZ", "sort=unknown")) {
            file().write(policy)
            path.appendText("\n$line\n")
            assertThrows(InvalidNetworkSettings::class.java) { file().read() }
        }
    }

    @Test fun retiredStackCannotInvalidateTheAppRoutingPolicy() {
        for (stack in listOf("system", "mixed", "gvisor", "mips", "unknown")) {
            file().write(policy)
            path.appendText("\nstack=$stack\n")
            val before = path.readBytes()
            assertEquals(policy, file().read())
            assertArrayEquals(before, path.readBytes())
            file().write(file().read())
            assertFalse(path.readLines().any { it.startsWith("stack=") })
        }
    }

    @Test fun queuedLegacyRepairWinsOverStaleConfirmation() = runBlocking {
        damage()
        val repair = queue.submit {
            store().exclusive {
                file().write(policy)
                path.writeText(path.readLines().filterNot {
                    it.substringBefore('=') in setOf("allowPackages", "denyPackages", "offline")
                }.joinToString("\n"))
                path.readBytes()
            }
        }
        editor.reset(store, file) { true }.await()
        assertArrayEquals(repair.await(), path.readBytes())
        assertEquals(NetworkSnapshot.Ready(policy.copy(denyPackages = emptySet())), editor.snapshot.value)
    }

    @Test fun sessionLeaseAndImportGuardBlockRecovery() {
        damage()
        val before = path.readBytes()
        val profiles = temp.newFolder("profiles")
        RandomAccessFile(File(profiles, "session.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                assertThrows(ProfileBusy::class.java) {
                    runBlocking { editor.reset(store, file) { true }.await() }
                }
            }
        }
        assertArrayEquals(before, path.readBytes())
        runBlocking { editor.reset(store, file) { false }.join() }
        assertArrayEquals(before, path.readBytes())
        assertFalse(queue.readyForAutomation())
    }

    @Test fun onlineSuggestionsMergeWithQueuedListAndSortEdits() = runBlocking {
        file().write(policy)
        editor.refresh(file).await()
        val app = AccessPackage("org.telegram.example", 1, false, true)
        val index = AccessIndex(listOf(app))
        val profiles = temp.newFolder("profiles")
        RandomAccessFile(File(profiles, "session.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                val edit = editor.update(store, file) {
                    it.copy(sort = AccessSort.PACKAGE, allowPackages = it.allowPackages + "queued.app")
                }
                val suggest = editor.update(store, file) { settings ->
                    settings.editList(AccessMode.ALLOW) {
                        index.addSuggestions(AccessMode.ALLOW, listOf(app.name), it)
                    }
                }
                edit.await()
                suggest.await()
            }
        }
        val expected = policy.copy(sort = AccessSort.PACKAGE, allowPackages = setOf("a.b", "queued.app", app.name))
        assertEquals(expected, file().read())
        assertEquals(NetworkSnapshot.Ready(expected), editor.snapshot.value)
        assertTrue(queue.readyForAutomation())
    }

    @Test fun onlineResetChecksImportAndKeepsLaterRepairsUnderSessionLease() = runBlocking {
        damage()
        val before = path.readBytes()
        val profiles = temp.newFolder("profiles")
        RandomAccessFile(File(profiles, "session.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                val rejected = editor.reset(store, file, online = true) { false }
                assertTrue(runCatching { rejected.await() }.exceptionOrNull() is ProfileBusy)
                assertArrayEquals(before, path.readBytes())
                assertEquals(NetworkSnapshot.Damaged, editor.snapshot.value)
                editor.reset(store, file, online = true) { true }.await()
                assertEquals(NetworkSettings(), file().read())
                editor.update(store, file) { policy }
                editor.reset(store, file, online = true) { true }.await()
                assertEquals(policy, file().read())
                assertEquals(NetworkSnapshot.Ready(policy), editor.snapshot.value)
            }
        }
        assertFalse(queue.readyForAutomation())
    }

    @Test fun onlineEditsAndResetsStillRequireStartupSnapshotLock() = runBlocking {
        damage()
        val before = path.readBytes()
        val profiles = temp.newFolder("profiles")
        RandomAccessFile(File(profiles, "snapshot.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                val edit = editor.update(store, file) { policy }
                val reset = editor.reset(store, file, online = true) { true }
                assertTrue(runCatching { edit.await() }.exceptionOrNull() is ProfileBusy)
                assertTrue(runCatching { reset.await() }.exceptionOrNull() is ProfileBusy)
            }
        }
        assertArrayEquals(before, path.readBytes())
        assertEquals(NetworkSnapshot.Damaged, editor.snapshot.value)
        assertFalse(queue.readyForAutomation())
    }

    @Test fun readFailureDuringConfirmationOnlyAllowsRetry() = runBlocking {
        damage()
        val inaccessible = { NetworkFile(File(path, "child")) }
        assertThrows(IOException::class.java) { inaccessible().read() }
        editor.reset(store, inaccessible) { true }.join()
        assertEquals(NetworkSnapshot.Unavailable, editor.snapshot.value)
        val before = path.readBytes()
        editor.reset(store, file) { true }.join()
        assertArrayEquals(before, path.readBytes())
        file().write(policy)
        editor.refresh(file).await()
        assertEquals(NetworkSnapshot.Ready(policy), editor.snapshot.value)
    }

    @Test fun failedReplacementKeepsOriginalAndRequiresReread() = runBlocking {
        damage()
        val before = path.readBytes()
        temp.newFolder("network.properties.new")
        editor.reset(store, file) { true }.join()
        assertArrayEquals(before, path.readBytes())
        assertEquals(NetworkSnapshot.Unavailable, editor.snapshot.value)
        editor.refresh(file).join()
        assertEquals(NetworkSnapshot.Damaged, editor.snapshot.value)
        assertFalse(queue.readyForAutomation())
    }

    @Test fun failedEditInvalidatesPreviouslyLoadedSnapshot() = runBlocking {
        editor.refresh(file).await()
        assertEquals(NetworkSnapshot.Ready(NetworkSettings()), editor.snapshot.value)
        path.writeText("mode=ALLOW")
        editor.update(store, file) { policy }.join()
        assertEquals(NetworkSnapshot.Damaged, editor.snapshot.value)
        assertEquals("mode=ALLOW", path.readText())
    }
}
