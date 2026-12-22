package app.yoshisumi.kakushi

import android.app.ActivityManager
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import android.os.Process
import androidx.core.content.edit
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

private const val GEO_JOB = 0x4b5002
private const val DAYS = "days"

internal fun geoPeriodMillis(days: Int): Long {
    require(days == 0 || days == 1 || days == 7 || days == 30)
    return days * 86_400_000L
}

internal object GeoUpdates {
    private val batch = GeoBatch()
    val running: StateFlow<Boolean> = batch.running
    val revision: StateFlow<Long> = batch.revision

    suspend fun download(context: Context): Int =
        runDownload(context) { it.openConnection() as HttpsURLConnection }

    suspend fun downloadScheduled(context: Context, params: JobParameters): Int = coroutineScope {
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val pinned = (if (Build.VERSION.SDK_INT >= 28) params.network else manager.activeNetwork)
            ?: return@coroutineScope 0
        val unmetered = NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        val open = unmeteredGeoOpener({
            (Build.VERSION.SDK_INT >= 28 || manager.activeNetwork == pinned) &&
                manager.getNetworkCapabilities(pinned)?.hasCapability(unmetered) == true
        }) { url -> pinned.openConnection(url) as HttpsURLConnection }

        // Stop a blocked read too if this network disappears or becomes metered.
        // Cancel only this child scope; the service still reports a retry.
        val transfer = coroutineContext.job
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network == pinned) transfer.cancel()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network == pinned && !capabilities.hasCapability(unmetered)) transfer.cancel()
            }
        }
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addCapability(unmetered)
            .build()
        manager.registerNetworkCallback(request, callback)
        try {
            runDownload(context, open)
        } finally {
            manager.unregisterNetworkCallback(callback)
        }
    }

    private suspend fun runDownload(context: Context, open: (URL) -> HttpsURLConnection): Int = batch.run {
        try {
            val base = context.applicationContext.noBackupFilesDir.canonicalFile
            val store = GlobalGeoStore(base)
            val task = currentCoroutineContext()
            downloadGeoAssets(base, { name, staged, source ->
                store.install(name, staged, source, checkActive = { task.ensureActive() })
            }, open)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            0
        }
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences("geo-updates", Context.MODE_PRIVATE)

    fun interval(context: Context): Int = preferences(context).getInt(DAYS, 0)

    @Synchronized fun setInterval(context: Context, days: Int) {
        val previous = interval(context)
        schedule(context, days)
        if (previous == days) return
        val prefs = preferences(context)
        try {
            // KTX edit(commit = true) discards the result needed for rollback.
            @Suppress("UseKtx")
            val saved = prefs.edit().putInt(DAYS, days).commit()
            check(saved)
        } catch (e: Exception) {
            // A failed commit can still change the in-process preference.
            prefs.edit { putInt(DAYS, previous) }
            schedule(context, previous)
            throw e
        }
    }

    // Force-stop can remove persisted jobs. Reconcile on the next main process
    // start; :concord must not write using its own SharedPreferences cache.
    fun restore(app: Application) {
        try {
            val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
            else app.getSystemService(ActivityManager::class.java)?.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }?.processName
            if (process == app.packageName) synchronized(this) { schedule(app, interval(app)) }
        } catch (_: Exception) {
            // Keep the saved preference and try again on the next launch.
        }
    }

    private fun schedule(context: Context, days: Int) {
        val period = geoPeriodMillis(days)
        val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
        val current = scheduler.getPendingJob(GEO_JOB)
        if (days == 0) {
            if (current != null) scheduler.cancel(GEO_JOB)
            return
        }
        // Replacing an identical job would reset its window and retry backoff.
        if (current != null && current.extras.getInt(DAYS) == days && current.intervalMillis == period) return
        val job = JobInfo.Builder(GEO_JOB, ComponentName(context, GeoUpdateJob::class.java))
            .setExtras(PersistableBundle().apply { putInt(DAYS, days) })
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPeriodic(period, period / 10)
            .setBackoffCriteria(3_600_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setPersisted(true)
            .build()
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
    }
}

class GeoUpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work?.cancel()
        work = scope.launch {
            val retry = try {
                withContext(Dispatchers.IO) {
                    val days = params.extras.getInt(DAYS)
                    if (days == 0 || days != GeoUpdates.interval(this@GeoUpdateJob)) return@withContext false
                    GeoUpdates.downloadScheduled(this@GeoUpdateJob, params) < geoFiles.size
                }
            } catch (_: LinkageError) {
                // The native verifier is unavailable. Don't crash a background launch.
                true
            } catch (_: Exception) {
                ensureActive()
                true
            }
            if (isActive) {
                work = null
                jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work = null
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
