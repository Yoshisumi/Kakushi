package app.yoshisumi.kakushi

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val ProfileInfo.batchEligible get() = host != null && !edited && !composited && !encrypted

// Only search labels already shown by the list, never URLs, YAML or UUIDs.
internal fun List<ProfileInfo>.matchingProfiles(query: String?): List<ProfileInfo> {
    if (query == null) return this
    val terms = SearchTerms(query)
    return if (terms.isEmpty) this else filter { terms.matches(it.name, it.host.orEmpty()) }
}

internal val SubscriptionUsage.usedBytes: Long
    get() = upload + download.coerceAtMost(Long.MAX_VALUE - upload)

internal val ProfileInfo.subscriptionUsage: SubscriptionUsage?
    get() = usage?.takeIf {
        host != null && !composited && (it.total > 0 || it.usedBytes > 0 || it.expires > 0)
    }

internal val SubscriptionUsage.usedFraction: Float?
    get() = if (total > 0) (usedBytes.toDouble() / total).coerceIn(0.0, 1.0).toFloat() else null

internal val SubscriptionUsage.overQuota: Boolean
    get() = total > 0 && (upload > total || download > total - upload)

private const val DAY_MS = 86_400_000L

internal data class SubscriptionExpiry(val days: Long, val refreshAfterMs: Long?) {
    val expired get() = refreshAfterMs == null
    // Android selects plurals with an Int. Preserve Russian endings even for very distant dates.
    val quantity get() = if (days <= Int.MAX_VALUE) days.toInt() else 100 + (days % 100).toInt()
}

internal fun subscriptionExpiry(expires: Long, now: Long): SubscriptionExpiry? {
    if (expires <= 0) return null
    if (expires <= now) return SubscriptionExpiry(0, null)
    val remaining = if (now < expires - Long.MAX_VALUE) Long.MAX_VALUE else expires - now
    // Exactly 24 hours is still one full day. The label changes one millisecond later.
    return SubscriptionExpiry(remaining / DAY_MS,
        if (remaining < DAY_MS) remaining else remaining % DAY_MS + 1)
}

internal enum class UpdateIssue { CHANGED, TIMEOUT, IO, INVALID, OTHER }

internal data class UpdateFailure(val id: String, val name: String, val issue: UpdateIssue)

internal data class ProfileUpdateResult(val succeeded: Int, val failures: List<UpdateFailure>, val skippedEdits: Int = 0) {
    fun retryTargets(latest: List<ProfileInfo>): List<ProfileInfo> {
        val ids = failures.mapTo(mutableSetOf()) { it.id }
        return latest.filter { it.batchEligible && ids.remove(it.id) }
    }
}

// Keep downloads serial. ProfileStore.update checks the revision on both source read
// and publication; a retry takes a fresh snapshot and never reuses a stale ProfileInfo.
internal suspend fun updateSubscriptions(
    profiles: List<ProfileInfo>,
    update: suspend (ProfileInfo) -> Unit,
): ProfileUpdateResult {
    val failures = mutableListOf<UpdateFailure>()
    var succeeded = 0
    for (profile in profiles) {
        if (!profile.batchEligible) continue
        currentCoroutineContext().ensureActive()
        try {
            update(profile)
            succeeded++
        } catch (e: Exception) {
            val issue = when (e) {
                is CancellationException, is ProfileBusy -> throw e
                is ProfileConflict -> UpdateIssue.CHANGED
                is SocketTimeoutException -> UpdateIssue.TIMEOUT
                is IOException -> UpdateIssue.IO
                is IllegalArgumentException, is InvalidNode -> UpdateIssue.INVALID
                else -> UpdateIssue.OTHER
            }
            failures += UpdateFailure(profile.id, cleanProfileName(profile.name), issue)
        }
    }
    currentCoroutineContext().ensureActive()
    return ProfileUpdateResult(succeeded, failures,
        profiles.count { it.host != null && it.edited && !it.composited })
}
