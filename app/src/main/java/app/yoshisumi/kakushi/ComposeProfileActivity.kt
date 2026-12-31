@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.yoshisumi.kakushi

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class ComposeProfileActivity : ImportActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("profile")?.takeIf { it.isNotEmpty() }
        val editor = ViewModelProvider(this)[ComposeProfileEditor::class.java]
        setContent {
            KakushiTheme {
                var adding by rememberSaveable { mutableStateOf(false) }
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) { Editor(id, editor) { adding = true } }
                if (adding) ImportDialog({ adding = false }, ::pickFile, ::loadLink)
                ServiceError(state)
            }
        }
    }

    @Composable
    private fun Editor(id: String?, editor: ComposeProfileEditor, addSource: () -> Unit) {
        val haptics = LocalHapticFeedback.current
        val original = editor.original
        var loadError by remember { mutableStateOf<Int?>(null) }
        var reload by remember { mutableIntStateOf(0) }
        val name = editor.name
        val plan = editor.plan
        var sources by remember { mutableStateOf<List<ProfileInfo>?>(null) }
        var nodes by remember { mutableStateOf(emptyList<String>()) }
        var nodeSet by remember { mutableStateOf(emptySet<String>()) }
        val busy = editor.busy
        val writable = state.readyForProfileWrite
        val version by ProfileStore.changes.collectAsState()

        LaunchedEffect(id) {
            if (id == null || original != null) return@LaunchedEffect
            try {
                val (profile, saved) = withContext(compositeIO) {
                    val store = profileStore()
                    val current = store.list().singleOrNull { it.id == id && it.composited && it.host == null }
                        ?: throw ProfileConflict()
                    current to ComposeProfilePlan.decode(requireNotNull(store.composite(current)))
                }
                require(id !in saved.sources)
                editor.loaded(profile, saved)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ProfileConflict) {
                loadError = R.string.p_changed
            } catch (_: Exception) {
                loadError = R.string.cp_invalid_plan
            }
        }

        if (id != null && original == null) {
            Page(stringResource(R.string.compose_profile), back = ::finish) {
                item {
                    val message = loadError
                    if (message == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                }
            }
            return
        }

        var previewError by remember { mutableStateOf<Int?>(null) }
        val ids = plan.sources
        var loading by remember(version, ids, reload) { mutableStateOf(true) }
        LaunchedEffect(version, ids, reload) {
            loading = true
            previewError = null
            nodes = emptyList()
            nodeSet = emptySet()
            try {
                val available = withContext(compositeIO) {
                    profileStore().list().filterNot { it.composited || it.encrypted }
                }
                sources = available
                if (ids.any { source -> available.none { it.id == source } }) {
                    previewError = R.string.cp_missing_source
                } else if (ids.isNotEmpty()) {
                    val (preview, availableNodes) = withContext(compositeIO) {
                        val list = composeNodes(ids, original)
                        list to list.toSet()
                    }
                    nodes = preview
                    nodeSet = availableNodes
                    editor.group?.refresh(availableNodes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                previewError = R.string.library_failed
            } catch (_: ProfileConflict) {
                previewError = R.string.p_changed
            } catch (_: Exception) {
                previewError = R.string.cp_error
            } finally {
                loading = false
            }
        }

        fun back() {
            if (editor.requestBack()) finish()
        }
        BackHandler(enabled = busy || editor.dirty, onBack = ::back)
        if (editor.saved) LaunchedEffect(editor) {
            editor.activeName?.let { state.profile = it }
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            finish()
        }

        fun choose(ids: List<String>) {
            if (editor.busy || loading || editor.plan !== plan) return
            loading = true
            nodes = emptyList()
            editor.plan = plan.withSources(ids)
        }

        val available = sources.orEmpty()
        val absent = ids.filter { source -> available.none { it.id == source } }
        val ready = !loading && nodes.isNotEmpty() && absent.isEmpty()
        val incomplete = remember(plan.groups, nodeSet) {
            plan.groups.filter { !it.all && (it.detached.isNotEmpty() || it.nodes.isEmpty() || !nodeSet.containsAll(it.nodes)) }
                .map { it.name }.toSet()
        }
        val validName = validCompositeName(name.trim())
        Page(stringResource(R.string.compose_profile), back = ::back) {
            item {
                OutlinedTextField(name, { if (it.length <= 100) editor.name = it }, Modifier.fillMaxWidth(),
                    enabled = !busy, singleLine = true, label = { Text(stringResource(R.string.p_name)) },
                    isError = name.isNotEmpty() && !validName)
                if (name.isNotEmpty() && !validName) Invalid(R.string.cp_invalid_name)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Section(stringResource(R.string.cp_sources)) }
                    Action(stringResource(R.string.import_profile), Icons.Rounded.Add, !busy && state.readyForImport, addSource)
                }
                Text(stringResource(R.string.cp_hint), Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall)
                if (loading || busy || state.importing) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (sources != null && available.isEmpty()) Text(stringResource(R.string.cp_empty))
                previewError?.let { Invalid(it) }
            }
            if (!loading) itemsIndexed(absent, key = { _, source -> source }) { i, source ->
                Box(Modifier.animateItem()) {
                    SettingRow(Icons.Rounded.Delete, "[${ids.indexOf(source) + 1}] ${stringResource(R.string.cp_missing_source)}",
                        first = i == 0, last = i == absent.lastIndex && available.isEmpty(), checked = true, enabled = !busy) {
                        choose(ids - source)
                    }
                }
            }
            itemsIndexed(available, key = { _, p -> p.id }) { i, profile ->
                val slot = plan.sources.indexOf(profile.id)
                Box(Modifier.animateItem()) {
                    SettingRow(Icons.Rounded.Settings, if (slot < 0) profile.name else "[${slot + 1}] ${profile.name}",
                        profile.host ?: stringResource(R.string.p_local),
                        first = i == 0 && (loading || absent.isEmpty()), last = i == available.lastIndex,
                        checked = slot >= 0, enabled = !loading && !busy && (slot >= 0 || ids.size < 16)) {
                        choose(if (slot >= 0) ids - profile.id else ids + profile.id)
                    }
                }
            }
            if (ids.isNotEmpty() || previewError != null) item {
                TextButton({ haptics.step(); reload++ }, enabled = !busy && !loading) {
                    Icon(Icons.Rounded.Refresh, null)
                    Text(stringResource(R.string.cp_refresh))
                }
            }
            item { Section(stringResource(R.string.groups)) }
            itemsIndexed(plan.groups, key = { _, item -> "group:${item.name}" }) { i, item ->
                Box(Modifier.animateItem()) {
                    SettingRow(Icons.Rounded.Edit, item.name,
                        when {
                            item.all -> stringResource(R.string.cp_all, nodes.size)
                            ready && item.name in incomplete -> stringResource(R.string.cp_missing_pin)
                            else -> stringResource(R.string.cp_pinned, item.nodes.size + item.detached.size)
                        },
                        first = i == 0, last = false, enabled = ready && !busy, animateSummary = true) {
                        haptics.step()
                        editor.group = ComposeGroupDraft(i, item, nodeSet)
                    }
                }
            }
            item {
                SettingRow(Icons.Rounded.Add, stringResource(R.string.cp_add_group), first = plan.groups.isEmpty(),
                    enabled = ready && !busy && plan.groups.size < 32) {
                    haptics.step()
                    editor.group = ComposeGroupDraft(plan.groups.size, null, nodeSet)
                }
                Section(stringResource(R.string.cp_rules))
            }
            itemsIndexed(plan.rules) { i, item ->
                // Rules may be identical. Keep their values out of saveable
                // item keys and transition the changed positions in place.
                Box(Modifier.animateItem().contentEntrance(item)) {
                    SettingRow(Icons.Rounded.Edit, item.value, "${item.type} → ${item.target}",
                        first = i == 0, last = false, enabled = !busy, animateSummary = true) {
                        haptics.step()
                        editor.rule = ComposeRuleDraft(i, plan)
                    }
                }
            }
            item {
                SettingRow(Icons.Rounded.Add, stringResource(R.string.cp_add_rule), first = plan.rules.isEmpty(),
                    enabled = !busy && plan.rules.size < 256) {
                    haptics.step()
                    editor.rule = ComposeRuleDraft(plan.rules.size, plan)
                }
                Section(stringResource(R.string.cp_match))
                Options(plan.targets, plan.target, !busy) { editor.plan = plan.copy(target = it) }
                if (!writable) Text(stringResource(R.string.p_disconnect))
                if (ready && incomplete.isNotEmpty()) Invalid(R.string.cp_missing_pin)
                Button({ editor.save(applicationContext) }, Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    enabled = writable && ready && incomplete.isEmpty() && !busy && validName) {
                    Text(stringResource(if (id == null) R.string.cp_save else R.string.p_save))
                }
            }
        }
        editor.error?.let { message ->
            LaunchedEffect(message) { haptics.performHapticFeedback(HapticFeedbackType.Reject) }
            ComposePrompt(R.string.compose_profile, { editor.error = null }, true, {}, closed = { editor.error = null }) {
                Text(stringResource(message), Modifier.verticalScroll(rememberScrollState()))
            }
        }
        val preview = nodes
        val revision = version
        val request = reload
        CompositePickers(editor, preview, nodeSet, ready, {
            !loading && nodes === preview && ProfileStore.changes.value == revision && reload == request
        }, ::finish)
    }
}

