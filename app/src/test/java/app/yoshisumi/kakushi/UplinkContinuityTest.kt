package app.yoshisumi.kakushi

import kotlinx.coroutines.*
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class UplinkContinuityTest {
    private val cell = Link(7, emptyList(), platform = PlatformDns(false, null))
    private val v4 = DefaultHop(true, "mobile0", InetAddress.getByName("192.0.2.1"))
    private val v6 = DefaultHop(false, "mobile0", null)
    private val dual = UplinkPath(setOf(v4, v6), null, false)

    @Test fun onlyFailedRegistrationRetriesAndRecoveryRequestsFreshSnapshot() = runBlocking {
        val waits = mutableListOf<Long>()
        val attempts = IntArray(2)
        val released = mutableListOf<Int>()
        var refreshes = 0
        val registrations = List(2) { index ->
            UplinkRegistration(this, {
                if (++attempts[index] <= index * 2) error("busy")
            }, { released += index }, { refreshes++ }, { waits += it })
        }
        repeat(2) { registrations.forEach { it.start() } }
        yield()
        assertEquals(listOf(500L, 1000L), waits)
        assertArrayEquals(intArrayOf(1, 3), attempts)
        assertEquals(1, refreshes)
        repeat(2) { registrations.forEach { it.close() } }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(0, 1), released)
    }

    @Test fun failedRegistrationSlowsDownAndRecoversUntilClosed() = runBlocking {
        var attempts = 0
        var refreshes = 0
        var released = 0
        val waits = mutableListOf<Long>()
        val registration = UplinkRegistration(this, { if (++attempts < 11) error("busy") },
            { released++ }, { refreshes++ }, { waits += it })
        registration.start()
        yield()
        registration.close()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 30000L, 60000L, 120000L, 240000L, 300000L, 300000L), waits)
        assertEquals(1, refreshes)
        assertEquals(1, released)
        lateinit var stop: UplinkRegistration
        stop = UplinkRegistration(this, { attempts++; error("busy") }, { fail() }, { fail() }, { stop.close() })
        stop.start()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(12, attempts)
    }

    @Test fun closeDuringSuccessfulRetryReleasesCallbackWithoutRefresh() = runBlocking {
        var attempts = 0
        var released = 0
        lateinit var registration: UplinkRegistration
        registration = UplinkRegistration(this, {
            if (++attempts == 1) error("busy")
            registration.close()
        }, { released++ }, { fail() }, {})
        registration.start()
        coroutineContext.job.children.toList().joinAll()
        registration.close()
        assertEquals(2, attempts)
        assertEquals(1, released)
    }

    @Test fun closeWhileBinderIsBlockedUnregistersExactlyOnce() = runBlocking {
        val calls = AtomicInteger()
        val released = AtomicInteger()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val registration = UplinkRegistration(this + Dispatchers.IO, {
            if (calls.incrementAndGet() == 1) error("busy")
            entered.countDown()
            assertTrue(resume.await(5, TimeUnit.SECONDS))
        }, { released.incrementAndGet() }, { fail("refreshed after close") }, {})
        registration.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            registration.close()
            assertEquals(0, released.get())
        } finally {
            resume.countDown()
        }
        coroutineContext.job.children.toList().joinAll()
        registration.close()
        assertEquals(2, calls.get())
        assertEquals(1, released.get())
    }

    @Test fun bothRegistrationAndRemovalLeaveTheServiceThreadFree() = runBlocking {
        val caller = Thread.currentThread()
        val entered = CompletableDeferred<Thread>()
        val released = CompletableDeferred<Thread>()
        val registration = UplinkRegistration(this + Dispatchers.IO,
            { entered.complete(Thread.currentThread()) },
            { released.complete(Thread.currentThread()) }, { fail() })
        registration.start()
        try {
            assertNotSame(caller, withTimeout(3_000) { entered.await() })
        } finally {
            registration.close()
        }
        assertNotSame(caller, withTimeout(3_000) { released.await() })
    }

    @Test fun defaultSwitchWithoutLostRejectsOldWifiUntilFreshRead() = runBlocking {
        val status = UplinkAvailability<Long>(reportsBlocked = true)
        val wifi = cell.copy(handle = 8)
        for (id in listOf(wifi.handle, cell.handle)) {
            status.available(id, track = true)
            status.blocked(id, track = true, value = false)
        }
        status.available(wifi.handle, track = false)
        status.blocked(wifi.handle, track = false, value = false)
        var reads = 0
        val links = SessionUplink {
            val active = if (++reads <= 2) wifi else cell
            chooseUplink(active.takeIf { status.allowsDefault(it.handle) }, listOf(wifi, cell), true)
        }
        links.refresh { up, _ -> assertEquals(wifi.handle, up.network) }
        status.available(cell.handle, track = false)
        status.blocked(cell.handle, track = false, value = false)
        assertEquals(setOf(cell.handle, wifi.handle), status.candidates().toSet())
        val sent = mutableListOf<Pair<Long, Boolean>>()
        UplinkRefresh(this, links) { up, changed -> sent += up.dnsNetwork to changed }.changed()
        val pending = coroutineContext.job.children.single()
        withTimeout(3_000) { pending.join() }
        assertEquals(listOf(0L to false, 7L to true), sent)
        assertEquals(3, reads)
        status.available(wifi.handle, track = false)
        status.blocked(wifi.handle, track = false, value = false)
        assertTrue(status.allowsDefault(wifi.handle))
    }

    @Test fun blockedPendingAndLostCandidatesStayOutOfSnapshots() {
        val status = UplinkAvailability<Int>(reportsBlocked = true)
        assertTrue(status.allowsDefault(7)) // before initial callbacks
        status.available(7, track = true)
        assertFalse(status.allowsDefault(7))
        assertTrue(status.candidates().isEmpty())
        status.blocked(7, track = true, value = true)
        status.available(8, track = true)
        status.blocked(8, track = true, value = false)
        assertEquals(listOf(8), status.candidates())
        status.available(7, track = false)
        status.blocked(7, track = false, value = false)
        assertFalse(status.allowsDefault(7))
        status.blocked(7, track = true, value = false)
        assertTrue(status.allowsDefault(7))
        status.blocked(7, track = false, value = true)
        assertFalse(status.allowsDefault(7))
        status.lost(7, track = false)
        status.blocked(7, track = false, value = false)
        assertFalse(status.allowsDefault(7))
        status.lost(7, track = true)
        status.blocked(7, track = true, value = false)
        assertEquals(listOf(8), status.candidates())
        status.available(7, track = false)
        assertFalse(status.allowsDefault(7))
        status.blocked(7, track = false, value = false)
        assertTrue(status.allowsDefault(7))
    }

    @Test fun olderPlatformsNeedNoBlockedCallback() {
        val status = UplinkAvailability<Int>(reportsBlocked = false)
        status.available(7, track = false)
        status.available(7, track = true)
        assertTrue(status.allowsDefault(7))
        assertEquals(listOf(7), status.candidates())
        status.available(8, track = false)
        status.lost(7, track = false)
        assertTrue(status.allowsDefault(8))
        status.lost(7, track = true)
        assertTrue(status.candidates().isEmpty())
    }

    @Test fun sameHandleChangesFlushOnceWithoutRetiringSessions() {
        val vpn = Link(8, listOf("virtual"), vpn = true)
        val translated = UplinkPath(setOf(v6), "64:ff9b::/96", true)
        for (ownTun in listOf(false, true)) {
            var path = dual
            val links = SessionUplink { chooseUplink(vpn, listOf(cell.copy(path = path)), ownTun) }
            val sent = mutableListOf<UplinkPath?>()
            fun sample() = links.refresh(forceRead = true) { up, changed ->
                assertFalse(changed)
                assertEquals(if (ownTun) cell.dns else vpn.dns, up.dns)
                sent += up.path
            }
            val changes = listOf(dual, dual.copy(defaults = setOf(v4)), dual,
                dual.copy(defaults = setOf(v6)), translated.copy(clat = false), translated,
                translated.copy(nat64 = "2001:db8::/96"), dual,
                dual.copy(defaults = setOf(v4.copy(gateway = null), v6)))
            for (next in changes) {
                path = next
                sample()
                path = next.copy(defaults = next.defaults.reversed().toSet())
                sample()
            }
            assertEquals(changes, sent)
        }
        assertFalse(cell.copy(path = dual).toString().contains("192.0.2.1"))
        assertFalse(cell.copy(path = translated).toString().contains("64:ff9b"))
    }

    @Test fun rootWifiValidationRefreshesDnsOnceWithoutClosingConnectionsAgain() {
        val wifi = Link(8, listOf("192.0.2.53:53"), validated = false)
        for (root in listOf(true, false)) {
            var active = cell
            val links = SessionUplink {
                chooseUplink(active, listOf(cell, wifi), ownTun = !root, rootCapture = root)
            }
            val updates = mutableListOf<Pair<Long?, Boolean>>()
            fun sample(next: Link) {
                active = next
                repeat(2) { links.refresh(forceRead = true) { link, reset -> updates += link.network to reset } }
            }
            sample(cell) // pending Wi-Fi is not yet the default
            sample(wifi)
            sample(wifi.copy(validated = true))
            sample(wifi)
            sample(wifi.copy(validated = true))
            val handoff = listOf(7L to false, 8L to true)
            assertEquals(if (root) handoff + listOf(8L to false, 8L to false) else handoff, updates)
        }
    }

    @Test fun startupRefreshesSameHandleWithoutDuplicateRuntimeFlush() {
        var path = dual
        val links = SessionUplink { chooseUplink(cell.copy(path = path), emptyList(), false) }
        val startup = mutableListOf<UplinkPath?>()
        links.listen { links.refresh { link, _ -> startup += link.path } }
        links.changedDuringStartup()
        path = dual.copy(defaults = setOf(v6))
        repeat(2) { links.changedDuringStartup() }
        assertEquals(listOf(dual, path), startup)
        links.finishStartup()
        val runtime = mutableListOf<Boolean>()
        repeat(2) { links.refresh(true) { _, changed -> runtime += changed } }
        assertTrue(runtime.isEmpty())
    }

    @Test fun offlineRechecksAreBoundedAndUnblockRestoresTheSameNetwork() = runBlocking {
        var reads = 0
        var active: Link? = cell
        val links = SessionUplink { reads++; chooseUplink(active, listOf(cell), true) }
        val sent = mutableListOf<Pair<Long, Boolean>>()
        val refresh = UplinkRefresh(this, links) { up, changed -> sent += up.dnsNetwork to changed }
        suspend fun event() {
            refresh.changed()
            val pending = coroutineContext.job.children.single()
            withTimeout(8_000) { pending.join() }
        }
        event()
        active = null
        event()
        assertEquals(6, reads)
        assertEquals(listOf(7L to false, 0L to false), sent)
        active = cell
        event()
        assertEquals(7, reads)
        assertEquals(listOf(7L to false, 0L to false, 7L to false), sent)
    }

    @Test fun staleLastReadFollowedBySettledSnapshotRetiresOnlyTheLostNetwork() = runBlocking {
        val wifi = cell.copy(handle = 8)
        var active = wifi
        val links = SessionUplink { chooseUplink(active, listOf(cell), true) }
        links.refresh { _, _ -> }
        val sent = mutableListOf<Pair<Long, Boolean>>()
        val refresh = UplinkRefresh(this, links) { up, changed -> sent += up.dnsNetwork to changed }
        repeat(3) {
            refresh.changed()
            coroutineContext.job.children.single().join()
            active = cell
        }
        assertEquals(listOf(7L to true), sent)
    }

    @Test fun finalCallbackSeesNoActiveNetworkThenRecoversWithoutFallback() = runBlocking {
        var reads = 0
        val links = SessionUplink {
            chooseUplink(if (++reads in 2..3) null else cell, listOf(cell), ownTun = true)
        }
        links.refresh { _, _ -> }
        val sent = mutableListOf<Pair<Long, Boolean>>()
        UplinkRefresh(this, links) { up, changed -> sent += up.dnsNetwork to changed }.changed()
        val pending = coroutineContext.job.children.single()
        withTimeout(3_000) { pending.join() }
        assertEquals(listOf(0L to false, 7L to false), sent)
        assertEquals(4, reads)
    }
}
