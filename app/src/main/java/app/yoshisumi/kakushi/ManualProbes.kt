package app.yoshisumi.kakushi

import android.os.IBinder
import android.os.RemoteException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

// UI windows share the eight native probe slots. Wait for a previous batch
// *before* starting the timeout for the next one, including during cancellation.
internal class ManualProbes<K : Any>(
    private val scope: CoroutineScope, private val watch: (K, Job) -> Unit = { _, _ -> },
) {
    private val batches = ConcurrentHashMap<K, Job>()
    private val slots = Mutex()

    fun submit(key: K, block: suspend () -> Unit) {
        val task = scope.launch(start = CoroutineStart.LAZY) {
            slots.withLock {
                ensureActive()
                block()
            }
        }
        batches.put(key, task)?.cancel()
        task.invokeOnCompletion { batches.remove(key, task) }
        if (!task.isCancelled) watch(key, task)
        task.start()
    }

    fun cancel(key: K) {
        batches.remove(key)?.cancel()
    }
}

// Only the service may survive the UI process. Bind each death notification
// to its exact job, including queued jobs and requests that reuse the same id.
internal fun IBinder.watchProbe(task: Job) {
    val listener = IBinder.DeathRecipient { task.cancel() }
    try {
        linkToDeath(listener, 0)
    } catch (_: RemoteException) {
        task.cancel()
        return
    }
    task.invokeOnCompletion {
        try { unlinkToDeath(listener, 0) }
        catch (_: NoSuchElementException) { /* Already removed on caller death. */ }
    }
}
