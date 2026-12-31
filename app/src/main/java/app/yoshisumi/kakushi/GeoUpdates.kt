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
import android.net.Uri
import androidx.core.content.edit
import java.io.DataInputStream
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

private const val GEO_JOB = 0x4b5002
private const val GEO_CONNECTED_JOB = 0x4b5085
private const val GEO_DUE_JOB = 0x4b5087
private const val DAYS = "days"
private const val LAST = "last-complete"

internal fun geoDue(days: Int, last: Long, now: Long): Boolean =
    days in setOf(1, 7, 30) && (last <= 0 || last > now || now - last >= geoPeriodMillis(days))

internal fun HomeControl.allowsGeoUpdate(expected: Long) =
    expected != 0L && session == expected && phase == "running" && pause == 0L

internal fun geoPeriodMillis(days: Int): Long {
    require(days == 0 || days == 1 || days == 7 || days == 30)
    return days * 86_400_000L
}

// Only the GeoBatch owner writes this snapshot. A recreated chooser skips
// completed files even if cancellation raced the return from Dispatchers.IO.
internal class GeoRefresh {
    @Volatile var completed = emptySet<String>()
        private set
    private val downloaded = mutableSetOf<String>()
    val allDownloaded get() = downloaded.containsAll(geoFiles)

    fun installed(name: String, online: Boolean) {
        if (online) downloaded.add(name) else downloaded.remove(name)
        completed += name
    }
}

internal object GeoUpdates {
    private val batch = GeoBatch()
    val running: StateFlow<Boolean> = batch.running
    val revision: StateFlow<Long> = batch.revision

    suspend fun receive(context: Context, progress: (String) -> Unit,
        listen: suspend (install: suspend (DataInputStream) -> Unit) -> Unit,
    ) {
        // Reserve before displaying the one-time QR. A scheduled job starting
        // while the phone is scanning must not consume an accepted invitation.
        batch.run(exclusive = true) {
            listen { input -> installReceived(context, input, progress) }
            geoFiles.size
        }
    }

    private suspend fun installReceived(context: Context, input: DataInputStream, progress: (String) -> Unit) {
        val base = context.noBackupFilesDir.canonicalFile
        val files = mutableMapOf<String, File>()
        val task = currentCoroutineContext()
        try {
            for (name in geoFiles) {
                task.ensureActive()
                progress(name)
                val file = File.createTempFile("geo-download-", ".tmp", base)
                files[name] = file
                file.outputStream().use { out -> input.readDatabase(out) { task.ensureActive() } }
                verifyDatabase(file, name)
            }
            val store = GlobalGeoStore(base)
            for ((name, file) in files) {
                store.install(name, file, GeoSource.Manual.id, selectSource = true) { task.ensureActive() }
            }
        } finally {
            files.values.forEach { it.delete() }
        }
    }

    suspend fun download(context: Context, source: GeoSource, requested: Set<String>, round: GeoRefresh,
        failed: (String, GeoFailure) -> Unit, progress: (GeoProgress) -> Unit): Int =
        runDownload(context, source, requested, progress, manual = true, round = round, failed = failed) {
            it.openConnection() as HttpsURLConnection
        }

