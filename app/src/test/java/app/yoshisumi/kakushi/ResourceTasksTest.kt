package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ResourceTasksTest {
    @Test fun checkingTimeoutIsVisibleAndReleasesBusy() = runBlocking {
        val tasks = ResourceTasks(this)
        tasks.runTask(R.string.geo_done, R.string.geo_error) { Dashboard().awaitProfileWrite(0) }
        coroutineContext.job.children.toList().joinAll()
        assertFalse(tasks.busy)
        assertEquals(R.string.p_batch_timeout, tasks.message)
    }

    @Test fun cancellingSuspendedTaskReleasesBusySilently() = runBlocking {
        val tasks = ResourceTasks(this)
        val started = CompletableDeferred<Unit>()
        tasks.runTask(R.string.geo_done, R.string.geo_error) {
            started.complete(Unit)
            awaitCancellation()
        }
        started.await()
        assertTrue(tasks.busy)
        val job = coroutineContext.job.children.single()
        job.cancelAndJoin()
        assertFalse(tasks.busy)
        assertEquals(0, tasks.message)
    }

    @Test fun taskCancellationIsSilentButOrdinaryFailureIsVisible() = runBlocking {
        val tasks = ResourceTasks(this)
        tasks.runTask(R.string.geo_done, R.string.geo_error) { throw CancellationException() }
        assertFalse(tasks.busy)
        assertEquals(0, tasks.message)
        tasks.runTask(R.string.geo_done, R.string.geo_error) { throw java.io.IOException() }
        assertFalse(tasks.busy)
        assertEquals(R.string.geo_error, tasks.message)
    }
}
