package app.yoshisumi.kakushi

import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SubscriptionCancellationTest {
    private val source = "https://example.org/sub"

    private open class Fake(url: URL, val body: Boolean = false) : HttpsURLConnection(url) {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disconnected = AtomicReference<Thread>()
        override fun disconnect() {
            disconnected.compareAndSet(null, Thread.currentThread())
            release.countDown()
        }
        private fun stall(): Nothing {
            blocked.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            throw IOException()
        }
        override fun getResponseCode(): Int = if (body) 200 else stall()
        override fun getContentLengthLong() = -1L
        override fun getHeaderField(name: String): String? = null
        override fun getInputStream() = object : InputStream() {
            override fun read(): Int = stall()
        }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates() = emptyArray<Certificate>()
    }

    @Test fun cancelHeaders() = cancelBlocked(false)
    @Test fun cancelBody() = cancelBlocked(true)

    @Test(timeout = 15_000) fun remoteRevocationDisconnectsBothBlockedHeadersAndBody() = runBlocking {
        for (body in listOf(false, true)) {
            val operations = DeviceOperations()
            val peer = DevicePeer(ByteArray(32).hexText(), "test", null, true)
            val connection = Fake(URL(source), body)
            val job = launch(Dispatchers.IO) {
                operations.run(peer, { true }) {
                    withRemoteDownload { cancel ->
                        downloadProfile(source, "test", { ensureActive() }, cancel, { connection }) { input, _ ->
                            input.read()
                        }
                    }
                }
            }
            try {
                assertTrue(connection.blocked.await(4, TimeUnit.SECONDS))
                operations.revoke(peer) {}
                assertTrue(connection.release.await(2, TimeUnit.SECONDS))
                withTimeout(2000) { job.join() }
                assertTrue(job.isCancelled)
                assertNotNull(connection.disconnected.get())
            } finally {
                connection.release.countDown()
                job.cancel()
            }
        }
    }

    @Test(timeout = 15_000) fun rotationKeepsTheBatchButExitCancelsOnlyUnfinishedDownloads() = runBlocking {
        val model = BatchImports(this)
        val draft = model.open()
        val state = Dashboard().apply { phase = "idle" }
        val batch = parseBatch("$source/1\n$source/2\n$source/3")
        val connection = Fake(URL("$source/2"), body = true)
        val installed = mutableListOf<String>()
        val attempted = mutableListOf<String>()
        var refreshes = 0
        assertTrue(draft.submit(state, batch, { refreshes++ }) { progress ->
            importSubscriptions(batch, emptySet(), progress) { link ->
                attempted += link
                if (link.endsWith("/2")) {
                    downloadProfile(link, "test", {}, draft.cancellation, { connection }) { input, _ ->
                        input.read()
                    }
                }
                draft.cancellation.checkActive()
                installed += link
            }
        })
        val job = coroutineContext.job.children.single()
        try {
            assertTrue(connection.blocked.await(5, TimeUnit.SECONDS))
            assertTrue(state.importing)
            assertSame(draft, model.open())
            assertEquals(1, draft.progress.value)
            assertNull(connection.disconnected.get())
            model.release(draft)
            assertTrue(connection.release.await(3, TimeUnit.SECONDS))
            withTimeout(3000) { job.join() }
        } finally {
            connection.release.countDown()
        }
        assertTrue(job.isCancelled)
        assertEquals(listOf("$source/1"), installed)
        assertEquals(listOf("$source/1", "$source/2"), attempted)
        assertEquals(1, refreshes)
        assertFalse(state.importing)
        assertNull(draft.feedback)
        model.open().cancellation.checkActive()
    }

    @Test fun cancelledBatchRejectsLateConnectionAndFurtherOpens() {
        val cancellation = SubscriptionCancellation()
        val late = object : Fake(URL(source)) {
            override fun getResponseCode(): Int = throw AssertionError("late connection used")
        }
        assertThrows(CancellationException::class.java) {
            downloadProfile(source, "test", {}, cancellation, {
                cancellation.cancel()
                late
            }) { _, _ -> fail() }
        }
        assertNotNull(late.disconnected.get())
        assertThrows(CancellationException::class.java) {
            downloadProfile(source, "test", {}, cancellation, { throw AssertionError("opened") }) { _, _ -> fail() }
        }
    }

    @Test fun cancelDuringRedirectPreventsNextHop() {
        val cancellation = SubscriptionCancellation()
        val first = object : Fake(URL(source)) {
            override fun getResponseCode() = 302
            override fun getHeaderField(name: String): String {
                assertEquals("Location", name)
                cancellation.cancel()
                return "/next"
            }
        }
        assertThrows(CancellationException::class.java) {
            downloadProfile(source, "test", {}, cancellation, {
                assertEquals(source, it.toExternalForm())
                first
            }) { _, _ -> fail() }
        }
        assertTrue(first.release.await(3, TimeUnit.SECONDS))
    }

    @Test fun cancellingOneImportLeavesOtherConnectionAndIoFailureAlone() {
        val other = SubscriptionCancellation()
        val failure = IOException()
        val connection = object : Fake(URL(source)) {
            override fun getResponseCode(): Int {
                other.cancel()
                other.cancel()
                assertNull(disconnected.get())
                throw failure
            }
        }
        val active = SubscriptionCancellation()
        assertSame(failure, assertThrows(IOException::class.java) {
            downloadProfile(source, "test", {}, active, { connection }) { _, _ -> fail() }
        })
        active.checkActive()
        assertSame(Thread.currentThread(), connection.disconnected.get())
    }

    private fun cancelBlocked(body: Boolean) = runBlocking {
        val state = Dashboard().apply { phase = "idle" }
        val request = IncomingImport()
        assertTrue(request.open(AutomationLink(source, "example.org", "example.org")))
        assertNotNull(request.submit(state))
        val connection = Fake(URL(source), body)
        state.loadProfile(this, request::complete) {
            downloadProfile(source, "test", request::checkActive, request.cancellation, { connection }) { input, _ ->
                input.read()
                request.beforePublish()
                "unexpected"
            }
        }
        val job = coroutineContext.job.children.single()
        try {
            assertTrue(connection.blocked.await(3, TimeUnit.SECONDS))
            assertTrue(request.dismiss())
            assertTrue("dismiss did not interrupt download", connection.release.await(2, TimeUnit.SECONDS))
            assertNotSame(Thread.currentThread(), connection.disconnected.get())
            withTimeout(3000) { job.join() }
            assertTrue(job.isCancelled)
            assertFalse(state.importing)
            assertNull(request.takeFeedback())
        } finally {
            connection.release.countDown()
        }
    }
}
