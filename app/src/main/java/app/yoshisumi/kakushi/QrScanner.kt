package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.*

internal sealed interface QrStep {
    fun close() {}
}

// These objects live only in the Activity's ViewModel. In particular the
// result must never enter a Bundle, a saved Compose field or a log message.
internal class QrResult(val text: String) : QrStep
internal class QrError(@StringRes val message: Int, val photo: Boolean = false) : QrStep {
    fun retry(): QrStep = if (photo) QrImage() else QrLive()
}

internal class QrScannerModel : ViewModel {
    constructor() : super()
    internal constructor(scope: CoroutineScope) : super(scope)

    var current by mutableStateOf<QrRequest?>(null)
        private set
    private var reading: Job? = null

    fun begin(photo: Boolean): Boolean {
        if (current != null || !viewModelScope.isActive) return false
        current = QrRequest(photo, QrTarget.Single)
        return true
    }

    fun decode(request: QrRequest, read: () -> String?) {
        val image = request.step as? QrImage ?: return
        if (current !== request || !request.claimPhoto()) return
        reading = viewModelScope.launch {
            val text = withContext(Dispatchers.IO) { read() }
            request.move(image, if (text.isNullOrBlank()) QrError(R.string.no_qr, photo = true) else QrResult(text))
        }
    }

    fun finish(request: QrRequest): Boolean {
        if (current !== request) return false
        current = null
        reading?.cancel()
        reading = null
        request.close()
        return true
    }

    override fun onCleared() { current?.let(::finish) }
}

// Call once from the page, outside any lazy item. false = live camera;
// true = system image picker. Only a successful read invokes onResult.
@Composable
internal fun rememberQrScan(onResult: (String) -> Unit): (Boolean) -> Unit {
    val activity = LocalActivity.current as ComponentActivity
    val model = remember(activity) { ViewModelProvider(activity)[QrScannerModel::class.java] }
    val haptics = LocalHapticFeedback.current
    val result by rememberUpdatedState(onResult)
    DisposableEffect(activity, model) {
        onDispose { if (!activity.isChangingConfigurations) model.current?.let(model::finish) }
    }
    model.current?.let { request ->
        QrScannerEffects(LocalContext.current, request, decode = { model.decode(request, it) }) { text ->
            if (model.finish(request) && text != null) result(text)
        }
    }
    // The pairing page can finish a request while its inert dialog fades out.
    QrPrompt(model.current, model::finish)
    return remember(model, activity, haptics) {
        { photo: Boolean ->
            if (!activity.isFinishing && activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                model.begin(photo)) haptics.step()
        }
    }
}

@Composable
internal fun QrScannerHost(
    context: Context, request: QrRequest, decode: (() -> String?) -> Unit, finish: (String?) -> Unit,
) {
    QrScannerEffects(context, request, decode, finish)
    QrPrompt(request)
}

@Composable
private fun QrScannerEffects(
    context: Context, request: QrRequest, decode: (() -> String?) -> Unit, finish: (String?) -> Unit,
) {
    val activity = LocalActivity.current as ComponentActivity
    DisposableEffect(activity, request) {
        onDispose { if (!activity.isChangingConfigurations) request.close() }
    }
    when (val step = request.step) {
        is QrImage -> QrImagePicker(activity, context.applicationContext, request, step, decode)
        is QrLive -> QrCameraLauncher(activity, request, step)
        is QrError -> Unit
        is QrResult, null -> LaunchedEffect(request, step) {
            activity.lifecycle.withResumed {
                if (!activity.isFinishing && request.step === step) finish(step?.text)
            }
        }
    }
}

// Only presentation data may outlive an explicit cancellation. Never hold a
// request, scanner task, photo, result or callback for an exit animation.
private class QrNotice(
    val key: Any, @StringRes val error: Int? = null,
    val offerPhoto: Boolean = false,
)

@Composable
private fun QrPrompt(request: QrRequest?, finishPairing: ((QrRequest) -> Boolean)? = null) {
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    var exiting by remember { mutableStateOf<QrNotice?>(null) }
    val step = request?.step
    if (step != null && exiting != null) SideEffect { exiting = null }
    val notice = when (step) {
        is QrLive -> return
        is QrError -> {
            LaunchedEffect(step) { haptics.performHapticFeedback(HapticFeedbackType.Reject) }
            remember(step) { QrNotice(Any(), error = step.message, offerPhoto = !step.photo) }
        }
        is QrImage -> {
            // Batch imports already block edits while a photo is being read.
            if (finishPairing == null || !step.claimed) return
            remember(step) { QrNotice(Any()) }
        }
        is QrResult -> return
        null -> exiting ?: return
    }
    key(notice.key) {
        val motion = rememberDialogMotion { exiting = null }
        fun cancel(): Boolean {
            if (motion.closing || request == null || step == null || request.step !== step) return false
            // Invalidate the step now. The batch host disappears with its
            // request; its completion must not depend on an animation.
            if (finishPairing == null) return request.move(step, null)
            if (!finishPairing(request)) return false
            exiting = notice
            return true
        }
        fun dismiss() { if (cancel()) motion.close() }
        fun choose(next: QrStep) {
            if (!motion.closing && step is QrError && request?.move(step, next) == true) haptics.step()
        }
        val image = notice.error == null
        KakushiAlertDialog(
            modifier = motion.modifier,
            onDismissRequest = ::dismiss,
            title = { Text(stringResource(if (image) R.string.photo else R.string.scan)) },
            text = {
                motion.BackPreview(::cancel)
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (image) LinearProgressIndicator(Modifier.fillMaxWidth())
                    notice.error?.let { message ->
                        Text(stringResource(message))
                        if (notice.offerPhoto) TextButton({ choose(QrImage()) }, enabled = !motion.closing) {
                            Text(stringResource(R.string.photo))
                        }
                    }
                }
            },
            confirmButton = {
                if (notice.error == R.string.qr_permission) Button({
                    try {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)))
                        dismiss()
                    } catch (_: RuntimeException) {
                        android.widget.Toast.makeText(context, R.string.no_settings, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }, enabled = !motion.closing) { Text(stringResource(R.string.settings)) }
                else if (notice.error != null) Button({ if (step is QrError) choose(step.retry()) }, enabled = !motion.closing) {
                    Text(stringResource(R.string.net_retry))
                }
            },
            dismissButton = {
                TextButton(::dismiss, enabled = !motion.closing) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
