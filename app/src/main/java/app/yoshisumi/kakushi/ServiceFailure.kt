package app.yoshisumi.kakushi

import java.io.File
import java.io.RandomAccessFile

// Do not persist exception text, a profile name or an RPC error message.
internal fun serviceError(code: String): Int = when (code) {
    "read" -> R.string.read_failed
    "profile" -> R.string.profile_failed
    "extra_rule" -> R.string.startup_rule
    "permission" -> R.string.permission
    "foreground" -> R.string.denied
    "empty_access" -> R.string.net_empty_allow
    "fake_ip_routes" -> R.string.net_fake_ip_routes
    "tun" -> R.string.tun_failed
    "tproxy" -> R.string.net_tproxy_error
    "ebpf" -> R.string.net_ebpf_error
    "library" -> R.string.library_failed
    "large" -> R.string.large
    "ports" -> R.string.ports_error
    "local_auth" -> R.string.local_auth_error
    "local" -> R.string.local_error
    "concord_rejected" -> R.string.concord_rejected
    "concord_incompatible" -> R.string.concord_incompatible
    "concord_resource" -> R.string.concord_resource
    "concord_provider_file" -> R.string.concord_provider_file
    "concord_geo_file" -> R.string.concord_geo_file
    "concord_snapshot" -> R.string.concord_snapshot
    "concord_encrypted" -> R.string.concord_encrypted
    "concord_provider" -> R.string.concord_provider
    "selection" -> R.string.core_selection
    "selection_save" -> R.string.core_selection_save
    "network_settings" -> R.string.net_io_error
    "core_settings" -> R.string.core_save_error
    "overrides" -> R.string.ov_error
    "core_lost" -> R.string.core_lost
    else -> StartupIssue.byCode[code]?.message ?: R.string.failed
}

internal fun safeServiceReason(reason: String) =
    if (serviceError(reason) == R.string.failed) "failed" else reason

internal data class FailureReport(val at: Long, val message: Int) {
    val selection get() = message == R.string.core_selection_save
}

internal class ServiceFailure(private val base: File) {
    // A failed shortcut restart must not overwrite a still-unacknowledged
    // selection warning. Keep at most the latest report of each kind.
    private val stopped = File(base, "service-failure")
    private val selection = File(base, "service-selection-warning")

    // The UI can finish dismissing an old report while :concord publishes a
    // new one. Lock a stable inode, not the file replaced by atomicWrite.
    private fun <T> locked(action: () -> T) = synchronized(ServiceFailure::class.java) {
        RandomAccessFile(File(base, ".service-failure.lock"), "rw").use {
            it.channel.lock()
            action()
        }
    }

    fun record(reason: String, at: Long = System.currentTimeMillis()) {
        val code = safeServiceReason(reason)
        val pending = if (code == "selection_save") selection else stopped
        locked { pending.atomicWrite { it.write("$at:$code".encodeToByteArray()) } }
    }

    fun prepareStart() {
        if (stopped.isFile) locked { stopped.delete() }
    }

    private fun File.report(): FailureReport? {
        if (!isFile || length() !in 1..80) return null
        val record = readText()
        val at = record.substringBefore(':').toLongOrNull() ?: return null
        return FailureReport(at, serviceError(record.substringAfter(':')))
    }

    fun reports(): List<FailureReport> = locked { listOfNotNull(stopped.report(), selection.report()) }

    fun acknowledge(report: FailureReport) {
        val pending = if (report.selection) selection else stopped
        locked<Unit> { if (pending.report() == report) pending.delete() }
    }
}
