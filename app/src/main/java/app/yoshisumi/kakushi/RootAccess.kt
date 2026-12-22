package app.yoshisumi.kakushi

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class RootResult { GRANTED, MANAGER_OPENED, DENIED }

internal object RootAccess {
    private val shortcuts = setOf("com.rifsxd.ksunext", "com.twj.wksu")
    private val managers = listOf(
        "me.bmax.apatch", "me.weishu.kernelsu", "com.sukisu.nova",
        "com.sukisu.ultra", "com.resukisu.resukisu",
    ) + shortcuts

    // Called from the user's selection and once on return from a manager.
    // Running su itself is the permission request on prompt-based systems.
    suspend fun request(activity: Activity, openManager: Boolean = true): RootResult =
        check(openManager, ProcessBuilder::start) { launchManager(activity) }

    internal suspend fun check(
        openManager: Boolean,
        start: (ProcessBuilder) -> Process,
        timeoutMillis: Long = 30_000,
        launch: suspend () -> Boolean,
    ): RootResult {
        try {
            val granted = withTimeoutOrNull(timeoutMillis) {
                runInterruptible(Dispatchers.IO) { probe(start) }
            } ?: return RootResult.DENIED
            currentCoroutineContext().ensureActive()
            return when {
                granted -> RootResult.GRANTED
                openManager && launch() -> RootResult.MANAGER_OPENED
                else -> RootResult.DENIED
            }
        } catch (_: Exception) {
            // Preserve caller cancellation. A failed or interrupted check
            // must never turn into a late activity launch.
            currentCoroutineContext().ensureActive()
            return RootResult.DENIED
        }
    }

    private fun probe(start: (ProcessBuilder) -> Process): Boolean {
        val process = try {
            start(ProcessBuilder("su", "-c", "id -u"))
        } catch (_: IOException) {
            // Allowlist-based managers can hide su from unapproved apps.
            return false
        } catch (_: SecurityException) {
            return false
        }
        try {
            process.outputStream.close()
            return process.inputStream.use { stdout ->
                process.errorStream.use {
                    process.waitFor() == 0 && uidZero(stdout)
                }
            }
        } finally {
            if (Build.VERSION.SDK_INT >= 26) process.destroyForcibly() else process.destroy()
        }
    }

    // Only inspect the tiny, already-buffered result after exit. Waiting
    // for EOF can hang if a descendant inherited the pipe.
    private fun uidZero(stdout: InputStream): Boolean {
        val size = stdout.available()
        if (size !in 1..3) return false
        val bytes = ByteArray(size)
        if (stdout.read(bytes) != size) return false
        return when (bytes.toString(Charsets.US_ASCII)) {
            "0", "0\n", "0\r\n" -> true
            else -> false
        }
    }

    // An installed manager may be left over from a different kernel. Do
    // not guess which one controls access when several can be launched.
    internal fun <T : Any> managerTargets(launcher: (String) -> T?, shortcut: (String) -> T?): List<T> {
        val (name, main) = managers.mapNotNull { name ->
            launcher(name)?.let { name to it }
        }.singleOrNull() ?: return emptyList()
        return listOfNotNull(if (name in shortcuts) shortcut(name) else null, main)
    }

    private suspend fun launchManager(activity: Activity): Boolean {
        val targets = withContext(Dispatchers.IO) {
            val pm = activity.packageManager
            managerTargets(launcher = { name ->
                pm.getLaunchIntentForPackage(name)?.takeIf { it.component?.packageName == name }
            }, shortcut = { name ->
                // KernelSU Next and Wild KSU shortcuts.xml: superuser list
                // only. Android 13+ can reject external shortcut actions
                // absent from MainActivity's filters. Keep the launcher.
                val intent = Intent("ACTION_SUPERUSER").setPackage(name)
                val target = "$name.ui.MainActivity"
                val supported = Build.VERSION.SDK_INT < 33 || try {
                    pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0))?.activityInfo?.name == target
                } catch (_: RuntimeException) {
                    false
                }
                if (supported) intent.setClassName(name, target) else null
            })
        }
        if (activity.isFinishing || activity.isDestroyed) return false
        if (activity is LifecycleOwner && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            return false
        for (intent in targets) {
            try {
                activity.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        return false
    }
}
