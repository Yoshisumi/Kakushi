package app.yoshisumi.kakushi

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class KernelSettingsUiTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun joinedRowOutlineUsesOnlyTheExposedOuterCorners() {
        for (nothing in listOf(false, true)) {
            val outer = if (nothing) 16.dp else 20.dp
            val seam = if (nothing) 3.dp else 4.dp
            assertEquals(RoundedCornerShape(outer), groupedRowShape(nothing, first = true, last = true))
            assertEquals(RoundedCornerShape(outer, outer, seam, seam), groupedRowShape(nothing, true, false))
            assertEquals(RoundedCornerShape(seam), groupedRowShape(nothing, first = false, last = false))
            assertEquals(RoundedCornerShape(seam, seam, outer, outer), groupedRowShape(nothing, false, true))
        }
    }

    @Test fun theTwoCoreLabelsMatchTheirBundledVersions() {
        assertEquals(listOf("Concord", "Kakusu"), Kernel.entries.map { it.displayName })
        assertEquals(BuildConfig.CONCORD_REVISION, Kernel.CONCORD.displayVersion)
        assertEquals(BuildConfig.KAKUSU_VERSION, Kernel.KAKUSU.displayVersion)
    }

    @Test fun oldFilesDefaultToConcordAndUnknownKernelsRequireExplicitRepair() {
        val file = File(temp.root, "core.properties")
        val core = CoreFile(file)
        val old = "congestion=reno\ncloseOnSwitch=true\nmtu=1420\n"
        assertEquals(Kernel.CONCORD, core.read().kernel)
        file.writeText(old)
        assertEquals(CoreOptions("reno", true, 1420, Kernel.CONCORD), core.read())
        assertEquals(old, file.readText())
        for (value in listOf("", "KAKUSU", "../kakusu", "future")) {
            val invalid = old + "kernel=$value\n"
            file.writeText(invalid)
            assertThrows(InvalidCoreSettings::class.java) { core.update { it.copy(mtu = 1350) } }
            assertEquals(invalid, file.readText())
        }
    }

    @Test fun queuedSwitchesMergeWithOtherEditsAndPersistTheStableId() = runBlocking {
        val file = File(temp.root, "core.properties")
        val core = CoreFile(file)
        val store = { ProfileStore(temp.root) { "Legacy" } }
        val queue = SettingsQueue()
        val phone = CoreEditor(queue)
        val tv = CoreEditor(queue)
        phone.refresh { core }.await()
        tv.update(store, { core }) { it.copy(mtu = 1380, congestion = "bbr") }
        val switch = phone.switchKernel(store, { core }, Kernel.KAKUSU) { true }
        tv.update(store, { core }) { it.copy(closeOnSwitch = true) }
        queue.flush()
        assertTrue(switch.await())
        assertTrue("kernel=kakusu" in file.readLines())
        val expected = CoreOptions("bbr", true, 1380, Kernel.KAKUSU)
        assertEquals(expected, CoreFile(file).read())
        assertEquals(expected, tv.snapshot.value?.options)
        assertTrue(tv.switchKernel(store, { core }, Kernel.CONCORD) { true }.await())
        assertEquals(expected.copy(kernel = Kernel.CONCORD), CoreFile(file).read())
    }

    @Test fun staleButtonAndSessionLeaseBothRejectSwitchWithoutBlockingSubsequentStart() = runBlocking {
        val core = CoreFile(File(temp.root, "core.properties"))
        val profiles = ProfileStore(temp.root) { "Legacy" }
        val store = { profiles }
        val queue = SettingsQueue()
        val editor = CoreEditor(queue)
        val original = CoreOptions(kernel = Kernel.KAKUSU)
        core.write(original)
        editor.refresh { core }.await()
        assertFalse(editor.switchKernel(store, { core }, Kernel.CONCORD) { false }.await())
        var checks = 0
        assertFalse(editor.switchKernel(store, { core }, Kernel.CONCORD) { ++checks == 1 }.await())
        assertEquals(2, checks)
        assertEquals(original, core.read())
        RandomAccessFile(File(temp.root, "profiles/session.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                assertFalse(editor.switchKernel(store, { core }, Kernel.CONCORD) { true }.await())
                assertEquals(original, editor.snapshot.value?.options)
                editor.update(store, { core }) { it.copy(mtu = 1490) }.await()
            }
        }
        assertTrue(queue.readyForAutomation())
        assertEquals(original.copy(mtu = 1490), queue.readForStart { core.read() })
    }

    @Test fun pausedOrTransitioningSessionsNeverEnableThePicker() {
        val dashboard = Dashboard()
        assertFalse(dashboard.canSwitchKernel)
        for (phase in listOf("starting", "running", "stopping")) {
            dashboard.servicePhase(phase, 42L, pause = 17L)
            assertTrue(dashboard.kernelLocked)
            assertFalse(dashboard.canSwitchKernel)
            assertFalse(dashboard.canCommitKernel)
        }
        dashboard.servicePhase("idle", 42L)
        assertFalse(dashboard.kernelLocked)
        assertTrue(dashboard.canSwitchKernel)
        dashboard.importing = true
        assertFalse(dashboard.canSwitchKernel)
        assertFalse(dashboard.canCommitKernel)
        dashboard.importing = false
        dashboard.preparing = true
        assertFalse(dashboard.canSwitchKernel)
        assertTrue(dashboard.canCommitKernel)
    }

    @Test fun anImmediateStartSeesTheAlreadyAcceptedSwitch() = runBlocking {
        val dashboard = Dashboard().apply { servicePhase("idle", 42L) }
        val file = CoreFile(File(temp.root, "core.properties"))
        val store = ProfileStore(temp.root) { "Legacy" }
        val queue = SettingsQueue()
        val gate = java.util.concurrent.CountDownLatch(1)
        queue.read { check(gate.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        assertTrue(dashboard.canSwitchKernel)
        val switch = CoreEditor(queue).switchKernel({ store }, { file }, Kernel.KAKUSU) {
            dashboard.canCommitKernel
        }
        dashboard.preparing = true
        gate.countDown()
        assertEquals(Kernel.KAKUSU, queue.readForStart { file.read().kernel })
        assertTrue(switch.await())
    }

    @Test fun tvOpensOnTheSelectedKernelAndLeftRestoresTheParentRow() {
        val nav = TvNavigation()
        nav.choose(TvCategory.Core)
        nav.rememberRow("kernel", 0)
        nav.settingsOpen("core/kernel")
        val ids = Kernel.entries.map { it.id }
        assertEquals(1, nav.target(ids, Kernel.KAKUSU.ordinal))
        nav.rememberRow(Kernel.KAKUSU.id, 1)
        nav.leftEdge(0)
        assertEquals("core", nav.settingsPage)
        assertFalse(nav.inRail)
        assertEquals(0, nav.target(listOf("kernel", "congestion"), 1))
    }
}
