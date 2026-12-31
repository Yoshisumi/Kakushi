package app.yoshisumi.kakushi

import android.Manifest.permission.INTERNET
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.*

class AccessActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { AccessPage(state, ::finish) } }
    }
}

private data class AccessApp(
    val info: ApplicationInfo, val label: String, val installed: Long, val updated: Long,
    val rule: AccessPackage,
) {
    val name get() = rule.name
    val sortLabel = label.lowercase()
}

@Suppress("DEPRECATION")
private fun Context.loadAccessApps(): List<AccessApp> {
    val pm = packageManager
    return pm.getInstalledPackages(PackageManager.GET_PERMISSIONS).mapNotNull { pkg ->
        val info = pkg.applicationInfo ?: return@mapNotNull null
        if (info.uid < 0 || info.uid == Process.myUid() || info.packageName == packageName) return@mapNotNull null
        val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(info.packageName)
        AccessApp(info, label, pkg.firstInstallTime, pkg.lastUpdateTime,
            AccessPackage(info.packageName, info.uid, info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                info.uid < Process.FIRST_APPLICATION_UID || pkg.requestedPermissions?.contains(INTERNET) == true))
    }
}

private data class AccessDiff(val mode: AccessMode, val before: Set<String>, val replacement: Set<String>)

