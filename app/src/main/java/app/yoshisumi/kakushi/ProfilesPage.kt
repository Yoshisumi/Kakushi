@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.yoshisumi.kakushi

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*

private enum class Panel { DETAILS, DELETE, UPDATE, RESTORE, FILES, REMOVE, SHARE, RESET_SELECTION }

private data class Target(
    val profile: ProfileInfo,
    val panel: Panel = Panel.DETAILS,
    val path: String = CONFIG,
    val resetKernel: Kernel? = null,
)

private data class Entry(val name: String, val folder: Boolean, val size: Long)

private fun date(time: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))
private fun Context.size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

@Composable
private fun ProfilesFrame(
    profiles: List<ProfileInfo>, operations: ProfileOperations, back: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val active = remember(profiles) { profiles.activeRow() }
    val query = operations.profileSearch
    val searchIndex = if (LocalNothing.current) 1 else 0
    var focusOnOpen by remember { mutableStateOf(false) }
    Page(stringResource(R.string.p_profiles), list = list, back = back, actions = {
        if (query != null || profiles.size > 1) {
            val search = HeaderAction(if (query == null) R.string.inspect_search else R.string.back,
                if (query == null) Icons.Rounded.Search else Icons.Rounded.Close, true) {
                haptics.step()
                focusOnOpen = query == null
                operations.profileSearch = if (query == null) "" else null
                list.requestScrollToItem(if (query == null) searchIndex else 0)
            }
            if (active == null) HeaderActions(search)
            else HeaderActions(search, HeaderAction(R.string.p_locate,
                ImageVector.vectorResource(R.drawable.node_locate), true) {
                haptics.step()
                val first = list.layoutInfo.totalItemsCount - profiles.size
                if (first >= 0) scope.launch { list.animateScrollToItem(first + active) }
            })
        }
    }) {
        if (query != null) item(key = "profile_search") {
            val focus = remember { FocusRequester() }
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                InspectSearch(query, Modifier.focusRequester(focus)) { operations.profileSearch = it }
            }
            LaunchedEffect(focusOnOpen) {
                if (focusOnOpen) {
                    focusOnOpen = false
                    focus.requestFocus()
                }
            }
        }
        content()
    }
}

