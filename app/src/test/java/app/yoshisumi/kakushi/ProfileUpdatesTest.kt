package app.yoshisumi.kakushi

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class ProfileUpdatesTest {
    private fun profile(id: String) = ProfileInfo(
        id, "Profile $id", "old", false, "example.invalid", 0, 0, 0, null, false,
    )

    @Test fun profileSearchKeepsDisplayOrderAndOnlySearchesVisibleLabels() {
        val a = profile("hidden").copy(name = "Tokyo", host = "alpha.invalid")
        val b = profile("second").copy(name = "Tokyo", host = null)
        val c = profile("third").copy(name = "Tokyo 3", host = "alpha.invalid", edited = true)
        val rows = listOf(c, b, a)
        assertSame(rows, rows.matchingProfiles(null))
        assertSame(rows, rows.matchingProfiles(" \t"))
        assertEquals(listOf(c, a), rows.matchingProfiles("tokYO  ALPHA."))
        assertEquals(rows, rows.matchingProfiles("Tokyo"))
        assertTrue(rows.matchingProfiles("hidden").isEmpty())
        assertTrue(rows.matchingProfiles(".*").isEmpty())
    }

    @Test fun updatesSeriallyAndKeepsOnlySafeFailureDetails() = runBlocking {
        val events = mutableListOf<String>()
        val targets = listOf("a", "b", "c", "d", "e", "f").map(::profile)
        val result = updateSubscriptions(targets + listOf(
            profile("local").copy(host = null), profile("edited").copy(edited = true),
            profile("composite").copy(composited = true),
        )) {
            events += it.id
            yield()
            events += it.id
            when (it.id) {
                "a" -> throw SocketTimeoutException("private detail")
                "b" -> throw IOException("private detail")
                "c" -> throw ProfileConflict()
                "d" -> throw IllegalArgumentException("private detail")
                "e" -> error("private detail")
                else -> Unit
            }
        }
        assertEquals(targets.flatMap { listOf(it.id, it.id) }, events)
        assertEquals(1, result.succeeded)
        assertEquals(1, result.skippedEdits)
        assertEquals(listOf(UpdateIssue.TIMEOUT, UpdateIssue.IO, UpdateIssue.CHANGED,
            UpdateIssue.INVALID, UpdateIssue.OTHER), result.failures.map { it.issue })
        assertEquals("Profile a", result.failures.first().name)
        assertFalse(result.toString().contains("private detail"))
        assertFalse(result.toString().contains("example.invalid"))
    }

    @Test fun retriesUseFreshRevisionsAndExcludeChangedEligibilityAndDeletedIds() = runBlocking {
        val result = updateSubscriptions(listOf("a", "b", "c", "d", "ok").map(::profile)) {
            if (it.id != "ok") throw IOException()
        }
        val latest = profile("a").copy(revision = "new", name = "Renamed")
        val retry = result.retryTargets(listOf(
            profile("ok"), profile("b").copy(edited = true), profile("c").copy(host = null),
            profile("replacement").copy(name = "Profile d"), latest,
        ))
        assertEquals(listOf(latest), retry)
        assertTrue(result.retryTargets(emptyList()).isEmpty())
        val success = updateSubscriptions(retry) {}
        assertEquals(1, success.succeeded)
        assertTrue(success.failures.isEmpty())
    }

    @Test fun busyAndCancellationStopTheBatchImmediately() {
        for (cause in listOf(ProfileBusy(), CancellationException())) {
            val seen = mutableListOf<String>()
            val thrown = runCatching {
                runBlocking {
                    updateSubscriptions(listOf(profile("a"), profile("b"))) {
                        seen += it.id
                        throw cause
                    }
                }
            }.exceptionOrNull()
            assertEquals(cause.javaClass, thrown?.javaClass)
            assertEquals(listOf("a"), seen)
        }
    }

    @Test fun usageIncludesBothDirectionsAndNeverWrapsOrClampsToQuota() {
        assertEquals(15L, SubscriptionUsage(8, 7, 10, 0).usedBytes)
        assertEquals(Long.MAX_VALUE, SubscriptionUsage(Long.MAX_VALUE, 1, 0, 0).usedBytes)
        assertEquals(0L, SubscriptionUsage(0, 0, 0, 1).usedBytes)
    }

    @Test fun usageRequiresSubscriptionAndAtLeastOneMeaningfulField() {
        val p = profile("a")
        val empty = SubscriptionUsage(0, 0, 0, 0)
        assertNull(p.subscriptionUsage)
        assertNull(p.copy(usage = empty).subscriptionUsage)
        for (usage in listOf(empty.copy(total = 1), empty.copy(expires = 1), empty.copy(upload = 1))) {
            assertEquals(usage, p.copy(usage = usage).subscriptionUsage)
            assertNull(p.copy(host = null, usage = usage).subscriptionUsage)
            assertNull(p.copy(composited = true, usage = usage).subscriptionUsage)
        }
    }

    @Test fun progressDistinguishesUnknownEmptyFullAndExceededQuotas() {
        val u = SubscriptionUsage(1, 2, 12, 0)
        assertNull(u.copy(total = 0).usedFraction)
        assertFalse(u.copy(total = 0).overQuota)
        assertEquals(0f, u.copy(upload = 0, download = 0).usedFraction)
        assertEquals(0.25f, u.usedFraction)
        assertEquals(1f, u.copy(total = 3).usedFraction)
        assertFalse(u.copy(total = 3).overQuota)
        assertEquals(1f, u.copy(total = 2).usedFraction)
        assertTrue(u.copy(total = 2).overQuota)
        val huge = u.copy(upload = Long.MAX_VALUE, total = Long.MAX_VALUE)
        assertTrue(huge.overQuota)
        assertEquals(1f, huge.usedFraction)
        assertFalse(huge.copy(download = 0).overQuota)
    }

    @Test fun expiryRefreshesOnlyAtFullDayBoundariesAndAtExpiry() {
        val day = 86_400_000L
        val end = 3 * day
        assertNull(subscriptionExpiry(0, end))
        assertNull(subscriptionExpiry(-1, end))
        assertEquals(SubscriptionExpiry(2, 101), subscriptionExpiry(end, day - 100))
        assertEquals(SubscriptionExpiry(1, 1), subscriptionExpiry(end, 2 * day))
        assertEquals(SubscriptionExpiry(0, day - 1), subscriptionExpiry(end, 2 * day + 1))
        assertEquals(SubscriptionExpiry(0, 1), subscriptionExpiry(end, end - 1))
        assertEquals(SubscriptionExpiry(0, null), subscriptionExpiry(end, end))
        assertTrue(subscriptionExpiry(end, end + 1)!!.expired)
    }

    @Test fun extremeExpiryKeepsLongDayCountAndPluralEnding() {
        val distant = subscriptionExpiry(Long.MAX_VALUE, 0)!!
        assertEquals(Long.MAX_VALUE / 86_400_000L, distant.days)
        assertEquals((distant.days % 100).toInt(), distant.quantity % 100)
        assertTrue(distant.refreshAfterMs!! in 1L..86_400_000L)
        assertEquals(distant, subscriptionExpiry(Long.MAX_VALUE, Long.MIN_VALUE))
    }
}
