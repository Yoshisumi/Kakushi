package app.yoshisumi.kakushi

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LauncherIcon(val alias: String) {
    Original("MainActivity"), Dynamic("DynamicLauncher");

    val other get() = if (this == Original) Dynamic else Original
}

// The launcher's component state is persistent and authoritative. There is no
// second preference to get out of sync on updates, restores or process death.
internal class IconSwitch(
    private val enabled: (LauncherIcon) -> Boolean,
    private val change: (LauncherIcon, Boolean) -> Unit,
    private val atomic: ((LauncherIcon) -> Unit)?,
) {
    private fun selected(): LauncherIcon? = LauncherIcon.entries.singleOrNull(enabled)

    fun read(): LauncherIcon = selected() ?: select(LauncherIcon.Original)

    fun select(target: LauncherIcon): LauncherIcon {
        val previous = selected()
        if (previous == target) return target
        if (atomic != null) atomic(target)
        else {
            // On Android 12 always enable the destination first. Never roll
            // back the only working entry, even if the second binder call
            // was applied but failed on its way back.
            try {
                if (!enabled(target)) change(target, true)
                check(enabled(target))
                if (enabled(target.other)) change(target.other, false)
            } catch (e: RuntimeException) {
                if (previous != null && enabled(previous) && enabled(target)) change(target, false)
                throw e
            }
        }
        check(selected() == target)
        return target
    }
}

internal class LauncherIcons(context: Context) {
    private val queue = SettingsQueue()
    private val current = MutableStateFlow<LauncherIcon?>(null)
    val selected = current.asStateFlow()
    private val pm = context.packageManager
    private val aliases = LauncherIcon.entries.associateWith {
        ComponentName(context.packageName, "${context.packageName}.${it.alias}")
    }

    private fun enabled(icon: LauncherIcon) = when (pm.getComponentEnabledSetting(aliases.getValue(icon))) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> icon == LauncherIcon.Original
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
    }

    private fun state(icon: LauncherIcon, enable: Boolean) = when {
        enable == (icon == LauncherIcon.Original) -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        enable -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    private val icons = IconSwitch(
        ::enabled,
        change = { icon, enable ->
            pm.setComponentEnabledSetting(aliases.getValue(icon), state(icon, enable), PackageManager.DONT_KILL_APP)
        },
        atomic = if (Build.VERSION.SDK_INT >= 33) ({ target ->
            pm.setComponentEnabledSettings(aliases.map { (icon, name) ->
                PackageManager.ComponentEnabledSetting(name, state(icon, icon == target), PackageManager.DONT_KILL_APP)
            })
        }) else null,
    )

    // Binder calls are serialized off the UI thread, including across rotation.
    fun read() = queue.submit {
        current.value = runCatching { icons.read() }.getOrNull()
    }

    fun select(icon: LauncherIcon) = queue.submit {
        // A Binder failure may arrive *after* the package change. Reconcile
        // before publishing so that two windows always agree on the switch.
        runCatching { icons.select(icon) }.recover { icons.read() }.getOrNull()
            .also { current.value = it }
    }
}

@Composable
internal fun LauncherIconRow(last: Boolean) {
    val context = LocalContext.current
    val icons = (context.applicationContext as KakushiApp).launcherIcons
    val scope = rememberCoroutineScope()
    val selected by icons.selected.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    fun refresh() {
        if (busy) return
        busy = true
        val read = icons.read()
        scope.launch {
            read.await()
            loaded = true
            busy = false
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }
    val title = stringResource(R.string.launcher_icon_dynamic)
    val error by rememberUpdatedState(stringResource(R.string.launcher_icon_error))
    if (loaded && selected == null) {
        val haptics = LocalHapticFeedback.current
        SettingRow(Icons.Rounded.Refresh, title, stringResource(R.string.launcher_icon_retry),
            first = false, last = last, enabled = !busy) {
            haptics.step()
            refresh()
        }
        return
    }
    SettingRow(null, title,
        first = false, last = last, checked = selected == LauncherIcon.Dynamic,
        enabled = selected != null && !busy,
        leading = { LauncherPreview(selected ?: LauncherIcon.Original) }) {
        val target = selected?.other ?: return@SettingRow
        busy = true
        val write = icons.select(target)
        scope.launch {
            if (write.await() != target)
                Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
            busy = false
        }
    }
}

@Composable
private fun LauncherPreview(icon: LauncherIcon) {
    val resources = LocalResources.current
    val theme = LocalContext.current.theme
    val size = with(LocalDensity.current) { 28.dp.roundToPx() }
    // Load the actual adaptive drawable with the system mask. Only the tiny
    // preview crossfades; the app's theme and launcher are independent.
    val preview by produceState<ImageBitmap?>(null, icon, size, resources, theme, LocalConfiguration.current) {
        val id = if (icon == LauncherIcon.Dynamic) R.mipmap.ic_launcher_dynamic else R.mipmap.ic_launcher
        value = withContext(Dispatchers.Default) {
            runCatching { resources.getDrawable(id, theme).toBitmap(size, size).asImageBitmap() }.getOrNull()
        }
    }
    Crossfade(preview, Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)),
        animationSpec = tween(160), label = "Launcher preview") { bitmap ->
        if (bitmap != null) Image(bitmap, contentDescription = null)
        else Icon(ImageVector.vectorResource(R.drawable.mark), contentDescription = null)
    }
}
