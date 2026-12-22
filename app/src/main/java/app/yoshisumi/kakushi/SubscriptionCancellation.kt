package app.yoshisumi.kakushi

import java.util.IdentityHashMap
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers

// One owner per import or batch. Neither registration nor cancellation holds
// the monitor across network IO, including disconnect().
internal class SubscriptionCancellation {
    private val active = IdentityHashMap<HttpsURLConnection, Unit>()
    @Volatile private var cancelled = false

    fun checkActive() {
        if (cancelled) throw CancellationException()
    }

    @Synchronized fun attach(request: HttpsURLConnection) {
        checkActive()
        active[request] = Unit
    }

    @Synchronized fun detach(request: HttpsURLConnection): Boolean =
        active.remove(request) != null

    fun cancel() {
        val pending = synchronized(this) {
            if (cancelled) return
            cancelled = true
            active.keys.toList().also { active.clear() }
        }
        for (request in pending) {
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                request.disconnectQuietly()
            }
        }
    }
}

internal fun HttpsURLConnection.disconnectQuietly() {
    try {
        disconnect()
    } catch (_: Exception) {
        // Cleanup must not replace a cancellation or the result of publication.
    }
}
