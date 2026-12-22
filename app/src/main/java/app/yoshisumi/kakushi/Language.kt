package app.yoshisumi.kakushi

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

internal val languageNames = linkedMapOf(
    "en" to "English", "ja-JP" to "日本語", "ko-KR" to "한국어",
    "ru" to "Русский", "vi" to "Tiếng Việt", "zh" to "简体中文", "zh-TW" to "正體中文",
)

internal fun currentLanguage(context: Context): String =
    if (Build.VERSION.SDK_INT >= 33) {
        context.getSystemService(LocaleManager::class.java)!!.applicationLocales[0]?.toLanguageTag().orEmpty()
    } else context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("locale", "").orEmpty()

internal fun localizedContext(context: Context, language: String = currentLanguage(context)): Context {
    if (Build.VERSION.SDK_INT >= 33 || language !in languageNames) return context
    val config = Configuration(context.resources.configuration)
    config.setLocales(LocaleList.forLanguageTags(language))
    return context.createConfigurationContext(config)
}

internal fun android.app.Activity.applyLanguage(tag: String) {
    if (tag.isNotEmpty() && tag !in languageNames) return
    if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java)!!.applicationLocales = LocaleList.forLanguageTags(tag)
    } else {
        getSharedPreferences("appearance", Context.MODE_PRIVATE).edit { putString("locale", tag) }
        recreate()
    }
}

@Composable
internal fun LanguageRow(last: Boolean) {
    val activity = LocalActivity.current ?: return
    val current = remember(activity, LocalConfiguration.current) { currentLanguage(activity) }
    val system = stringResource(R.string.system)
    val choices = remember(system) { mapOf("" to system) + languageNames }
    var show by remember { mutableStateOf(false) }
    // Apply after dismissal, even if the activity was recreated during the fade.
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(show, pending) {
        if (show) return@LaunchedEffect
        val tag = pending ?: return@LaunchedEffect
        pending = null
        if (tag == current || tag !in choices) return@LaunchedEffect
        activity.applyLanguage(tag)
    }
    SettingRow(ImageVector.vectorResource(R.drawable.network), stringResource(R.string.language), choices[current],
        last = last) { show = true }
    if (!show) return
    val motion = rememberDialogMotion { show = false }
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() }, scrollBody = true,
        title = { Text(stringResource(R.string.language)) },
        text = {
            motion.BackPreview()
            val haptics = LocalHapticFeedback.current
            Column(Modifier.selectableGroup()) {
                choices.forEach { (tag, name) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput()
                        .selectable(current == tag, role = Role.RadioButton) {
                            if (current != tag && !motion.closing) {
                                haptics.step()
                                pending = tag
                            }
                            motion.close()
                        }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = current == tag, onClick = null)
                        Text(name, Modifier.padding(start = 16.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } },
    )
}
