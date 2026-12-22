package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.*
import androidx.lifecycle.withResumed
import java.util.UUID
import kotlinx.coroutines.*

internal class QrImage : QrStep {
    val key = "qr-${UUID.randomUUID()}"
    private var launched = false
    var claimed by mutableStateOf(false)
        private set

    fun launchOnce(): Boolean {
        if (launched) return false
        launched = true
        return true
    }

    fun claim(): Boolean {
        if (!launched || claimed) return false
        claimed = true
        return true
    }
}

@Composable
internal fun QrImagePicker(
    activity: ComponentActivity, app: Context, request: QrRequest, image: QrImage, decode: (() -> String?) -> Unit,
) {
    LaunchedEffect(activity, image) {
        fun delivered(uri: Uri?) {
            if (request.step !== image || image.claimed) return
            if (uri == null) request.move(image, null)
            else decode { readPhoto(app.contentResolver, uri) }
        }

        // Re-register the same opaque key on rotation, without launching twice.
        val picker = activity.activityResultRegistry.register(image.key, PickVisualMedia(), ::delivered)
        try {
            activity.lifecycle.withResumed {
                if (!activity.isFinishing && request.step === image && request.launchOnce()) {
                    picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                }
            }
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            request.move(image, QrError(R.string.no_photo, photo = true))
        } finally {
            picker.unregister()
        }
    }
}