// Only the outgoing window needs the old plan (including deleted positions).
private data class PickerFrame(
    val plan: ComposeProfilePlan, val group: ComposeGroupDraft?, val rule: ComposeRuleDraft?, val confirming: Boolean,
)

@Composable
private fun CompositePickers(
    editor: ComposeProfileEditor, nodes: List<String>, nodeSet: Set<String>, ready: Boolean,
    current: () -> Boolean, finish: () -> Unit,
) {
    var exiting by remember { mutableStateOf<PickerFrame?>(null) }
    val frame = exiting ?: PickerFrame(editor.plan, editor.group, editor.rule, editor.confirming)
    val plan = frame.plan
    if (frame.confirming) {
        ComposePrompt(R.string.back, { editor.confirming = false }, true, {
            exiting = frame
            editor.confirming = false
            when {
                frame.group != null -> editor.group = null
                frame.rule != null -> editor.rule = null
                else -> finish()
            }
        }, closed = { exiting = null }) {
            Text(stringResource(R.string.discard_changes), Modifier.verticalScroll(rememberScrollState()))
        }
        return
    }
    frame.group?.let { draft ->
        var attempt by remember(draft) { mutableIntStateOf(0) }
        key(attempt) {
            GroupPicker(plan, draft, nodes, nodeSet, ready, isCurrent = {
                editor.group === draft && editor.plan === plan && current()
            }, dismiss = {
                if (draft.changed()) editor.confirming = true else editor.group = null
            }, reopen = { attempt++ }, closed = { exiting = null }) {
                exiting = frame
                editor.plan = plan.group(draft.index, it)
                editor.group = null
            }
        }
    }
    frame.rule?.let { draft -> key(plan) {
        RulePicker(plan, draft, {
            if (draft.changed()) editor.confirming = true else editor.rule = null
        }, closed = { exiting = null }) { delete ->
            if (editor.rule !== draft || editor.plan !== plan) return@RulePicker
            exiting = frame
            editor.plan = draft.applyTo(plan, delete)
            editor.rule = null
        }
    } }
}