@Composable
private fun AccessConfirmation(
    target: AccessMode, saved: Set<String>, replacement: Set<String>, dismiss: () -> Unit, apply: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val added = remember(replacement, saved) { (replacement - saved).sorted() }
    val removed = remember(replacement, saved) { (saved - replacement).sorted() }
    val motion = rememberDialogMotion(dismiss)
    KakushiAlertDialog(modifier = motion.modifier, onDismissRequest = { motion.close() },
        title = { Text(stringResource(if (target == AccessMode.ALLOW) R.string.access_allow else R.string.access_deny)) },
        text = {
            motion.BackPreview()
            LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text("+${added.size}   −${removed.size}", style = MaterialTheme.typography.titleMedium) }
                items(added) { Text("+ $it") }
                items(removed) { Text("− $it", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !motion.closing, onClick = {
            if (motion.closing) return@TextButton
            motion.close()
            if (added.isNotEmpty() && removed.isNotEmpty()) haptics.step()
            else haptics.toggle(added.isNotEmpty())
            apply()
        }) {
            Text(stringResource(android.R.string.ok))
        } },
        dismissButton = { TextButton(onClick = { motion.close() }) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun AccessPage(state: Dashboard, back: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val snapshot = NetworkEditor.observe()
    val settings = (snapshot as? NetworkSnapshot.Ready)?.settings
    var apps by remember { mutableStateOf<List<AccessApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var onlySelected by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableStateOf<AccessMode?>(null) }
    val target = tab ?: if (settings?.mode == AccessMode.DENY) AccessMode.DENY else AccessMode.ALLOW
    val saved = settings?.listFor(target).orEmpty()
    val editable = state.canEditSettings
    val canManage = editable && settings != null && apps != null && !failed
    var preview by remember(target, saved, apps, canManage) { mutableStateOf<Set<String>?>(null) }
    val icons = remember { LruCache<String, ImageBitmap>(64) }
    var reload by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(context, reload) {
        val job = scope.launch {
            failed = false
            try {
                apps = withContext(Dispatchers.IO) { context.loadAccessApps() }
            } catch (_: RuntimeException) {
                ensureActive()
                apps = null
                failed = true
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    val all = apps.orEmpty()
    val index = remember(all) { AccessIndex(all.map { it.rule }) }
    val selected = remember(index, saved) { index.expand(saved) }
    val ordered = remember(all, settings?.sort, settings?.reverse) {
        val order = when (settings?.sort) {
            AccessSort.PACKAGE -> compareBy<AccessApp> { it.name }
            AccessSort.INSTALLED -> compareBy<AccessApp> { it.installed }
            AccessSort.UPDATED -> compareBy<AccessApp> { it.updated }
            else -> compareBy<AccessApp> { it.sortLabel }
        }.thenBy { it.name }
        all.sortedWith(if (settings?.reverse == true) order.reversed() else order)
    }
    val filter = if (onlySelected) selected else null
    val visible = remember(ordered, settings?.showSystem, settings?.showOffline, search, filter) {
        val query = SearchTerms(search)
        ordered.filter {
            it.rule.visible(settings?.showSystem == true, settings?.showOffline == true) &&
                (filter == null || it.name in filter) &&
                (query.isEmpty || query.matches(it.label, it.name))
        }
    }
    fun update(change: (NetworkSettings) -> NetworkSettings) {
        if (state.canEditSettings) NetworkEditor.update(context, change)
    }
    fun edit(change: (Set<String>) -> Set<String>) {
        if (apps != null && !failed) update { it.editList(target, change) }
    }
    fun noMatch() = Toast.makeText(context, R.string.net_no_match, Toast.LENGTH_SHORT).show()
    // A fast write can invalidate preview before the exit animation finishes.
    var exiting by remember { mutableStateOf<AccessDiff?>(null) }
    (exiting ?: preview?.let { AccessDiff(target, saved, it) })?.let { diff ->
        AccessConfirmation(diff.mode, diff.before, diff.replacement, { exiting = null; preview = null }) {
            exiting = diff
            edit { current ->
                check(current == diff.before)
                diff.replacement
            }
        }
    }
    Page(stringResource(R.string.net_apps), back = back) {
        if (settings == null) {
            item {
                if (snapshot == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else AccessRetry(if (snapshot == NetworkSnapshot.Damaged) R.string.net_damaged else R.string.net_io_error) {
                    NetworkEditor.update(context)
                }
            }
            return@Page
        }
        val s = settings
        item {
            Choices(listOf(stringResource(R.string.access_allow), stringResource(R.string.access_deny)),
                if (target == AccessMode.ALLOW) 0 else 1) {
                tab = if (it == 0) AccessMode.ALLOW else AccessMode.DENY
            }
            Text(stringResource(R.string.access_active, stringResource(when (s.mode) {
                AccessMode.ALL -> R.string.net_all
                AccessMode.ALLOW -> R.string.access_allow
                AccessMode.DENY -> R.string.access_deny
            })), Modifier.padding(8.dp), style = MaterialTheme.typography.labelMedium)
            OutlinedTextField(search, { search = it.take(180) }, Modifier.fillMaxWidth(), singleLine = true,
                shape = MaterialTheme.shapes.extraLarge,
                placeholder = { Text(stringResource(R.string.net_search), maxLines = 1) },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = {
                    if (search.isNotEmpty()) Action(stringResource(R.string.net_clear), Icons.Rounded.Close) {
                        haptics.step()
                        search = ""
                    }
                })
            FlowRow(Modifier.fillMaxWidth()) {
                // A missing package index is not an empty selection: the
                // stored list may expand to multiple apps sharing each UID.
                if (apps != null) FilterChip(onlySelected, {
                    onlySelected = !onlySelected
                    haptics.toggle(onlySelected)
                }, leadingIcon = if (!onlySelected) null else {
                    { Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
                }, label = {
                    AnimatedContent(selected.size, label = "Selected apps") {
                        Text(stringResource(R.string.net_count, it))
                    }
                })
                Spacer(Modifier.weight(1f))
                AccessMenu(R.string.net_sort, sort = true, enabled = editable) { close ->
                    val labels = listOf(R.string.net_name, R.string.net_package, R.string.net_installed, R.string.net_updated)
                    AccessSort.entries.forEach { order ->
                        AccessItem(labels[order.ordinal], close, s.sort == order) {
                            update { it.copy(sort = order) }
                        }
                    }
                    HorizontalDivider()
                    AccessItem(R.string.net_reverse, close, s.reverse, toggleTo = !s.reverse) {
                        update { it.copy(reverse = !it.reverse) }
                    }
                    AccessItem(R.string.net_system, close, s.showSystem, toggleTo = !s.showSystem) {
                        update { it.copy(showSystem = !it.showSystem) }
                    }
                    AccessItem(R.string.access_offline, close, s.showOffline, toggleTo = !s.showOffline) {
                        update { it.copy(showOffline = !it.showOffline) }
                    }
                }
                if (canManage) AccessMenu(R.string.net_manage) { close ->
                    val shown = remember(visible) { visible.map { it.name } }
                    AccessItem(R.string.access_suggest, close, toggleTo = true) {
                        edit { index.addSuggestions(target, shown, it) }
                    }
                    HorizontalDivider()
                    AccessItem(R.string.net_choose_all, close, toggleTo = true) {
                        edit { index.batch(it, shown, AccessBatch.SELECT) }
                    }
                    AccessItem(R.string.net_choose_none, close, toggleTo = false) {
                        edit { index.batch(it, shown, AccessBatch.REMOVE) }
                    }
                    AccessItem(R.string.net_invert, close) {
                        edit { index.batch(it, shown, AccessBatch.INVERT) }
                    }
                    AccessItem(R.string.net_clear_all, close) {
                        if (saved.isNotEmpty()) preview = emptySet()
                    }
                    HorizontalDivider()
                    AccessItem(R.string.net_import, close) {
                        val matched = index.imported(context.clipboardPackages())
                        if (matched.isEmpty()) noMatch()
                        else if (matched != saved) preview = matched
                        else Toast.makeText(context, R.string.access_same, Toast.LENGTH_SHORT).show()
                    }
                    AccessItem(R.string.net_export, close) {
                        if (saved.isEmpty()) return@AccessItem noMatch()
                        val clip = ClipData.newPlainText("packages", saved.sorted().joinToString("\n"))
                        runCatching { context.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip) }
                            .onFailure { Toast.makeText(context, R.string.net_io_error, Toast.LENGTH_SHORT).show() }
                    }
                }
            }
            Column(Modifier.animateContentSize()) {
                when {
                    failed -> AccessRetry(R.string.access_read_failed) { reload++ }
                    apps == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    visible.isEmpty() -> SectionNote(stringResource(R.string.net_no_match))
                    target == AccessMode.ALLOW && s.mode == target && selected.isEmpty() ->
                        SectionNote(stringResource(R.string.net_empty_allow))
                }
            }
        }
        items(visible, key = { it.name }) { app ->
            AccessRow(app, app.name in selected, canManage, icons,
                Modifier.animateItem().padding(top = pageCardPadding())) {
                edit { index.batch(it, listOf(app.name), AccessBatch.INVERT) }
            }
        }
    }
}

@Composable
private fun AccessRetry(message: Int, retry: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Text(stringResource(message), Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error)
    SettingRow(Icons.Rounded.Refresh, stringResource(R.string.net_retry)) {
        haptics.step()
        retry()
    }
}

private fun Context.clipboardPackages(): CharSequence = runCatching {
    val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
    if (clip == null || clip.itemCount == 0) "" else clip.getItemAt(0).text ?: ""
}.getOrDefault("")

@Composable
private fun AccessRow(app: AccessApp, checked: Boolean, enabled: Boolean, icons: LruCache<String, ImageBitmap>,
                      modifier: Modifier, click: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val pm = LocalContext.current.packageManager
    val pixels = with(LocalDensity.current) { 36.dp.roundToPx() }
    val key = "${app.name}:${app.updated}:$pixels"
    val icon by produceState<ImageBitmap?>(icons.get(key), key) {
        if (value != null && icons.get(key) === value) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching { app.info.loadIcon(pm).toBitmap(pixels, pixels).asImageBitmap() }.getOrNull()
                ?.also { icons.put(key, it) }
        }
    }
    val colors = MaterialTheme.colorScheme
    val color by animateColorAsState(if (checked) colors.secondaryContainer else colors.surfaceContainer,
        tween(160), label = "App selection")
    Surface(modifier.fillMaxWidth(), color = color, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.roundedInput().toggleable(checked, enabled, Role.Checkbox) {
            haptics.toggle(it)
            click()
        }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(8.dp))) {
                icon?.let { Image(it, null, Modifier.fillMaxSize()) }
            }
            Column(Modifier.weight(1f)) {
                Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Checkbox(checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
private fun AccessMenu(label: Int, sort: Boolean = false, enabled: Boolean = true,
                       content: @Composable (() -> Unit) -> Unit) {
    var open by remember(enabled) { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    Box {
        Action(stringResource(label), if (sort) Icons.Rounded.Menu else Icons.Rounded.MoreVert, enabled) {
            haptics.step()
            open = true
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) { content { open = false } }
    }
}

@Composable
private fun AccessItem(label: Int, close: () -> Unit, checked: Boolean? = null,
                        toggleTo: Boolean? = null, click: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    DropdownMenuItem(modifier = Modifier.roundedInput().semantics {
        if (checked != null) {
            if (toggleTo == null) {
                role = Role.RadioButton
                selected = checked
            } else {
                role = Role.Checkbox
                toggleableState = ToggleableState(checked)
            }
        }
    }, text = { Text(stringResource(label)) },
        trailingIcon = { if (checked == true) Icon(Icons.Rounded.Check, null) }, onClick = {
            if (toggleTo == null) haptics.step() else haptics.toggle(toggleTo)
            close()
            click()
        })
}
