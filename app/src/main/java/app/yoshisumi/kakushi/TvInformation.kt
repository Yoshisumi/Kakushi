package app.yoshisumi.kakushi

import android.os.Build
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Re-read on a remote push and while Concord may be
// populating its cache independently of the application process.
@Composable
internal fun HomeActivity.TvResources(nav: TvNavigation) {
    val version by ProfileStore.changes.collectAsStateWithLifecycle()
    val running = state.running
    var result by remember(version, state.sessionId, running) { mutableStateOf<Result<GeoResources?>?>(null) }
    val revision by GeoUpdates.revision.collectAsStateWithLifecycle()
    val update = TvItem("geo-update", stringResource(R.string.geo_source_pick), click = nav::chooseGeoSource)
    InspectWhileVisible(version, state.sessionId, running, revision) {
        do {
            result = withContext(Dispatchers.IO) { runCatching { profileStore().geoResources() } }
            if (running) delay(15_000)
        } while (running)
    }
    val loaded = result ?: return TvLoading()
    val data = loaded.getOrNull()
    if (data == null) {
        val label = if (loaded.isFailure) R.string.read_failed else R.string.tv_setup
        TvList(nav, listOf(update, TvItem("empty", stringResource(label), fullText = true) { nav.open(TvSection.Pair) }),
            rememberPosition = false)
        return
    }
    val info = rememberTvInfo(data)
    TvList(nav, listOf(update) + geoFiles.map { kind ->
        val file = data.installed[kind]
        val title = geoTitle(kind, file?.name ?: kind)
        val detail = if (file == null) stringResource(R.string.geo_missing)
            else geoSummary(file.bytes, file.modified, file.cached, file.global)
        TvItem(kind, title, detail, fullText = true) { info("$title\n$detail") }
    }) { Text(data.profile.name, Modifier.padding(bottom = 8.dp)) }
}

@Composable
internal fun HomeActivity.TvAbout(nav: TvNavigation) {
    val page = nav.settingsPage
    val info = rememberTvInfo(page)
    when (page) {
        "about" -> TvList(nav, buildList {
            add(TvItem("app", "Kakushi", BuildConfig.VERSION_NAME) {
                info("Kakushi ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n$packageName\n" +
                    "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
            })
            for (kernel in Kernel.entries) {
                add(TvItem("engine/${kernel.id}", kernel.displayName, kernel.displayVersion, fullText = true) {
                    info("${kernel.displayName}\n${kernel.displayVersion}")
                })
            }
            add(TvItem("notices", stringResource(R.string.notices_title)) { nav.settingsOpen("about/notices") })
        })
        "about/notices" -> TvList(nav, NoticeDocument.entries.map { document ->
            TvItem(document.name, stringResource(document.title)) { nav.settingsOpen("about/${document.name}") }
        })
        else -> key(page) {
            val doc = NoticeDocument.valueOf(page.substringAfter('/'))
            val rows by produceState<List<TvItem>?>(null) {
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        assets.open(doc.asset).bufferedReader(Charsets.UTF_8).use { input ->
                            if (doc == NoticeDocument.Dependencies) {
                                dependencyNotices(input.readText()).map { item ->
                                    TvItem(item.title, item.title) {
                                        info((listOf(item.title) + item.blocks()).joinToString("\n\n"))
                                    }
                                }
                            } else {
                                input.useLines(::noticeBlocks).mapIndexed { index, block ->
                                    TvItem(index.toString(), block, fullText = true) { info(block) }
                                }
                            }
                        }
                    }.getOrDefault(emptyList())
                }
            }
            val entries = rows
            if (entries == null) TvLoading()
            else TvList(nav, entries.ifEmpty {
                listOf(TvItem("error", stringResource(R.string.notices_error)) { nav.settingsBack() })
            }) { Text(stringResource(doc.title)) }
        }
    }
}
