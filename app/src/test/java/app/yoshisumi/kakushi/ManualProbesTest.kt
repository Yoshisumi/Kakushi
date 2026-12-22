package app.yoshisumi.kakushi

import android.os.IBinder
import android.os.RemoteException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class ManualProbesTest {
    private class Caller {
        var dead = false
        val listeners = mutableSetOf<IBinder.DeathRecipient>()
        val binder = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IBinder::class.java)) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    if (dead) throw RemoteException()
                    listeners.add(args[0] as IBinder.DeathRecipient)
                    null
                }
                "unlinkToDeath" -> listeners.remove(args[0] as IBinder.DeathRecipient)
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> error(method.name)
            }
        } as IBinder

        fun die() {
            dead = true
            listeners.toList().forEach { it.binderDied() }
        }
    }

    @Test(timeout = 6_000) fun callerDeathAbortsActiveAndQueuedBatchesButNotOtherCallers() = runBlocking {
        val first = Caller()
        val second = Caller()
        val probes = ManualProbes<Pair<IBinder, Int>>(this) { key, job -> key.first.watchProbe(job) }
        val started = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        probes.submit(first.binder to 1) {
            started.complete(Unit)
            try { awaitCancellation() } finally { order.add("released") }
        }
        started.await()
        probes.submit(first.binder to 2) { order.add("left queued") }
        probes.submit(second.binder to 1) { order.add("second") }
        yield()
        assertEquals(2, first.listeners.size)
        first.die()
        probes.submit(first.binder to 3) { order.add("dead") }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf("released", "second"), order)
        assertTrue(first.listeners.isEmpty())
        assertTrue(second.listeners.isEmpty())
    }

    @Test fun queuedProbeCanBeCanceledWithoutTouchingTheActiveWindow() = runBlocking {
        val probes = ManualProbes<Pair<String, Int>>(this)
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        probes.submit("first" to 1) {
            order.add("first")
            ready.complete(Unit)
            release.await()
            order.add("finished")
        }
        ready.await()
        probes.submit("second" to 1) { order.add("canceled") }
        probes.submit("first" to 2) { order.add("next") }
        yield()
        probes.cancel("second" to 1)
        assertEquals(listOf("first"), order)
        release.complete(Unit)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf("first", "finished", "next"), order)
    }
}
