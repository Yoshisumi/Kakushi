package app.yoshisumi.kakushi

import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.location.LocationManagerCompat

internal fun Context.hasWifiPrecision() =
    checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun Context.wifiLocationEnabled() = runCatching {
    getSystemService(LocationManager::class.java)?.let { LocationManagerCompat.isLocationEnabled(it) } == true
}.getOrDefault(false)

// Main publishes decisions; only the serial service worker may change routing.
// A later network invalidates both queued decisions and the previous resume button.
internal class VpnWifiSwitch(
    private val transition: (Boolean) -> Unit,
) {
    private class Decision(val capture: Boolean)
    @Volatile private var latest = Decision(true)
    private var applied: Decision? = null
    private var sequence = 0L
    private var capturing = true
    var pauseId = 0L
        private set

    fun publish(capture: Boolean) { latest = Decision(capture) }

    fun apply(resume: Long = 0L): Boolean {
        var next = latest
        if (resume != 0L) {
            if (next !== applied || resume != pauseId) return false
        } else if (next === applied) return false
        var manual = resume != 0L
        while (true) {
            val capture = manual || next.capture
            if (capture != capturing) transition(capture)
            capturing = capture
            applied = next
            val pending = latest
            if (pending === next) break
            // A switch can arrive during an RPC. Finish the current handoff,
            // then reconcile before publishing any stale pause or resume.
            next = pending
            manual = false
        }
        pauseId = if (capturing) 0L else ++sequence
        return true
    }
}

// The UI and paired controllers edit the mode to use when not paused.
// Never persist the temporary override or change the inherited descriptor.
internal class SessionMode(initial: String, private val change: (String, Boolean) -> Unit) {
    var requested = initial
        private set
    private var paused = false

    fun select(name: String) {
        require(name == "rule" || name == "global" || name == "direct")
        if (!paused && name != requested) change(name, false)
        requested = name
    }

    fun capture(enabled: Boolean) {
        if (paused == !enabled) return
        if (requested != "direct") change(if (enabled) requested else "direct", true)
        paused = !enabled
    }
}
