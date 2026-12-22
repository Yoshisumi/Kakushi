package app.yoshisumi.kakushi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface NetworkSnapshot {
    data class Ready(val settings: NetworkSettings) : NetworkSnapshot
    data object Damaged : NetworkSnapshot
    data object Unavailable : NetworkSnapshot
}

// Only a confirmed reset from a running session may skip the session lease.
// Both paths still serialize with the service's startup snapshot.
internal fun <T> ProfileStore.withSettingsResetLock(online: Boolean, action: () -> T): T =
    if (online) snapshot(action) else exclusive(action)

internal class NetworkRecovery(private val queue: SettingsQueue) {
    private val current = MutableStateFlow<NetworkSnapshot?>(null)
    val snapshot = current.asStateFlow()

    // Publish inside the queue: a late awaiter must never replace a newer result.
    private fun publish(action: () -> NetworkSettings) {
        try {
            current.value = NetworkSnapshot.Ready(action())
        } catch (e: ProfileBusy) {
            // A lock or the confirmation guard rejected the edit. Keep the last snapshot.
            throw e
        } catch (e: Exception) {
            current.value = if (e is InvalidNetworkSettings) NetworkSnapshot.Damaged
                else NetworkSnapshot.Unavailable
            throw e
        }
    }

    fun refresh(file: () -> NetworkFile) = queue.read { publish { file().read() } }

    fun update(store: () -> ProfileStore, file: () -> NetworkFile, change: (NetworkSettings) -> NetworkSettings) =
        queue.submit {
            publish {
                store().snapshot {
                    val source = file()
                    val previous = source.read()
                    change(previous).also { if (it != previous) source.write(it) }
                }
            }
        }

    fun reset(
        store: () -> ProfileStore, file: () -> NetworkFile, online: Boolean = false, canReset: () -> Boolean,
    ) = queue.submit {
        publish {
            store().withSettingsResetLock(online) {
                val source = file()
                // Confirmation may outlive a repair in another window or an import.
                try {
                    source.read()
                } catch (e: InvalidNetworkSettings) {
                    if (current.value != NetworkSnapshot.Damaged) throw e
                    if (!canReset()) throw ProfileBusy()
                    NetworkSettings().also(source::write)
                }
            }
        }
    }
}
