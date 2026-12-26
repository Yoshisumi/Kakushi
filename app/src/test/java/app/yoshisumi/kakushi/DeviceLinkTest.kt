package app.yoshisumi.kakushi

import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DeviceLinkTest {
    private val old = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
    private val new = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))

    @Test fun blockedResolutionCannotDelayOrOverwriteANewRoute() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val pending = launch {
            resolveDevice {
                entered.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                arrayOf(old)
            }
            fail("cancelled lookup returned")
        }
        try {
            withTimeout(2_000) {
                entered.await()
                pending.cancelAndJoin()
                assertEquals(listOf(new), resolveDevice { arrayOf(new, new, InetAddress.getLoopbackAddress()) })
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun stalledResolverHasItsOwnDeadline() = runBlocking {
        val release = CountDownLatch(1)
        try {
            val failure = runCatching {
                resolveDevice(timeout = 150) {
                    release.await(5, TimeUnit.SECONDS)
                    arrayOf(old)
                }
            }.exceptionOrNull()
            assertTrue(failure is SocketTimeoutException)
        } finally {
            release.countDown()
        }
    }

    @Test fun deadRouteClosesLongTransferBeforeItsOrdinaryDeadline() = runBlocking {
        val changed = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val socket = object : Socket() {
            override fun close() {
                super.close()
                closed.complete(Unit)
            }
        }
        withTimeout(2_000) {
            socket.bounded(MANAGEMENT_TIMEOUT, abortWhen = { changed.await() }) {
                assertFalse(socket.isClosed)
                changed.complete(Unit)
                closed.await()
                assertTrue(socket.isClosed)
            }
        }
    }
}
