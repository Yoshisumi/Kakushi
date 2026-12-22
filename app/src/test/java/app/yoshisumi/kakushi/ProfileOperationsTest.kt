package app.yoshisumi.kakushi

import androidx.compose.runtime.snapshots.Snapshot
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileOperationsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun clearingScopeWhileExportWaitsForSnapshotSkipsTruncation() = runBlocking {
        val store = ProfileStore(temp.root) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val export = ProfileTransfer(store.list().single(), CONFIG, false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val model = ProfileOperations(scope)
        val started = CountDownLatch(1)
        var opened = false
        store.exclusiveSnapshot {
            model.submit {
                withContext(Dispatchers.IO) {
                    export.export(store, checkActive = {
                        ensureActive()
                        started.countDown()
                    }) {
                        opened = true
                        ByteArrayOutputStream()
                    }
                }
            }
            assertTrue(started.await(3, SECONDS))
            scope.cancel()
        }
        withTimeout(3_000) { scope.coroutineContext.job.join() }
        assertFalse(opened)
        assertFalse(model.busy)
        assertNull(model.error)
    }

    @Test fun clearingScopeDuringProviderReadStopsCopyAndReleasesReservation() = runBlocking {
        val store = ProfileStore(temp.root) { "Legacy" }
        store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Local") }
        val before = store.list().single()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val model = ProfileOperations(scope)
        var reads = 0
        var closed = false
        val input = object : ByteArrayInputStream(ByteArray(100_000)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                scope.cancel()
                return super.read(b, off, len)
            }
            override fun close() { closed = true }
        }
        model.submit {
            withContext(Dispatchers.IO) {
                ProfileTransfer(before, "", true).upload(store, { "rules" }, checkActive = { ensureActive() }) { input }
            }
        }
        withTimeout(3_000) { scope.coroutineContext.job.join() }
        assertEquals(1, reads)
        assertTrue(closed)
        assertFalse(model.busy)
        assertNull(model.error)
        assertEquals(before, store.list().single())
        assertFalse(store.resolve(before, "rules").exists())
        assertFalse(temp.root.resolve("profiles").list()!!.any { it.startsWith(".") })
    }

    @Test fun checkingAndCopyShareOneReservationAcrossReattachment() = runBlocking {
        val state = Dashboard()
        val model = ProfileOperations(this)
        val copying = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var submissions = 0
        model.submit {
            state.awaitProfileWrite()
            submissions++
            copying.complete(Unit)
            finish.await()
        }
        assertTrue(model.busy)
        model.submit { submissions++ }
        assertEquals(0, submissions)
        Snapshot.withMutableSnapshot { state.phase = "idle" }
        withTimeout(2_000) { copying.await() }
        assertTrue(model.busy)
        model.submit { submissions++ }
        finish.complete(Unit)
        coroutineContext.job.children.toList().joinAll()
        assertFalse(model.busy)
        assertNull(model.error)
        assertEquals(1, submissions)
    }

    @Test fun timeoutBusyConflictAndCancellationReleaseTheReservation() = runBlocking {
        val model = ProfileOperations(this)
        val state = Dashboard()
        model.submit { state.awaitProfileWrite(0) }
        assertEquals(R.string.p_batch_timeout, model.error)
        assertFalse(model.busy)
        state.phase = "running"
        model.submit { state.awaitProfileWrite() }
        assertEquals(R.string.p_disconnect, model.error)
        state.phase = "idle"
        state.importing = true
        model.error = null
        model.submit { state.awaitProfileWrite() }
        assertEquals(R.string.p_disconnect, model.error)
        model.submit { throw ProfileConflict() }
        assertEquals(R.string.p_changed, model.error)
        model.submit { throw java.io.IOException() }
        assertEquals(R.string.p_failed, model.error)
        model.error = null
        model.submit { awaitCancellation() }
        coroutineContext.job.children.single().cancelAndJoin()
        assertFalse(model.busy)
        assertNull(model.error)
    }

    @Test fun confirmedOrderUsesTheSubmittedIdsAndRejectsStaleConfirmation() = runBlocking {
        val store = ProfileStore(temp.root) { "Legacy" }
        repeat(3) { store.stage("mode: rule".byteInputStream(), true) { store.install(it, "Same") } }
        val order = store.displayOrder
        val listing = order.load()
        val rows = listing.rows.reversed()
        val ids = rows.map { it.id }.toMutableList()
        val model = ProfileOperations(this)
        model.saveOrder(order, listing.stamp, ids)
        ids.clear()
        coroutineContext.job.children.toList().joinAll()
        assertFalse(model.busy)
        assertNull(model.error)
        assertEquals(rows, order.load().rows)
        model.saveOrder(order, listing.stamp, null)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(R.string.p_changed, model.error)
        assertEquals(rows, order.load().rows)
        assertFalse(model.busy)
        assertEquals(2, rows.activeRow())
        assertNull(rows.map { it.copy(active = false) }.activeRow())
        assertNull(rows.takeLast(1).activeRow())
    }
}
