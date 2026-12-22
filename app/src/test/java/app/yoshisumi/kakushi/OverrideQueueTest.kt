package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OverrideQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val queue = SettingsQueue()
    private val overrides = OverrideQueue(queue)
    private var disk = JSONObject()

    private fun edit(path: String, value: Any?) =
        overrides.submit(path, value, { disk }) { disk = it }

    @Test fun resetCannotClearAnEditQueuedAheadOfConfirmation() = runBlocking {
        edit("ipv6", true).await()
        val shown = overrides.state.value
        val release = CountDownLatch(1)
        queue.submit { check(release.await(5, TimeUnit.SECONDS)) }
        val other = edit("dns.enable", false)
        val reset = overrides.reset(shown, { disk }) { disk = it }
        release.countDown()
        assertTrue(other.await())
        assertFalse(reset.await())
        assertEquals(false, disk.overrideValue("dns.enable"))
        queue.flush()
    }

    @Test fun repairCannotReuseConfirmationAfterIoOrRecoveryEvenIfCorruptAgain() = runBlocking {
        for (io in listOf(true, false)) {
            val damaged = { throw InvalidOverrides() }
            runCatching { overrides.refresh(damaged).await() }
            val shown = overrides.state.value
            val release = CountDownLatch(1)
            queue.submit { check(release.await(5, TimeUnit.SECONDS)) }
            overrides.refresh { if (io) throw IOException() else JSONObject() }
            overrides.refresh(damaged)
            val repair = overrides.reset(shown, damaged) { fail("stale repair wrote") }
            release.countDown()
            assertFalse(repair.await())
            val fresh = overrides.state.value
            runCatching { overrides.refresh(damaged).await() }
            assertTrue(overrides.reset(fresh, damaged) { disk = it }.await())
            queue.flush()
        }
    }

    @Test fun blockedSaveSurvivesLeavingPageAndGatesBothStarts() = runBlocking {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val save = overrides.submit("mixed-port", 7890, { disk }) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            disk = it
        }
        try {
            assertFalse(queue.readyForAutomation())
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) { save.await() }
            waiter.cancelAndJoin()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                queue.flush()
                disk.getInt("mixed-port")
            }
            assertFalse(start.isCompleted)
            assertNull(overrides.snapshot.value)
            release.countDown()
            assertEquals(7890, start.await())
            assertTrue(queue.readyForAutomation())
        } finally {
            release.countDown()
        }
    }

    @Test fun overlappingEditorsMergeNestedFieldsAndCheckLatestPorts() = runBlocking {
        val release = CountDownLatch(1)
        queue.submit { check(release.await(5, TimeUnit.SECONDS)) }
        val a = edit("dns.enable", true)
        val b = edit("dns.ipv6", false)
        val port = edit("port", 7890)
        val duplicate = edit("socks-port", 7890)
        release.countDown()
        queue.flush()
        assertTrue(a.await() && b.await() && port.await())
        assertFalse(duplicate.await())
        assertEquals(true, disk.overrideValue("dns.enable"))
        assertEquals(false, disk.overrideValue("dns.ipv6"))
        assertEquals(7890, disk.overrideValue("port"))
        assertFalse(disk.has("socks-port"))
        assertSame(disk, overrides.snapshot.value)
        edit("port", null)
        assertTrue(edit("socks-port", 7890).await())
        val shown = overrides.state.value
        overrides.refresh { JSONObject(disk.toString()) }.await()
        assertTrue(overrides.reset(shown, { JSONObject(disk.toString()) }) { disk = it }.await())
        assertEquals(0, disk.length())
    }

    @Test fun resetRechecksUnpublishedDiskChangesAndPublishesThem() = runBlocking {
        edit("ipv6", true).await()
        val shown = overrides.state.value
        disk = disk.updatedOverride("dns.ipv6", false)
        assertFalse(overrides.reset(shown, { disk }) { fail("disk changed") }.await())
        assertEquals(false, overrides.state.value.values?.overrideValue("dns.ipv6"))
        queue.flush()
    }

    @Test fun ordinaryResetNeverBecomesRepairOrSurvivesRecovery() = runBlocking {
        edit("ipv6", true).await()
        val shown = overrides.state.value
        assertFalse(overrides.reset(shown, { throw InvalidOverrides() }) { fail("unexpected repair") }.await())
        assertEquals(OverrideIssue.CORRUPT, overrides.state.value.issue)
        overrides.refresh { JSONObject(disk.toString()) }.await()
        assertFalse(overrides.reset(shown, { disk }) { fail("stale reset") }.await())
        queue.flush()
    }

    @Test fun resumeRefreshPreservesLastGoodSnapshotOnReadError() = runBlocking {
        edit("ipv6", false).await()
        val old = disk
        val refresh = overrides.refresh { throw IOException() }
        assertTrue(runCatching { refresh.await() }.exceptionOrNull() is IOException)
        assertEquals(OverrideIssue.IO, overrides.state.value.issue)
        assertSame(old, overrides.snapshot.value)
        disk = JSONObject().put("ipv6", true)
        overrides.refresh { disk }.await()
        assertNull(overrides.state.value.issue)
        assertEquals(true, overrides.snapshot.value?.overrideValue("ipv6"))
        assertTrue(queue.readyForAutomation())
        queue.flush()
    }

    @Test fun corruptedInputHasAnExplicitRepairPathEvenWithoutAPriorSnapshot() = runBlocking {
        val file = temp.newFile()
        for (damaged in listOf(
            byteArrayOf(), "{".encodeToByteArray(), "[]".encodeToByteArray(),
            "{} trail".encodeToByteArray(), "{\"a\":\"".encodeToByteArray() + byteArrayOf(-1) + "\"}".encodeToByteArray(),
            ByteArray(96 * 1024 + 1) { 32 },
        )) {
            file.writeBytes(damaged)
            val previous = overrides.snapshot.value
            assertTrue(runCatching { overrides.refresh(file::loadOverrides).await() }
                .exceptionOrNull() is InvalidOverrides)
            assertSame(previous, overrides.snapshot.value)
            assertEquals(OverrideIssue.CORRUPT, overrides.state.value.issue)
            assertArrayEquals(damaged, file.readBytes())
            assertTrue(overrides.reset(overrides.state.value, file::loadOverrides) { file.writeText(it.toString()) }.await())
            assertNull(overrides.state.value.issue)
            assertEquals(0, file.loadOverrides().length())
        }
        queue.flush()
    }

    @Test fun invalidTrailingNulCannotBeSilentlyRemovedByAnOrdinaryEdit() = runBlocking {
        val file = temp.newFile()
        for (invalid in listOf("{}\u0000", "{}\u0000{}", "{\"mode\":\"rule\u0000\"}")) {
            file.writeText(invalid)
            val edit = overrides.submit("ipv6", false, file::loadOverrides) { file.writeText(it.toString()) }
            assertTrue(runCatching { edit.await() }.exceptionOrNull() is InvalidOverrides)
            assertEquals(OverrideIssue.CORRUPT, overrides.state.value.issue)
            assertEquals(invalid, file.readText())
            assertTrue(runCatching { queue.flush() }.exceptionOrNull() is InvalidOverrides)
        }
    }

    @Test fun repairRechecksTheFileAndNeverTreatsIoFailureAsCorruption() = runBlocking {
        val file = File(temp.root, "overrides.json")
        assertEquals(0, file.loadOverrides().length())
        file.writeText("[]")
        runCatching { overrides.refresh(file::loadOverrides).await() }
        file.writeText("""{"mixed-port":7890}""")
        assertFalse(overrides.reset(overrides.state.value, file::loadOverrides) { fail("other window already repaired it") }.await())
        assertEquals(7890, overrides.snapshot.value?.getInt("mixed-port"))
        runCatching { overrides.refresh { throw InvalidOverrides() }.await() }
        val shown = overrides.state.value
        val failure = overrides.reset(shown, { throw IOException() }) { fail("I/O is not corruption") }
        assertTrue(runCatching { failure.await() }.exceptionOrNull() is IOException)
        assertEquals(OverrideIssue.IO, overrides.state.value.issue)
        assertFalse(overrides.reset(shown, { throw InvalidOverrides() }) { fail("stale repair") }.await())
        assertEquals(7890, overrides.snapshot.value?.getInt("mixed-port"))
        assertEquals(7890, file.loadOverrides().getInt("mixed-port"))
        assertTrue(runCatching { queue.flush() }.exceptionOrNull() is IOException)
    }

    @Test fun failedRepairKeepsTheOldSnapshotAndCanBeRetried() = runBlocking {
        edit("ipv6", false).await()
        val previous = overrides.snapshot.value
        val file = temp.newFile().apply { writeText("{") }
        runCatching { overrides.refresh(file::loadOverrides).await() }
        val shown = overrides.state.value
        val failed = overrides.reset(shown, file::loadOverrides) { throw IOException() }
        assertTrue(runCatching { failed.await() }.exceptionOrNull() is IOException)
        assertSame(previous, overrides.snapshot.value)
        assertEquals(OverrideIssue.CORRUPT, overrides.state.value.issue)
        assertFalse(overrides.reset(shown, file::loadOverrides) { fail("stale repair") }.await())
        assertEquals("{", file.readText())
        assertFalse(queue.readyForAutomation())
        assertTrue(runCatching { queue.flush() }.exceptionOrNull() is IOException)
        overrides.reset(overrides.state.value, file::loadOverrides) { file.writeText(it.toString()) }.await()
        assertNull(overrides.state.value.issue)
        assertEquals(0, overrides.snapshot.value?.length())
        assertEquals(0, file.loadOverrides().length())
        queue.flush()
    }

    @Test fun failedWriteKeepsPreviousSnapshotAndReloadCannotMaskFailure() = runBlocking {
        edit("mixed-port", 7890).await()
        val old = disk
        val failed = overrides.submit("mixed-port", 7891, { disk }) { throw IOException() }
        assertTrue(runCatching { failed.await() }.exceptionOrNull() is IOException)
        assertSame(old, overrides.snapshot.value)
        assertEquals(7890, disk.getInt("mixed-port"))
        overrides.refresh { JSONObject(disk.toString()) }.await()
        assertFalse(queue.readyForAutomation())
        assertTrue(runCatching { queue.flush() }.exceptionOrNull() is IOException)
        assertTrue(queue.readyForAutomation())
    }
}
