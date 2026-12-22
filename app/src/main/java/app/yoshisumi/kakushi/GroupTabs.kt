package app.yoshisumi.kakushi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import java.lang.ref.WeakReference

internal data class GroupVisit(val query: String, val bookmark: NodeBookmark = NodeBookmark())

// Only small bookmarks live beyond the current composition, never node snapshots or jobs.
internal class GroupVisits {
    private val saved = mutableMapOf<String, GroupVisit>()

    operator fun get(title: String) = saved[title]

    fun save(title: String, query: String, loaded: Boolean, bookmark: NodeBookmark) {
        if (loaded) saved[title] = GroupVisit(query, bookmark)
        else if (saved[title]?.query != query) saved[title] = GroupVisit(query)
    }

    fun retain(groups: List<Group>) {
        if (saved.isNotEmpty()) saved.keys.retainAll(groups.mapTo(hashSetOf()) { it.title })
    }
}

internal class NodeBookmarks : ViewModel() {
    private var session: WeakReference<OverviewWidgetCache>? = null
    private var visits = GroupVisits()

    fun forSession(current: OverviewWidgetCache): GroupVisits {
        if (session?.get() !== current) {
            session = WeakReference(current)
            visits = GroupVisits()
        }
        return visits
    }
}

internal fun liveSelectionGroup(
    rendered: Group, active: String, session: OverviewWidgetCache, state: Dashboard,
): Group? {
    if (session !== state.overviewCache || !rendered.selectable || active != rendered.title) return null
    val destination = groupDestination(active, state.phase, state.groupsLoaded, state.groups)
    // A newer check mark is valid and must reach GroupIntents for deduplication.
    return (destination as? GroupDestination.Ready)?.group?.takeIf {
        it.selectable && it.type == rendered.type
    }
}

@Composable
internal fun GroupPage(
    groups: List<Group>, current: Group, back: () -> Unit, switch: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    PageBack(back)
    val focus = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    var choosing by remember { mutableStateOf(false) }
    val choose: (String) -> Unit = { title ->
        choosing = false
        if (title != current.title) {
            focus.clearFocus()
            haptics.step()
            switch(title)
        }
    }
    Surface(Modifier.fillMaxSize()) {
        Box(contentAlignment = Alignment.TopCenter) {
            Column(Modifier.pageWidth(LocalNothing.current, expanded = true).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                    Action(stringResource(R.string.back), Icons.AutoMirrored.Rounded.ArrowBack, back)
                    Box(Modifier.weight(1f, fill = false).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .roundedInput().semantics { heading() }
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.groups)) {
                            focus.clearFocus()
                            haptics.step()
                            choosing = true
                        }.padding(8.dp), contentAlignment = Alignment.CenterStart) {
                        Text(current.title, Modifier.contentEntrance(current.title), style = MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    HeaderRestart()
                }
                Box(Modifier.weight(1f).contentEntrance(current.title)) { content() }
            }
        }
    }
    if (choosing) GroupPicker(groups, current.title, choose) { choosing = false }
}

@Composable
private fun GroupPicker(groups: List<Group>, current: String, choose: (String) -> Unit, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val matches = remember(groups, query) {
        val terms = SearchTerms(query)
        if (terms.isEmpty) groups else groups.filter { terms.matches(it.title, it.selectedMember.orEmpty(), it.type) }
    }
    val motion = rememberDialogMotion(close)
    Dialog(onDismissRequest = { motion.close() }) {
        motion.BackPreview()
        val title = stringResource(R.string.groups)
        Surface(motion.modifier.semantics { paneTitle = title }, shape = MaterialTheme.shapes.extraLarge) {
            BoxWithConstraints {
                val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                val compact = maxHeight < 224.dp * scale
                // Keep the same text field (and IME focus) across resizes. If
                // even one result won't fit, allow the search row to scroll out.
                val height = maxOf(maxHeight, 136.dp * scale)
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(max = height)
                    .padding(horizontal = 16.dp, vertical = if (compact) 6.dp else 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { InspectSearch(query) { query = it } }
                        if (compact) Action(stringResource(android.R.string.cancel),
                            Icons.AutoMirrored.Rounded.ArrowBack) { motion.close() }
                    }
                    val list = key(query) {
                        val initial = if (query.isBlank()) groups.indexOfFirst { it.title == current } else 0
                        rememberLazyListState(initial.coerceAtLeast(0))
                    }
                    LazyColumn(Modifier.weight(1f, fill = false).selectableGroup(), state = list) {
                        if (matches.isEmpty()) item { Text(stringResource(R.string.inspect_empty)) }
                        items(matches, key = { it.title }) { group ->
                            val selected = group.title == current
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedInput()
                                .selectable(selected, role = Role.RadioButton) { motion.close { choose(group.title) } }
                                .padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(group.title, Modifier.weight(1f))
                                if (selected) Icon(Icons.Rounded.Check, null)
                            }
                        }
                    }
                    if (!compact) TextButton(onClick = { motion.close() }, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            }
        }
    }
}