@Composable
private fun Invalid(message: Int) {
    Text(stringResource(message), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Options(values: List<String>, current: String, enabled: Boolean = true, select: (String) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (value in values) FilterChip(current == value, { haptics.step(); select(value) }, label = { Text(value) }, enabled = enabled)
    }
}

@Composable
private fun ComposePrompt(
    title: Int, dismiss: () -> Unit, valid: Boolean, save: () -> Unit,
    delete: (() -> Unit)? = null, closed: () -> Unit = {}, content: @Composable () -> Unit,
) {
    var committed by remember { mutableStateOf(false) }
    val motion = rememberDraftMotion { if (committed) closed() else dismiss() }
    val haptics = LocalHapticFeedback.current
    fun commit(action: () -> Unit) {
        if (motion.closing) return
        haptics.step()
        committed = true
        motion.close()
        action()
    }
    KakushiAlertDialog(
        modifier = motion.modifier,
        onDismissRequest = { motion.close() },
        title = { Text(stringResource(title)) },
        text = { motion.BackPreview(); content() },
        confirmButton = {
            TextButton({ commit(save) }, enabled = valid && !motion.closing) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            Row {
                if (delete != null) IconButton({ commit(delete) }) {
                    Icon(Icons.Rounded.Delete, stringResource(R.string.p_delete))
                }
                TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
            }
        },
    )
}

@Composable
private fun GroupPicker(
    plan: ComposeProfilePlan, draft: ComposeGroupDraft, nodes: List<String>, available: Set<String>, ready: Boolean,
    isCurrent: () -> Boolean, dismiss: () -> Unit, reopen: () -> Unit, closed: () -> Unit = {},
    apply: (ComposeProfileGroup?) -> Unit,
) {
    val old = plan.groups.getOrNull(draft.index)
    val haptics = LocalHapticFeedback.current
    val name = draft.name
    val all = draft.all
    val detached = draft.detached
    val search = draft.search
    // A new query gets its own empty state immediately, before the debounce starts.
    val result = remember(draft, nodes, ready, search, all) {
        mutableStateOf<List<String>?>(if (ready && !all && search.isBlank()) nodes else null)
    }
    if (ready && !all && search.isNotBlank()) LaunchedEffect(result) {
        result.value = filterComposeNodes(nodes, search)
    }
    val filtered = result.value
    val latest by rememberUpdatedState(result)
    fun canEdit() = ready && result === latest && draft.search == search && draft.all == all && isCurrent()
    val removable = old != null && plan.groups.size > 1 && plan.target != old.name && plan.rules.none { it.target == old.name }
    val missing = draft.missing
    val validName = validComposeGroup(name.trim()) && plan.groups.none { it != old && it.name == name.trim() }
    val candidate = if (ready && validName) draft.candidate else null
    var checkedGroup by remember(candidate, plan, available) { mutableStateOf<ComposeProfileGroup?>(null) }
    var checkError by remember(candidate, plan, available) { mutableStateOf<Int?>(null) }
    if (candidate != null) LaunchedEffect(candidate, plan, available) {
        delay(100) // Coalesce consecutive taps and name edits before encoding.
        try {
            checkedGroup = candidate.checkedGroup(plan, available)
            if (checkedGroup == null) checkError = R.string.cp_size
        } catch (_: IllegalArgumentException) {
            checkError = R.string.cp_error
        }
    }
    val confirmed = checkedGroup?.takeIf { all || filtered != null }
    ComposePrompt(R.string.groups, dismiss, confirmed != null, {
        if (confirmed != null && canEdit() && draft.candidate === candidate) apply(confirmed)
        else reopen()
    }, if (removable) ({ if (isCurrent()) apply(null) else reopen() }) else null, closed) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
            LazyColumn(Modifier.fillMaxWidth().contentEntrance(all)) {
                item {
                    checkError?.let { Invalid(it) }
                    OutlinedTextField(name, { if (it.length <= 256) draft.name = it }, singleLine = true,
                        label = { Text(stringResource(R.string.p_name)) })
                    if (name.isNotEmpty() && !validName) Invalid(R.string.cp_invalid_group)
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput().toggleable(all, enabled = ready, role = Role.Switch) {
                        if (canEdit()) { haptics.toggle(it); draft.all = it }
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.cp_all, nodes.size), Modifier.weight(1f))
                        Switch(all, null, enabled = ready)
                    }
                    if (!all) {
                        OutlinedTextField(search, { if (it.length <= 100) draft.search = it }, singleLine = true,
                            label = { Text(stringResource(R.string.cp_search)) })
                        if (filtered != null) MatchSelection(draft, filtered, ::canEdit)
                        else if (ready) Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        TextButton({
                            if (canEdit()) { haptics.step(); draft.clear() }
                        }, enabled = filtered != null && draft.count > 0) {
                            Text(stringResource(R.string.cp_clear, draft.count))
                        }
                        if (missing.isNotEmpty() || detached.isNotEmpty()) Invalid(R.string.cp_missing_pin)
                    }
                }
                if (!all) {
                    items(detached) { pin ->
                        MissingNode(pin.name, filtered != null) { if (canEdit()) draft.detached = draft.detached - pin }
                    }
                    items(missing) { node ->
                        MissingNode(node, filtered != null) { if (canEdit()) draft.removeMissing(node) }
                    }
                    items(filtered.orEmpty(), key = { it }) { node ->
                        val checked = node in draft
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput().toggleable(checked, role = Role.Checkbox) {
                            if (canEdit()) { haptics.toggle(it); draft.select(node, it) }
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, null)
                            Text(node, Modifier.padding(start = 10.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchSelection(draft: ComposeGroupDraft, matches: List<String>, canEdit: () -> Boolean) {
    val haptics = LocalHapticFeedback.current
    val selected = draft.selectedCount(matches)
    val state = when (selected) {
        0 -> ToggleableState.Off
        matches.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    val enabled = matches.isNotEmpty()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput().triStateToggleable(state, enabled = enabled, role = Role.Checkbox) {
        if (canEdit()) draft.toggleMatches(matches)?.let { haptics.toggle(it) }
    }, verticalAlignment = Alignment.CenterVertically) {
        TriStateCheckbox(state, null, enabled = enabled)
        Text(stringResource(if (state == ToggleableState.On) R.string.cp_deselect_matches else R.string.cp_select_matches,
            selected, matches.size), Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun MissingNode(node: String, enabled: Boolean, remove: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput().toggleable(true, enabled = enabled, role = Role.Checkbox) {
        haptics.toggle(false)
        remove()
    }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(true, null, enabled = enabled)
        Text(node, Modifier.padding(start = 10.dp), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun RulePicker(
    plan: ComposeProfilePlan, draft: ComposeRuleDraft, dismiss: () -> Unit, closed: () -> Unit = {},
    apply: (Boolean) -> Unit,
) {
    val old = plan.rules.getOrNull(draft.index)
    val haptics = LocalHapticFeedback.current
    val type = draft.type
    val value = draft.value
    val target = draft.target
    val position = draft.position
    val limit = if (old == null) plan.rules.size else plan.rules.lastIndex
    val valid = validComposeRule(type, value.trim()) && target in plan.targets
    ComposePrompt(R.string.cp_rules, dismiss, valid, { apply(false) },
        if (old == null) null else ({ apply(true) }), closed) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Options(composeRuleTypes, type) { draft.type = it }
            OutlinedTextField(value, { if (it.length <= 256) draft.value = it }, singleLine = true, label = { Text(type) })
            if (value.isNotEmpty() && !valid) Invalid(if (type.startsWith("IP-CIDR")) R.string.cp_invalid_cidr else R.string.cp_invalid_rule)
            Options(plan.targets, target) { draft.target = it }
            if (limit > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ haptics.step(); draft.position = (draft.position - 1).coerceAtLeast(0) }, enabled = position > 0) {
                    Icon(Icons.Rounded.KeyboardArrowUp, stringResource(R.string.cp_up))
                }
                Text("${position + 1} / ${limit + 1}")
                IconButton({ haptics.step(); draft.position = (draft.position + 1).coerceAtMost(limit) }, enabled = position < limit) {
                    Icon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.cp_down))
                }
            }
        }
    }
}