    suspend fun local(context: Context, name: String, uri: Uri, round: GeoRefresh) {
        batch.run(exclusive = true) {
            val base = context.noBackupFilesDir.canonicalFile
            require(name in geoFiles && uri.scheme == "content")
            val task = currentCoroutineContext()
            val staged = File.createTempFile("geo-download-", ".tmp", base)
            try {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    staged.outputStream().use { out ->
                        input.copyBounded(out, 128 shl 20) { task.ensureActive() }
                        out.fd.sync()
                    }
                }
                GlobalGeoStore(base).install(name, staged, GeoSource.Manual.id, selectSource = true) { task.ensureActive() }
                round.installed(name, online = false)
            } finally {
                staged.delete()
            }
            1
        }
    }

    private suspend fun downloadScheduled(context: Context, params: JobParameters,
        source: GeoSource, connected: () -> Boolean): Int = coroutineScope {
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val pinned = (if (Build.VERSION.SDK_INT >= 28) params.network else manager.activeNetwork)
            ?: return@coroutineScope 0
        val unmetered = NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        val open = unmeteredGeoOpener({
            connected() && (Build.VERSION.SDK_INT >= 28 || manager.activeNetwork == pinned) &&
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
            runDownload(context, source, geoFiles.toSet(), {}, manual = false, connected = connected, open = open)
        } finally {
            manager.unregisterNetworkCallback(callback)
        }
    }

    private suspend fun runDownload(
        context: Context, source: GeoSource, requested: Set<String>, progress: (GeoProgress) -> Unit,
        manual: Boolean, round: GeoRefresh = GeoRefresh(), connected: () -> Boolean = { true },
        failed: (String, GeoFailure) -> Unit = { _, _ -> }, open: (URL) -> HttpsURLConnection,
    ): Int = batch.run(exclusive = true) {
        try {
            val base = context.applicationContext.noBackupFilesDir.canonicalFile
            require(source.root != null)
            // A different owner may have completed while this job was binding.
            if (!manual && (!connected() || !due(context, interval(context)) || readGeoSource(base) != source)) return@run 0
            val store = GlobalGeoStore(base)
            val task = currentCoroutineContext()
            val count = downloadGeoAssets(base, { name, staged, origin ->
                store.install(name, staged, origin, selectSource = manual) {
                    task.ensureActive()
                    if (!connected()) throw CancellationException()
                }
                round.installed(name, online = true)
            }, source, requested, progress, failed, open)
            if (count > 0 && round.allDownloaded) {
                preferences(context).edit { putLong(LAST, System.currentTimeMillis()) }
            }
            count
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            0
        }
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences("geo-updates", Context.MODE_PRIVATE)

    fun interval(context: Context): Int = preferences(context).getInt(DAYS, 0)

    private fun due(context: Context, days: Int) =
        geoDue(days, preferences(context).getLong(LAST, 0), System.currentTimeMillis())

    // Android may run a periodic job anywhere in its flex window. When that
    // precedes LAST + period, keep one unmetered check for the actual due time.
    @Synchronized private fun scheduleRemainder(context: Context, days: Int) {
        if (interval(context) != days) return
        val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
        if (scheduler.getPendingJob(GEO_JOB)?.extras?.getInt(DAYS) != days) return
        val elapsed = System.currentTimeMillis() - preferences(context).getLong(LAST, 0)
        val wait = (geoPeriodMillis(days) - elapsed).coerceIn(0L, geoPeriodMillis(days))
        val job = JobInfo.Builder(GEO_DUE_JOB, ComponentName(context, GeoUpdateJob::class.java))
            .setExtras(PersistableBundle().apply { putInt(DAYS, days) })
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setMinimumLatency(wait)
            .setPersisted(true)
            .build()
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
    }

    // Called by :concord. The scheduler, unlike SharedPreferences, is shared
    // between processes. A missed period can be caught up on the next connection.
    fun onConnected(context: Context) {
        runCatching {
            val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
            if (scheduler.getPendingJob(GEO_JOB) == null) return
            scheduler.schedule(JobInfo.Builder(GEO_CONNECTED_JOB, ComponentName(context, GeoUpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).build())
        }
    }

    suspend fun updateIfDue(context: Context, params: JobParameters): Boolean {
        val days = interval(context)
        if (days == 0) return false
        if ((params.jobId == GEO_JOB || params.jobId == GEO_DUE_JOB) && params.extras.getInt(DAYS) != days) return false
        val source = withContext(Dispatchers.IO) { readGeoSource(context.noBackupFilesDir) }
            ?.takeIf { it.root != null } ?: return false
        if (!due(context, days)) {
            if (params.jobId == GEO_JOB) withContext(Dispatchers.IO) { scheduleRemainder(context, days) }
            return false
        }
        val proxy = (context.applicationContext as KakushiApp).proxy
        proxy.startPage(false)
        try {
            val state = proxy.state
            withTimeoutOrNull(5000) { awaitDeviceControlState { state.phase != "checking" } }
                ?: return interval(context) == days
            val session = state.sessionId
            fun connected() = state.homeControl.allowsGeoUpdate(session) && interval(context) == days
            if (!connected() || !due(context, days)) return false
            // The current owner may fail or be cancelled. Recheck eligibility
            // and the last completed round when JobScheduler calls back.
            if (running.value) return true
            return supervisorScope {
                val transfer = async(Dispatchers.IO) { downloadScheduled(context, params, source, ::connected) }
                val guard = launch {
                    while (transfer.isActive && connected()) delay(250)
                    if (transfer.isActive) transfer.cancel()
                }
                try { transfer.await() < geoFiles.size && due(context, days) } finally { guard.cancel() }
            }
        } finally {
            proxy.stopPage(false)
        }
    }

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
        val catchUp = scheduler.getPendingJob(GEO_DUE_JOB)
        if (catchUp != null && (days == 0 || catchUp.extras.getInt(DAYS) != days)) scheduler.cancel(GEO_DUE_JOB)
        if (days == 0) {
            if (current != null) scheduler.cancel(GEO_JOB)
            if (scheduler.getPendingJob(GEO_CONNECTED_JOB) != null) scheduler.cancel(GEO_CONNECTED_JOB)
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
    private val work = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val retry = try {
                GeoUpdates.updateIfDue(this@GeoUpdateJob, params)
            } catch (_: LinkageError) {
                // The native verifier is unavailable. Don't crash a background launch.
                true
            } catch (_: Exception) {
                ensureActive()
                true
            }
            if (isActive) {
                work.remove(params.jobId)
                jobFinished(params, retry)
            }
        }
        work[params.jobId] = job
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