@Composable
internal fun ProfilesPage(state: Dashboard, back: () -> Unit, add: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current as ComponentActivity
    val operations = remember(activity) { ViewModelProvider(activity)[ProfileOperations::class.java] }
    val forms = remember(activity) { ViewModelProvider(activity)[ProfileForms::class.java] }
    var exitingForm by remember { mutableStateOf<ProfileFormDraft?>(null) }
    val form = exitingForm ?: forms.draft
    val store = remember(context) { context.applicationContext.profileStore() }
    val version by ProfileStore.changes.collectAsStateWithLifecycle()
    val orderVersion by ProfileOrder.changes.collectAsStateWithLifecycle()
    var listing by remember { mutableStateOf(ProfileListing()) }
    val profiles = listing.rows
    val search = operations.profileSearch
    val shown = remember(profiles, search) { profiles.matchingProfiles(search) }
    var ordering by rememberSaveable { mutableStateOf(false) }
    var closingOrder by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<Target?>(null) }
    var folder by rememberSaveable { mutableStateOf("") }
    var browser by rememberSaveable { mutableStateOf<String?>(null) }
    var exitingBrowser by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf(emptyList<Entry>()) }
    val busy = operations.busy
    var error by remember { mutableStateOf<Int?>(null) }
    val result = operations.batchResult
    var exitingReport by remember { mutableStateOf<ProfileUpdateResult?>(null) }
    val subscriptions = remember(profiles) { profiles.filter { it.host != null && !it.composited && !it.encrypted } }
    val eligible = remember(subscriptions) { subscriptions.count { it.batchEligible } }
    val haptics = LocalHapticFeedback.current
    // Importing a new source is independent of saving a composition or
    // changing any existing profile, including files in its browser.
    val canImport = state.readyForImport && !busy
    val writable = state.readyForProfileWrite && !busy

    fun failed(e: Exception) {
        error = profileError(e)
    }

    LaunchedEffect(version, orderVersion, state.importing) {
        try {
            val updated = withContext(Dispatchers.IO) { store.displayOrder.load() }
            listing = updated
            if (updated.rows.size < 2) {
                ordering = false
                closingOrder = false
            }
            state.profile = updated.rows.firstOrNull { it.active }?.name
            withContext(Dispatchers.IO) { context.scheduleProfiles(updated.rows) }
        } catch (e: Exception) { failed(e) }
    }

    val browsing = profiles.firstOrNull { it.id == (exitingBrowser ?: browser) }
    val directory = folder
    LaunchedEffect(browsing, directory) {
        entries = emptyList()
        val profile = browsing ?: return@LaunchedEffect
        try {
            entries = withContext(Dispatchers.IO) {
                store.files(profile, directory).map { Entry(it.name, it.isDirectory, it.length()) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            browser = null
            failed(e)
        }
    }

    fun perform(block: suspend () -> Unit) {
        if (operations.busy) return
        if (!state.readyForProfileWrite) {
            error = R.string.p_disconnect
            return
        }
        // Submit while the choice is live. Rotation may cancel the exit animation.
        operations.submit(block)
    }

    fun change(block: suspend ProfileStore.() -> Unit) = perform {
        withContext(Dispatchers.IO) { store.block() }
    }

    fun batch(retry: ProfileUpdateResult? = null) = perform {
        operations.batchResult = null
        val completed = withContext(Dispatchers.IO) {
            val targets = retry?.retryTargets(store.list()) ?: subscriptions
            if (targets.isEmpty()) throw ProfileConflict()
            updateSubscriptions(targets) { store.update(it) }
        }
        operations.batchResult = completed
    }

    fun editor(target: Target) {
        operations.openEditor(store, target.profile, target.path)
    }

    var transfer by rememberSaveable(stateSaver = listSaver<ProfileTransfer?, String>(
        save = { it?.save().orEmpty() }, restore = ProfileTransfer::restore,
    )) { mutableStateOf(null) }
    fun picked(uri: Uri?, uploading: Boolean) {
        val target = transfer ?: return
        transfer = null
        if (uri == null) return
        if (operations.busy) error = R.string.p_failed
        else operations.transfer(context, state, target, uri, uploading)
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        picked(uri, uploading = false)
    }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picked(uri, uploading = true)
    }
    fun launchExport(request: ProfileTransfer) {
        if (transfer != null || operations.busy) return
        transfer = request
        try { export.launch(request.exportName) }
        catch (_: Exception) { transfer = null; error = R.string.no_file }
    }
    fun saveAs(target: Target) = launchExport(ProfileTransfer(target.profile, target.path, upload = false))

    val expirations = remember(shown) {
        shown.mapNotNull { it.subscriptionUsage?.expires?.takeIf { time -> time > 0 } }.distinct()
    }
    var subscriptionNow by remember(expirations) { mutableLongStateOf(System.currentTimeMillis()) }
    if (expirations.isNotEmpty()) InspectWhileVisible(expirations) {
        while (true) {
            val now = System.currentTimeMillis()
            subscriptionNow = now
            val next = expirations.minOfOrNull {
                subscriptionExpiry(it, now)?.refreshAfterMs ?: Long.MAX_VALUE
            }
            if (next == null || next == Long.MAX_VALUE) break
            delay(next)
        }
    }
    ProfilesFrame(shown, operations, back) {
        // Batch updates and manual sorting always operate on the full list.
        if (search == null) item {
            GroupedRows {
                SettingRow(Icons.Rounded.Add, stringResource(R.string.import_profile),
                    enabled = canImport, last = profiles.isEmpty(), onClick = add)
                if (profiles.isNotEmpty()) SettingRow(Icons.Rounded.AddCircle, stringResource(R.string.compose_profile),
                    first = false, enabled = canImport) {
                    context.startActivity(Intent(context, ComposeProfileActivity::class.java))
                }
            }
            if (state.importing || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (search == null && subscriptions.size > 1) item {
            PageCardGap()
            val summary = result?.takeIf { it.failures.isEmpty() }?.let {
                updateSummary(it)
            } ?: stringResource(R.string.p_batch_scope, eligible, subscriptions.size - eligible)
            SettingRow(Icons.Rounded.Refresh, stringResource(R.string.p_all), summary, enabled = writable && eligible > 0) {
                haptics.step()
                batch()
            }
        }
        if (search != null && busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (search != null && shown.isEmpty()) item { SectionNote(stringResource(R.string.inspect_empty)) }
        if (search == null && profiles.isNotEmpty()) item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Section(stringResource(R.string.profile)) }
                if (profiles.size > 1 && !busy) {
                    Action(stringResource(R.string.p_order), ImageVector.vectorResource(R.drawable.profile_order)) {
                        haptics.step()
                        ordering = true
                    }
                }
            }
        }
        itemsIndexed(shown, key = { _, p -> p.id }, contentType = { _, _ -> "profile" }) { index, p ->
            Box(Modifier.animateItem()) {
                ProfileRow(p, index == 0, index == shown.lastIndex, !busy, subscriptionNow) { dialog = Target(p) }
            }
        }
    }

    if ((ordering || closingOrder) && profiles.size > 1) {
        val orderState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        fun leaveOrder() {
            // Keep drawing the old rows, but never restore a closed draft or its stamp.
            orderState.removeState("order")
            ordering = false
            closingOrder = true
        }
        orderState.SaveableStateProvider("order") {
            ProfileOrderDialog(listing, dismiss = { closingOrder = false }, beforeCancel = ::leaveOrder) { stamp, ids ->
                leaveOrder()
                operations.saveOrder(store.displayOrder, stamp, ids)
            }
        }
    }

    // A fast retry can return identical failures before this window finishes closing.
    var reportWindow by remember { mutableIntStateOf(0) }
    val report = exitingReport ?: result
    if (report != null && report.failures.isNotEmpty()) key(reportWindow) {
        val canRetry = remember(report, profiles) { report.retryTargets(profiles).isNotEmpty() }
        ProfileDialog(stringResource(R.string.p_all), { exitingReport = null; reportWindow++ }, R.string.p_batch_retry,
            writable && canRetry, beforeExit = { retry ->
                exitingReport = report
                if (retry) { haptics.step(); batch(report) } else operations.batchResult = null
                true
            }) {
            Text(updateSummary(report))
            report.failures.forEach { failure ->
                val reason = when (failure.issue) {
                    UpdateIssue.CHANGED -> R.string.p_batch_changed
                    UpdateIssue.TIMEOUT -> R.string.p_batch_timeout
                    UpdateIssue.IO -> R.string.p_batch_io
                    UpdateIssue.INVALID -> R.string.p_batch_invalid
                    UpdateIssue.OTHER -> R.string.p_batch_other
                }
                Text("${failure.name} · ${stringResource(reason)}", Modifier.padding(top = 12.dp))
            }
        }
    }

    // Keep an existing browser underneath its form. After rotation, don't mount
    // a late-arriving browser window over a retained form or YAML editor.
    var browserMounted by remember(browsing?.id) { mutableStateOf(false) }
    if (browsing != null && operations.editor == null && (form == null || browserMounted)) {
        DisposableEffect(browsing.id) {
            browserMounted = true
            onDispose { browserMounted = false }
        }
        ProfileDialog(if (folder.isBlank()) browsing.name else folder,
            dismiss = { exitingBrowser = null }, showCancel = false, beforeExit = {
                // Clear the restorable ID before the Activity can save its state.
                exitingBrowser = browsing.id
                if (browser == browsing.id) browser = null
                true
            }) { motion ->
            if (folder.isNotEmpty()) Option(Icons.Rounded.Home, R.string.back) {
                if (!motion.closing) folder = folder.substringBeforeLast('/', "")
            }
            Option(Icons.Rounded.Add, R.string.p_import_file, writable) {
                if (motion.closing || transfer != null || operations.busy) return@Option
                transfer = ProfileTransfer(browsing, folder, upload = true)
                try { upload.launch(arrayOf("*/*")) }
                catch (_: Exception) { transfer = null; error = R.string.no_file }
            }
            Option(Icons.Rounded.AddCircle, R.string.p_mkdir, writable) {
                if (!motion.closing) forms.open(ProfileFormKind.MKDIR, browsing, folder)
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            entries.forEach { entry ->
                val path = join(folder, entry.name)
                val target = Target(browsing, Panel.FILES, path)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.name + if (entry.folder) "/" else "\n${context.size(entry.size)}",
                        Modifier.weight(1f).roundedInput().clickable(!busy && !motion.closing) {
                            if (entry.folder) folder = path else dialog = target
                        }.padding(vertical = 12.dp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (entry.folder) IconButton({ if (!motion.closing) dialog = target }, enabled = !busy) {
                        Icon(Icons.Rounded.MoreVert, stringResource(R.string.p_properties))
                    }
                }
            }
        }
    }

    dialog?.let { target ->
        val p = target.profile
        val leaf = target.path.substringAfterLast('/')
        key(target.panel, p.id, target.path) {
            val dismiss = { dialog = null }
            fun DialogMotion.next(panel: Panel) = close { dialog = target.copy(panel = panel) }
            fun DialogMotion.commit(block: suspend ProfileStore.() -> Unit) {
                if (closing) return
                close()
                change(block)
            }
            fun DialogMotion.openForm(kind: ProfileFormKind, path: String = "") {
                if (closing) return
                // Keep the draft across rotation even during the menu's exit.
                forms.open(kind, p, path)
                close()
            }
            when (target.panel) {
                Panel.SHARE -> ShareProfileDialog(p, dismiss)
                Panel.DETAILS -> ProfileDialog(p.name, dismiss) { motion ->
                    ProfileSummary(p)
                    if (p.encrypted) Text(stringResource(R.string.concord_encrypted), color = MaterialTheme.colorScheme.error)
                    if (!p.active && !p.encrypted) Option(Icons.Rounded.Check, R.string.p_select, writable) {
                        motion.commit { select(p) }
                    }
                    Option(Icons.Rounded.Settings, R.string.p_properties, writable) {
                        motion.openForm(ProfileFormKind.PROPERTIES)
                    }
                    if (p.composited) Option(Icons.Rounded.Create, R.string.p_composite_edit, writable) {
                        motion.close {
                            context.startActivity(Intent(context, ComposeProfileActivity::class.java)
                                .putExtra("profile", p.id))
                        }
                    }
                    if (p.host != null && !p.encrypted) Option(Icons.Rounded.Refresh, R.string.p_update, writable) {
                        if (p.edited) motion.next(Panel.UPDATE)
                        else motion.commit { update(p) }
                    }
                    if (!p.encrypted) Option(Icons.Rounded.Build, R.string.profile_effects) {
                        motion.close {
                            context.startActivity(Intent(context, ProfileEffectsActivity::class.java)
                                .putExtra("profile", p.id))
                        }
                    }
                    if (p.host != null) Option(Icons.Rounded.Share, R.string.share_subscription) {
                        motion.next(Panel.SHARE)
                    }
                    if (!p.encrypted) Option(Icons.Rounded.Edit, R.string.p_yaml, enabled = p.bytes <= EDIT_LIMIT) {
                        motion.close { editor(target) }
                    }
                    val history by key(p, version) {
                        produceState(ProfileHistory.NONE) {
                            try {
                                value = withContext(Dispatchers.IO) { store.history(p) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                ensureActive()
                                failed(e)
                            }
                        }
                    }
                    if (history == ProfileHistory.RESTORE) Option(Icons.Rounded.Refresh, R.string.p_restore, writable) {
                        motion.next(Panel.RESTORE)
                    }
                    Option(Icons.AutoMirrored.Rounded.List, R.string.p_files) {
                        motion.close { folder = ""; browser = p.id }
                    }
                    Option(Icons.Rounded.Share, R.string.p_export) { motion.close { saveAs(target) } }
                    if (history == ProfileHistory.EXPORT) Option(Icons.Rounded.Share, R.string.p_export_previous) {
                        motion.close { launchExport(ProfileTransfer.previous(p)) }
                    }
                    Option(Icons.Rounded.AddCircle, R.string.p_copy, writable) {
                        motion.openForm(ProfileFormKind.DUPLICATE)
                    }
                    if (!p.encrypted) {
                        val kernel = rememberSelectedKernel()
                        Option(Icons.Rounded.Refresh, R.string.p_reset_selection, writable && kernel != null) {
                            if (kernel != null) motion.close {
                                dialog = target.copy(panel = Panel.RESET_SELECTION, resetKernel = kernel)
                            }
                        }
                    }
                    Option(Icons.Rounded.Delete, R.string.p_delete, writable) {
                        motion.next(Panel.DELETE)
                    }
                }
                Panel.FILES -> ProfileDialog(leaf, dismiss) { motion ->
                    val entry = entries.find { it.name == leaf }
                    if (entry != null && !entry.folder) {
                        if (p.encrypted && target.path == CONFIG) {
                            Text(stringResource(R.string.concord_encrypted), color = MaterialTheme.colorScheme.error)
                        } else Option(Icons.Rounded.Edit, R.string.p_view, entry.size <= EDIT_LIMIT) {
                            motion.close { editor(target) }
                        }
                        Option(Icons.Rounded.Share, R.string.p_export) { motion.close { saveAs(target) } }
                    }
                    if (target.path != CONFIG) {
                        Option(Icons.Rounded.Create, R.string.p_rename, writable) {
                            motion.openForm(ProfileFormKind.RENAME, target.path)
                        }
                        Option(Icons.Rounded.Delete, R.string.p_delete, writable) {
                            motion.next(Panel.REMOVE)
                        }
                    }
                }
                Panel.RESET_SELECTION -> ProfileDialog("${p.name} · ${checkNotNull(target.resetKernel).displayName}",
                    dismiss, R.string.p_reset_selection, writable,
                    beforeExit = { confirmed ->
                        if (confirmed) {
                            val base = context.applicationContext.noBackupFilesDir
                            change {
                                exclusive {
                                    if (list().none { it.id == p.id && it.revision == p.revision }) throw ProfileConflict()
                                    val kernel = selectedKernel()
                                    if (kernel != target.resetKernel) throw ProfileConflict()
                                    CoreSelections(base, resolve(p, ""), kernel = kernel).reset()
                                }
                            }
                        }
                        true
                    }) { Text(stringResource(R.string.p_reset_hint)) }
                Panel.UPDATE, Panel.RESTORE, Panel.DELETE, Panel.REMOVE -> {
                    val updating = target.panel == Panel.UPDATE
                    val restoring = target.panel == Panel.RESTORE
                    ProfileDialog(if (target.panel == Panel.REMOVE) leaf else p.name, dismiss,
                        when { restoring -> R.string.p_restore; updating -> R.string.p_update; else -> R.string.p_delete },
                        writable, beforeExit = { confirmed ->
                            if (confirmed) change {
                                when (target.panel) {
                                    Panel.UPDATE -> update(p)
                                    Panel.RESTORE -> restore(p)
                                    Panel.REMOVE -> manage(p, target.path)
                                    Panel.DELETE -> delete(p)
                                    else -> error("Unexpected profile action")
                                }
                            }
                            true
                        }) {
                        Text(stringResource(when {
                            restoring -> R.string.p_restore
                            updating -> R.string.p_replace
                            else -> R.string.p_confirm
                        }))
                        if (restoring && p.host != null) Text(stringResource(R.string.p_pause))
                    }
                }
            }
        }
    }
    if (form != null && dialog == null && operations.editor == null) key(form) {
        ProfileForm(form, writable, dismiss = { exitingForm = null }) { save ->
            val accepted = if (save) {
                !operations.busy && operations.editor == null && state.readyForProfileWrite &&
                    forms.save(form, operations, store)
            } else forms.dismiss(form)
            if (accepted) exitingForm = form
            accepted
        }
    }
    operations.editor?.let { draft ->
        key(draft) {
            ProfileTextEditor(draft, writable, busy, dismiss = { operations.dismissEditor(draft) }) { confirmDetach ->
                operations.saveEditor(store, state, draft, confirmDetach)
            }
        }
    }
    val retainedError = operations.error
    (retainedError ?: error)?.let { message ->
        ProfileDialog(stringResource(R.string.profile), {
            if (retainedError != null) operations.error = null else error = null
        }) { Text(stringResource(message)) }
    }
}

@Composable
private fun updateSummary(result: ProfileUpdateResult): String {
    val count = stringResource(R.string.p_batch_count, result.succeeded, result.failures.size)
    return if (result.skippedEdits == 0) count else
        "$count · ${stringResource(R.string.p_batch_skipped, result.skippedEdits)}"
}

@Composable
private fun ProfileRow(p: ProfileInfo, first: Boolean, last: Boolean, enabled: Boolean, now: Long, open: () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val resources = LocalResources.current
    val summary = remember(p, resources, configuration) {
        listOfNotNull(
            if (p.active) resources.getString(R.string.p_selected) else null,
            p.host ?: resources.getString(if (p.composited) R.string.compose_profile else R.string.p_local),
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, configuration.locales[0])
                .format(Date(p.updated)),
        ).joinToString(" · ")
    }
    val usage = p.subscriptionUsage
    val icon = if (p.active) Icons.Rounded.CheckCircle else Icons.AutoMirrored.Rounded.List
    if (usage == null) {
        SettingRow(icon, p.name, summary, first, last, enabled, onClick = open)
        return
    }
    val quota = remember(usage, context, resources, configuration) {
        val used = usage.usedBytes
        when {
            usage.total > 0 -> resources.getString(R.string.p_batch_quota, context.size(used), context.size(usage.total))
            used > 0 -> resources.getString(R.string.p_batch_used, context.size(used))
            else -> null
        }
    }
    // SettingRow caps non-switch summaries at two lines. Let both fields wrap here.
    val nothing = LocalNothing.current
    val colors = MaterialTheme.colorScheme
    Row(Modifier.groupedRowSurface(first, last)
        .clickable(enabled = enabled, role = Role.Button, onClick = open)
        .groupedRowPadding(nothing), horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (nothing) colors.onSurface else colors.primary)
        Column(Modifier.weight(1f)) {
            Text(p.name, style = MaterialTheme.typography.bodyLarge, fontSize = if (nothing) 17.sp else 16.sp)
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            if (quota != null) {
                Text(if (usage.overQuota) "$quota · ${stringResource(R.string.subscription_over_quota)}" else quota,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (usage.overQuota) colors.error else colors.onSurfaceVariant)
                usage.usedFraction?.let { fraction ->
                    // The preceding text already gives the accessible reading for this button.
                    Box(Modifier.fillMaxWidth().padding(vertical = 5.dp).height(4.dp)
                        .clip(RoundedCornerShape(50)).background(colors.outlineVariant)) {
                        if (fraction > 0f) Spacer(Modifier.fillMaxHeight().fillMaxWidth(fraction)
                            .background(when {
                                usage.overQuota -> colors.error
                                nothing -> colors.onSurface
                                else -> colors.primary
                            }, RoundedCornerShape(50)))
                    }
                }
            }
            subscriptionExpiry(usage.expires, now)?.let { expiry ->
                val status = when {
                    expiry.expired -> stringResource(R.string.subscription_expired)
                    expiry.days == 0L -> stringResource(R.string.subscription_under_day)
                    else -> pluralStringResource(R.plurals.subscription_days, expiry.quantity, expiry.days)
                }
                val deadline = remember(usage.expires, configuration, now) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, configuration.locales[0])
                        .format(Date(usage.expires))
                }
                Text(stringResource(R.string.subscription_deadline, status, deadline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (expiry.expired) colors.error else colors.onSurfaceVariant)
            }
        }
        if (enabled) Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = colors.onSurfaceVariant)
    }
}

