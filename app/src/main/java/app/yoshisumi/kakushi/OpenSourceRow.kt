package app.yoshisumi.kakushi

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

internal enum class NoticeDocument(val title: Int, val asset: String) {
    Sources(R.string.notices_sources, "licenses/Kakushi/NOTICE.md"),
    License(R.string.notices_license, "licenses/Kakushi/LICENSE"),
    Concord(R.string.notices_concord, "licenses/Concord/THIRD_PARTY_NOTICES.md"),
    Kakusu(R.string.notices_kakusu, "licenses/Kakusu/THIRD_PARTY_NOTICES.md"),
    Dependencies(R.string.notices_dependencies, "licenses/Kakushi/dependency-notices.json"),
}

@Composable
internal fun OpenSourceRow() {
    var open by rememberSaveable { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val title = stringResource(R.string.notices_title)
    SettingRow(Icons.AutoMirrored.Rounded.List, title, first = false) {
        haptics.step()
        open = true
    }
    if (!open) return

    var selected by rememberSaveable { mutableStateOf<NoticeDocument?>(null) }
    val menu = rememberDialogMotion { open = false }
    KakushiAlertDialog(
        modifier = menu.modifier,
        onDismissRequest = { menu.close() },
        text = {
            menu.BackPreview()
            LazyColumn {
                item { NoticeTitle(title) }
                items(NoticeDocument.entries) { document ->
                    TextButton(
                        onClick = {
                            haptics.step()
                            selected = document
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !menu.closing,
                    ) {
                        Text(stringResource(document.title), Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton({ menu.close() }) { Text(stringResource(R.string.notices_close)) }
        },
    )
    selected?.let { document ->
        if (document == NoticeDocument.Dependencies) DependencyList(document) { selected = null }
        else {
            val assets = LocalContext.current.assets
            NoticeReader(stringResource(document.title), { selected = null }) {
                assets.open(document.asset).bufferedReader(Charsets.UTF_8).useLines(::noticeBlocks)
            }
        }
    }
}

@Composable
private fun NoticeTitle(title: String) {
    Text(title, Modifier.semantics { heading() }.padding(bottom = 12.dp),
        color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun DependencyList(document: NoticeDocument, dismiss: () -> Unit) {
    val assets = LocalContext.current.assets
    val data by produceState<List<DependencyNotice>?>(null, document) {
        value = withContext(Dispatchers.IO) {
            try {
                dependencyNotices(assets.open(document.asset).bufferedReader(Charsets.UTF_8).use { it.readText() })
            } catch (_: IOException) { emptyList() }
            catch (_: org.json.JSONException) { emptyList() }
            catch (_: IllegalArgumentException) { emptyList() }
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val haptics = LocalHapticFeedback.current
    val scroll = rememberLazyListState()
    val entries = data
    val filtered = remember(entries, query) {
        val terms = SearchTerms(query)
        if (terms.isEmpty) entries else entries?.filter { terms.matches(it.title, it.declaration) }
    }
    NoticeSheet(dismiss) { viewport ->
        if (entries == null) NoticeLoading(viewport)
        else {
            NoticeTitle(stringResource(document.title))
            InspectSearch(query) {
                query = it
                scroll.requestScrollToItem(0)
            }
            LazyColumn(viewport, state = scroll) {
                if (entries.isEmpty()) item { Text(stringResource(R.string.notices_error)) }
                else if (filtered.isNullOrEmpty()) item { Text(stringResource(R.string.inspect_empty)) }
                else items(filtered, key = { it.title }) { entry ->
                    TextButton(onClick = {
                        haptics.step()
                        selected = entry.title
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(entry.title, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
    entries?.firstOrNull { it.title == selected }?.let { entry ->
        NoticeReader(entry.title, { selected = null }, entry::blocks)
    }
}

@Composable
private fun NoticeLoading(modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
private fun NoticeReader(title: String, dismiss: () -> Unit, read: () -> List<String>) {
    val blocks by produceState<List<String>?>(null, title) {
        value = withContext(Dispatchers.IO) { try { read() } catch (_: IOException) { emptyList() } }
    }
    val scroll = rememberLazyListState()
    NoticeSheet(dismiss) { viewport ->
        val content = blocks
        if (content == null) NoticeLoading(viewport)
        else {
            LazyColumn(viewport, state = scroll,
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { NoticeTitle(title) }
                if (content.isEmpty()) item { Text(stringResource(R.string.notices_error)) }
                items(content) { block -> Text(block, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

@Composable
private fun NoticeSheet(dismiss: () -> Unit, content: @Composable (Modifier) -> Unit) {
    val motion = rememberDialogMotion(dismiss)
    Dialog(onDismissRequest = { motion.close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        motion.BackPreview()
        Surface(
            modifier = motion.modifier.windowInsetsPadding(pageInsets()).padding(12.dp)
                .widthIn(max = 820.dp).fillMaxWidth().fillMaxHeight(.94f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            BoxWithConstraints(Modifier.padding(start = 20.dp, top = 20.dp, end = 20.dp)) {
                val layout = DialogLayout(maxWidth, maxHeight, LocalDensity.current.fontScale)
                val frame = rememberScrollState()
                // Keep search composed across IME resizes, even when the title scrolls away.
                Column(if (layout.wholeScroll) Modifier.verticalScroll(frame) else Modifier) {
                    val viewport = if (layout.wholeScroll) Modifier.height(layout.bodyHeight)
                        else Modifier.weight(1f)
                    content(viewport.fillMaxWidth())
                    TextButton({ motion.close() }, Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.back))
                    }
                }
            }
        }
    }
}

// Preserve literal Markdown and line breaks. Bound layout even for a long unbroken table or URL.
internal fun noticeBlocks(lines: Sequence<String>): List<String> = buildList {
    val paragraph = StringBuilder()
    fun flush() {
        if (paragraph.isNotEmpty()) {
            add(paragraph.toString())
            paragraph.clear()
        }
    }
    for (line in lines) {
        if (line.isBlank()) {
            flush()
            continue
        }
        if (paragraph.length + line.length + 1 > 900) flush()
        if (paragraph.isNotEmpty()) paragraph.append('\n')
        var start = 0
        while (line.length - start > 900) {
            var end = start + 900
            if (line[end - 1].isHighSurrogate()) end--
            add(line.substring(start, end))
            start = end
        }
        paragraph.append(line, start, line.length)
    }
    flush()
}
