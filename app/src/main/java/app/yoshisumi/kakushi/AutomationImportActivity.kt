package app.yoshisumi.kakushi

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException

// One confirmation and result per incoming Activity, independent of other
// windows and imports. Never put the URL or a submitted flag into a Bundle.
internal class IncomingImport : ViewModel() {
    val cancellation = SubscriptionCancellation()
    private var link: AutomationLink? = null
    private var publishing = false
    private var notified = false
    @Volatile private var closed = false
    val origin get() = link?.origin.orEmpty()
    var message by mutableStateOf<Int?>(null)
        private set

    fun open(source: AutomationLink?): Boolean {
        if (closed) return false
        if (link == null && message == null) link = source
        return link != null || message != null
    }

    fun submit(state: Dashboard): AutomationLink? {
        if (!state.readyForImport || closed) return null
        val source = link ?: return null
        link = null
        message = R.string.importing
        return source
    }

    fun complete(success: Boolean) {
        if (!closed && message == R.string.importing)
            message = if (success) R.string.automation_imported else R.string.import_failed
    }

    fun takeFeedback(): Boolean? {
        if (closed || notified || message == null || message == R.string.importing) return null
        notified = true
        return message == R.string.automation_imported
    }

    fun checkActive() {
        if (closed) throw CancellationException()
    }

    // The worker claims publication immediately before selection or commit
    // of an inactive import. Back wins until then, even while waiting for IO.
    @Synchronized fun beforePublish() {
        checkActive()
        publishing = true
    }

    @Synchronized fun dismiss(): Boolean {
        if (publishing && message == R.string.importing) return false
        closed = true
        link = null
        cancellation.cancel()
        return true
    }

    override fun onCleared() { dismiss() }
}

class AutomationImportActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val source = if (savedInstanceState == null && intent.action == Intent.ACTION_VIEW && intent.type == null)
            parseAutomationLink(intent.dataString) else null
        // No forwarding of the incoming intent, extras, flags or URI grants.
        intent = Intent()
        super.onCreate(savedInstanceState)
        if (television) return finish()
        val request = ViewModelProvider(this)[IncomingImport::class.java]
        if (!request.open(source)) {
            if (savedInstanceState == null) automationMessage(R.string.automation_invalid)
            return finish()
        }
        setContent {
            KakushiTheme {
                val status = request.message
                val motion = rememberDialogMotion { finish() }
                val pending = status == R.string.importing
                val haptics = LocalHapticFeedback.current
                val lifecycle = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
                LaunchedEffect(status, lifecycle) {
                    if (lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        request.takeFeedback()?.let { success ->
                            haptics.performHapticFeedback(if (success) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
                        }
                    }
                }
                fun close() { if (!motion.closing && request.dismiss()) motion.close() }
                val message = when {
                    status != null -> stringResource(status)
                    state.importing -> stringResource(R.string.importing)
                    state.preparing || state.phase == "checking" -> stringResource(R.string.checking)
                    state.phase == "starting" -> stringResource(R.string.starting)
                    state.phase == "stopping" -> stringResource(R.string.stopping)
                    !state.readyForImport -> stringResource(R.string.automation_disconnect)
                    else -> stringResource(R.string.automation_confirm, request.origin)
                }
                KakushiAlertDialog(
                    modifier = motion.modifier,
                    onDismissRequest = ::close,
                    title = { Text(stringResource(R.string.import_profile)) },
                    text = {
                        motion.BackPreview(request::dismiss)
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text(message)
                            if (status == null && state.running && state.readyForImport)
                                Text(stringResource(R.string.import_live), Modifier.padding(top = 12.dp))
                            if (pending) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                        }
                    },
                    dismissButton = {
                        if (status == null) TextButton(onClick = ::close) {
                            Text(stringResource(android.R.string.cancel))
                        }
                    },
                    confirmButton = {
                        if (status != null) {
                            TextButton(onClick = ::close, enabled = !motion.closing) {
                                Text(stringResource(if (pending) android.R.string.cancel else android.R.string.ok))
                            }
                        } else {
                            Button(enabled = state.readyForImport && !motion.closing, onClick = {
                                if (!motion.closing) request.submit(state)?.let { link ->
                                    haptics.step()
                                    proxy.load(request::complete) {
                                        importSubscription(link.url, link.host, request::beforePublish,
                                            request.cancellation, request::checkActive)
                                    }
                                }
                            }) { Text(stringResource(R.string.import_link)) }
                        }
                    },
                )
            }
        }
    }
}
