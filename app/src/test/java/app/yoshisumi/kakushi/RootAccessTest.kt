package app.yoshisumi.kakushi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RootAccessTest {
    private class Child(output: String = "0\n", private val exit: () -> Int = { 0 }) : Process() {
        private val stdout = ByteArrayInputStream(output.toByteArray())
        private val stderr = ByteArrayInputStream("0\n".toByteArray())
        private val stdin = ByteArrayOutputStream()
        var destroyed = false
        override fun getInputStream() = stdout
        override fun getErrorStream() = stderr
        override fun getOutputStream() = stdin
        override fun waitFor() = exit()
        override fun exitValue(): Int = throw AssertionError("must await exit")
        override fun destroy() { destroyed = true }
    }

    private fun noLaunch(): Nothing = throw AssertionError("unexpected manager launch")

    @Test fun singleFixedCommandRunsOffCallerAndAcceptsOnlyUidZero() = runBlocking {
        val caller = Thread.currentThread()
        for (output in listOf("0\n", "0", "0\r\n")) {
            val child = Child(output)
            var starts = 0
            val result = RootAccess.check(true, { builder ->
                assertNotSame(caller, Thread.currentThread())
                assertEquals(listOf("su", "-c", "id -u"), builder.command())
                assertFalse(builder.redirectErrorStream())
                starts++
                child
            }) { noLaunch() }
            assertEquals(RootResult.GRANTED, result)
            assertEquals(1, starts)
            assertTrue(child.destroyed)
        }
    }

    @Test fun recheckRejectsBadOutputAndFailedExitWithoutLaunchingAgain() = runBlocking {
        val invalid = listOf("", "2000\n", "00", "0\n1", "0\u0000", "1\n0", "0".repeat(8192))
        for (child in invalid.map { Child(it) } + Child { 1 }) {
            assertEquals(RootResult.DENIED, RootAccess.check(false, { child }) { noLaunch() })
            assertTrue(child.destroyed)
        }
        assertEquals(RootResult.DENIED, RootAccess.check(false, { throw IOException() }) { noLaunch() })
        assertEquals(RootResult.GRANTED, RootAccess.check(false, { Child() }) { noLaunch() })
    }

    @Test fun missingOrDeniedSuCanOpenManagerButNeverImpliesGrant() = runBlocking {
        val caller = Thread.currentThread()
        val starts = listOf<(ProcessBuilder) -> Process>(
            { throw IOException() }, { throw SecurityException() }, { Child { 1 } },
        )
        for (start in starts) {
            assertEquals(RootResult.MANAGER_OPENED, RootAccess.check(true, start) {
                assertSame(caller, Thread.currentThread())
                true
            })
            assertEquals(RootResult.DENIED, RootAccess.check(true, start) { false })
            assertEquals(RootResult.DENIED, RootAccess.check(true, start) { throw SecurityException() })
        }
    }

    @Test fun interruptionAndTimeoutCleanUpWithoutOpeningManager() = runBlocking {
        val interrupted = Child { throw InterruptedException() }
        assertEquals(RootResult.DENIED, RootAccess.check(true, { interrupted }) { noLaunch() })
        assertTrue(interrupted.destroyed)
        val stalled = Child {
            CountDownLatch(1).await(5, SECONDS)
            throw AssertionError("probe was not interrupted")
        }
        assertEquals(RootResult.DENIED, RootAccess.check(true, { stalled }, 1_000) { noLaunch() })
        assertTrue(stalled.destroyed)
    }

    @Test fun callerCancellationPropagatesAfterChildCleanup() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val child = Child {
            waiting.complete(Unit)
            CountDownLatch(1).await(5, SECONDS)
            throw AssertionError("probe was not interrupted")
        }
        val job = launch {
            RootAccess.check(true, { child }) { noLaunch() }
            fail("cancellation swallowed")
        }
        withTimeout(3_000) {
            waiting.await()
            job.cancelAndJoin()
        }
        assertTrue(child.destroyed)
    }

    @Test fun onlyKnownUnambiguousManagersAreLaunchedWithVerifiedShortcutsFirst() {
        fun targets(vararg installed: String) = RootAccess.managerTargets(
            launcher = { name -> name.takeIf { it in installed } },
            shortcut = { "$it:superuser" },
        )
        assertTrue(targets("unknown.manager").isEmpty())
        assertTrue(targets("me.bmax.apatch", "me.weishu.kernelsu").isEmpty())
        for (name in listOf("me.bmax.apatch", "me.weishu.kernelsu", "com.sukisu.ultra",
            "com.sukisu.nova", "com.resukisu.resukisu")) {
            assertEquals(listOf(name), targets(name))
        }
        for (name in listOf("com.rifsxd.ksunext", "com.twj.wksu")) {
            assertEquals(listOf("$name:superuser", name), targets(name))
            assertEquals(listOf(name), RootAccess.managerTargets({ it.takeIf { it == name } }, { null }))
        }
    }
}
