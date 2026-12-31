package app.yoshisumi.kakushi

import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.google.zxing.common.BitMatrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ShareProfileDialog(profile: ProfileInfo, dismiss: () -> Unit) {
    val motion = rememberDialogMotion(dismiss)
    var confirmed by remember(profile) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { motion.close() }
    KakushiAlertDialog(
        modifier = motion.modifier,
        onDismissRequest = { motion.close() },
        title = { Text(stringResource(R.string.share_subscription)) },
        text = {
            motion.BackPreview()
            // Observe the dialog window: the activity loses focus when the dialog opens.
            val view = LocalView.current
            DisposableEffect(view) {
                val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                    if (!focused) motion.close()
                }
                view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                onDispose { view.viewTreeObserver.removeOnWindowFocusChangeListener(listener) }
            }
            if (!confirmed) {
                Text(stringResource(R.string.share_profile_warning), Modifier.verticalScroll(rememberScrollState()))
            } else if (!motion.closing) {
                ShareProfileContent(profile)
            }
        },
        dismissButton = {
            if (!confirmed) TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            val haptic = LocalHapticFeedback.current
            val view = LocalView.current
            TextButton({
                if (confirmed) motion.close()
                else if (!motion.closing && view.hasWindowFocus()) {
                    haptic.step()
                    confirmed = true
                }
            }, enabled = !motion.closing) {
                Text(stringResource(if (confirmed) android.R.string.ok else R.string.share_profile_show))
            }
        },
    )
}

@Composable
private fun ShareProfileContent(profile: ProfileInfo) {
    val context = LocalContext.current
    val result by produceState<ShareProfileResult?>(null, profile) {
        value = withContext(Dispatchers.IO) {
            shareProfileCode(profile.host) { context.profileStore().source(profile) }
        }
    }
    when (val state = result) {
        null -> CircularProgressIndicator()
        ShareProfileResult.Unavailable -> ShareMessage(R.string.share_profile_unavailable)
        ShareProfileResult.TooLong -> ShareMessage(R.string.share_profile_too_long)
        is ShareProfileResult.Code -> ShareProfileQr(state.modules)
    }
}

@Composable
private fun ShareMessage(message: Int) {
    Text(stringResource(message), Modifier.verticalScroll(rememberScrollState()))
}

@Composable
private fun ShareProfileQr(modules: BitMatrix) {
    val label = stringResource(R.string.share_profile_qr)
    var fits by remember(modules) { mutableStateOf(true) }
    Box(Modifier.size(280.dp).onSizeChanged { fits = minOf(it.width, it.height) >= modules.width }) {
        if (!fits) ShareMessage(R.string.share_profile_unavailable)
        else Canvas(Modifier.fillMaxSize().semantics { contentDescription = label }) {
            drawModules(modules)
        }
    }
}