@Composable
private fun ProfileSummary(p: ProfileInfo) {
    val context = LocalContext.current
    val details = buildList {
        add(p.host ?: stringResource(R.string.p_local))
        add("${date(p.updated)} · ${context.size(p.bytes)}")
        if (p.minutes > 0 && !p.encrypted) add(stringResource(R.string.p_interval, p.minutes))
        if (p.edited) add(stringResource(R.string.p_paused))
        p.subscriptionUsage?.let { u ->
            if (u.usedBytes > 0 || u.total > 0) add("↑ ${context.size(u.upload)}  ↓ ${context.size(u.download)}" +
                if (u.total > 0) " / ${context.size(u.total)}" else "")
            if (u.expires > 0) add(stringResource(R.string.p_expiry, date(u.expires)))
        }
    }
    Text(details.joinToString("\n"))
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
}

@Composable
private fun Option(icon: ImageVector, title: Int, enabled: Boolean = true, click: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    TextButton({ haptics.step(); click() }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Icon(icon, null)
        Text(stringResource(title), Modifier.weight(1f).padding(start = 12.dp))
    }
}

@Composable
internal fun ProfileDialog(
    title: String, dismiss: () -> Unit, action: Int = android.R.string.ok, enabled: Boolean = true,
    confirm: (() -> Unit)? = null, beforeExit: ((Boolean) -> Boolean)? = null,
    showCancel: Boolean = confirm != null || beforeExit != null,
    content: @Composable ColumnScope.(DialogMotion) -> Unit,
) {
    val motion = rememberDraftMotion(dismiss)
    fun cancel() = !motion.closing && beforeExit?.invoke(false) != false
    FormDialog(
        modifier = motion.modifier,
        onDismissRequest = { if (cancel()) motion.close() },
        title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            motion.BackPreview { cancel() }
            Column { content(motion) }
        },
        dismissButton = {
            if (showCancel) TextButton({ if (cancel()) motion.close() }) {
                Text(stringResource(android.R.string.cancel))
            }
        },
        confirmButton = {
            TextButton({
                if (!motion.closing && beforeExit?.invoke(true) != false) motion.close { confirm?.invoke() }
            }, enabled = enabled && !motion.closing) {
                Text(stringResource(action))
            }
        },
    )
}

