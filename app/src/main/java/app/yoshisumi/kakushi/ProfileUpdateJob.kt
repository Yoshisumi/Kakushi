package app.yoshisumi.kakushi

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.*

private const val UPDATE_JOB = 0x4b5001

// A single persisted timer, independent of the number of subscriptions. Android
// may defer the tick; each profile is checked against its own last successful write.
internal fun Context.scheduleProfiles(profiles: List<ProfileInfo>) {
    val scheduler = checkNotNull(getSystemService(JobScheduler::class.java))
    val scheduled = scheduler.getPendingJob(UPDATE_JOB) != null
    if (profiles.none { !it.encrypted && it.host != null && it.minutes > 0 }) {
        if (scheduled) scheduler.cancel(UPDATE_JOB)
    } else if (!scheduled) {
        val info = JobInfo.Builder(UPDATE_JOB, ComponentName(this, ProfileUpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(15 * 60_000L)
            .setPersisted(true)
            .build()
        check(scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS)
    }
}

class ProfileUpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work?.cancel()
        work = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val store = profileStore()
                    for (profile in store.list()) {
                        ensureActive()
                        if (!profile.due(System.currentTimeMillis())) continue
                        try {
                            store.update(profile)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: ProfileBusy) {
                            break
                        } catch (_: Exception) {
                            // Retry on the next tick, independent of other subscriptions.
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No subscription details in system logs.
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