@Composable
private fun ProfileForm(
    draft: ProfileFormDraft, writable: Boolean, dismiss: () -> Unit, beforeExit: (Boolean) -> Boolean,
) {
    val title = when (draft.kind) {
        ProfileFormKind.MKDIR -> R.string.p_mkdir
        ProfileFormKind.RENAME -> R.string.p_rename
        ProfileFormKind.DUPLICATE -> R.string.p_copy
        ProfileFormKind.PROPERTIES -> R.string.p_properties
    }
    ProfileDialog(stringResource(title), dismiss, R.string.p_save, writable && draft.valid,
        beforeExit = beforeExit) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            OutlinedTextField(draft.name, { if (it.length <= 100) draft.name = it }, singleLine = true,
                label = { Text(stringResource(R.string.p_name)) })
            if (draft.subscription) {
                OutlinedTextField(draft.interval, { if (it.length <= 6 && it.all(Char::isDigit)) draft.interval = it },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.p_minutes)) },
                    supportingText = { Text(stringResource(R.string.p_minimum)) })
                OutlinedSecureTextField(state = draft.source, textObfuscationMode = TextObfuscationMode.Hidden,
                    label = { Text(stringResource(R.string.p_new_url)) })
                if (draft.profile.edited && (draft.source.text.isNotBlank() || draft.interval.toIntOrNull() != 0))
                    Text(stringResource(R.string.p_replace))
            }
        }
    }
}

