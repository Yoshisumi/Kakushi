package app.yoshisumi.kakushi

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*

// Owned by one in-memory dialog, not by whichever scan is current when
// Android returns. Reserve before launch: a second click can precede a frame.
internal class GeoLanRequest {
    var pending by mutableStateOf(false)
        private set

    fun begin(): Boolean {
        if (pending) return false
        pending = true
        return true
    }

    fun take() = pending.also { pending = false }
}

@Composable
private fun rememberLanAction(
    request: GeoLanRequest, ready: () -> Boolean, denied: () -> Unit, action: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (request.take() && ready()) {
            if (it && context.hasLanPermission()) action() else denied()
        }
    }
    return launch@{
        if (!ready() || request.pending) return@launch
        if (Build.VERSION.SDK_INT < 37 || context.hasLanPermission()) action()
        else if (request.begin()) {
            try { permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
            catch (_: Exception) { if (request.take()) denied() }
        }
    }
}

// The Activity may be recreated while the document provider owns the window.
// Keep the choice with its caller, never in saved state. A new picker starts
// with a fresh file list; a cancelled download or listener is never replayed.
internal class GeoChoice {
    val lan = GeoLanRequest()
    val round = GeoRefresh()
    var local by mutableStateOf(false)
    var picking by mutableStateOf<String?>(null)
    var remaining by mutableStateOf(geoFiles.toSet())
    var report by mutableStateOf<GeoDownloadReport?>(null)
}

internal class GeoDownloadReport(
    val source: GeoSource, val count: Int, val total: Int, val failures: Map<String, GeoFailure>,
)

@Composable
private fun GeoDownloadReport.Feedback() {
    val title = if (count in 1 until total) stringResource(R.string.geo_download_partial, count, total)
        else stringResource(R.string.geo_download_failed)
    val lines = failures.entries.groupBy({ it.value }, { it.key }).map { (error, names) ->
        val reason = if (error.status != null) "HTTP ${error.status}" else stringResource(when (error.problem) {
            GeoProblem.Dns -> R.string.dns_query_failed
            GeoProblem.Timeout -> R.string.p_batch_timeout
            GeoProblem.Tls -> R.string.geo_download_tls
            GeoProblem.Connection -> R.string.geo_download_connect
            GeoProblem.Response -> R.string.geo_download_data
            GeoProblem.Install -> R.string.geo_download_store
        })
        "${names.joinToString()} · $reason"
    }
    Text((listOf("${source.label} · $title") + lines).joinToString("\n"), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun GeoChooser(
    refresh: Boolean = false, choice: GeoChoice = remember { GeoChoice() }, finish: (Boolean) -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val tv = LocalTelevision.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var qr by remember { mutableStateOf<String?>(null) }
    suspend fun missing() = withContext(Dispatchers.IO) { geoFiles.toSet() - app.availableGeo().keys }
    val updating by GeoUpdates.running.collectAsState()
    val revision by GeoUpdates.revision.collectAsState()
    LaunchedEffect(choice, revision) {
        if (working || !scope.isActive) return@LaunchedEffect
        if (refresh) {
            choice.remaining -= choice.round.completed
        } else {
            val missing = runCatching { missing() }.getOrNull()
            ensureActive()
            if (missing != null && !working && scope.isActive) choice.remaining = missing
        }
        if (scope.isActive && !working && choice.round.completed.isNotEmpty() && choice.remaining.isEmpty()) finish(true)
    }
    fun ready() = scope.isActive && !working && choice.picking == null && !choice.lan.pending
    fun run(failure: Int, work: suspend () -> Boolean) {
        if (!ready()) return
        // Another owner can start between a frame and its click, or while
        // Android is returning from a document or LAN permission request.
        if (GeoUpdates.running.value) {
            if (failure == R.string.geo_error) error = R.string.import_busy
            return
        }
        val previous = choice.report
        working = true
        error = 0
        choice.report = null
        status = ""
        scope.launch {
            try {
                val done = work()
                ensureActive()
                if (done) finish(true)
                else if (!choice.local) error = failure
            } catch (_: GeoBatchBusy) {
                ensureActive()
                // The lock was taken after the click but before the first
                // request. No download failed; keep the last per-file report.
                choice.report = previous
                if (failure == R.string.geo_error) error = R.string.import_busy
            } catch (_: LinkageError) { error = R.string.library_failed }
            catch (_: Exception) { ensureActive(); error = failure }
            finally { working = false; qr = null }
        }
    }
    fun download(source: GeoSource) = run(R.string.geo_download_failed) {
        val files = if (refresh) choice.remaining - choice.round.completed else missing()
        val failures = mutableMapOf<String, GeoFailure>()
        val count = GeoUpdates.download(app, source, files, choice.round, { name, failure -> failures[name] = failure }) {
            val percent = if (it.total > 0) "${it.bytes * 100 / it.total}%" else "${it.bytes / 1024} KiB"
            status = "${source.label} · ${it.name} · $percent"
        }
        // During a refresh, an older readable copy does not resolve a failed
        // update. Offer those files again for either retry or local import.
        choice.remaining = if (refresh) files - choice.round.completed else missing()
        val complete = count == files.size && choice.remaining.isEmpty()
        if (complete && refresh) app.automationMessage(R.string.geo_download_done)
        if (!complete) choice.report = GeoDownloadReport(source, count, files.size, failures)
        complete
    }
    val receive = rememberLanAction(choice.lan, { tv && !working && choice.picking == null },
        { error = R.string.local_access_denied }) {
        run(R.string.geo_error) {
            app.receiveGeo({ qr = it }, { status = it })
            true
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val name = choice.picking
        choice.picking = null
        if (uri != null && name != null && choice.local && !tv) run(R.string.geo_error) {
            GeoUpdates.local(app, name, uri, choice.round)
            choice.remaining = if (refresh) choice.remaining - name else missing()
            choice.remaining.isEmpty()
        }
    }
    val cancel = stringResource(android.R.string.cancel)
    val title = stringResource(R.string.geo_source_pick)
    val enabled = !updating && choice.picking == null && !choice.lan.pending
    val choices = buildList<TvItem> {
        if (!working && (!choice.local || tv)) {
            for (source in GeoSource.entries) {
                if (source.root == null) continue
                val hint = if (source == GeoSource.GitHub) null else stringResource(R.string.geo_source_mirror)
                add(TvItem(source.id, source.label, hint, available = enabled) { download(source) })
            }
            add(TvItem("import", stringResource(if (tv) R.string.geo_phone else R.string.geo_file_pick), available = enabled) {
                if (ready() && !GeoUpdates.running.value) {
                    choice.report = null
                    if (tv) receive() else { choice.local = true; error = 0 }
                }
            })
        } else if (!working) {
            for (name in choice.remaining) add(TvItem(name, geoTitle(name)) {
                if (ready() && !GeoUpdates.running.value) {
                    choice.picking = name
                    try { picker.launch(arrayOf("*/*")) }
                    catch (_: Exception) { choice.picking = null; error = R.string.no_file }
                }
            })
            add(TvItem("sources", title) { choice.local = false; error = 0 })
        }
    }
    val dismiss: () -> Unit = {
        if (scope.isActive) {
            // Cancel before the next frame. The dialog can remain composed
            // while the network read returns and the store is ready to publish.
            scope.cancel()
            choice.lan.take()
            choice.picking = null
            finish(false)
        }
    }
    val report = choice.report
    val feedback = remember { BringIntoViewRequester() }
    val body: @Composable () -> Unit = {
        if (report != null || error != 0) {
            Box(Modifier.bringIntoViewRequester(feedback)) {
                if (report != null) report.Feedback()
                else Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            }
            if (!tv) LaunchedEffect(report, error) { feedback.bringIntoView() }
        }
        if (working || updating) {
            Text(if (working) status.ifEmpty { stringResource(R.string.loading) }
                else stringResource(R.string.geo_update_busy))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (tv) TvGeoDialog(dismiss) {
        BoxWithConstraints(Modifier.tvDebugInput(cancel = dismiss).fillMaxSize().windowInsetsPadding(tvWindowInsets()),
            contentAlignment = Alignment.Center) {
            val width = minOf(620.dp, maxWidth * .9f)
            val height = minOf(480.dp, maxHeight * .9f)
            val padding = if (width < 400.dp || height < 340.dp) 12.dp else 22.dp
            val layout = TvGeoLayout((width - padding * 2).value, (height - padding * 2).value,
                LocalDensity.current.fontScale)
            val link = qr
            Surface(Modifier.width(width).heightIn(max = height), shape = MaterialTheme.shapes.extraLarge) {
                // Reset reading only on a new phase, never for progress ticks.
                key(working, link != null, error, report) {
                    TvGeoContent(choices + TvItem("cancel", cancel, click = dismiss),
                        working || error != 0 || report != null, padding) {
                        if (link != null) TvGeoQr(link, layout)
                        else {
                            Text(title, style = MaterialTheme.typography.titleLarge)
                            body()
                        }
                    }
                }
            }
        }
    } else KakushiAlertDialog(dismiss, title = { Text(title) }, scrollBody = true, text = {
        Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
            body()
            choices.forEach {
                SettingRow(title = it.title, summary = it.detail, multilineSummary = true,
                    enabled = enabled, onClick = it.click)
            }
        }
    }, confirmButton = { TextButton(dismiss) { Text(cancel) } })
}

@Composable
private fun TvGeoDialog(dismiss: () -> Unit, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        CompositionLocalProvider(LocalDensity provides density, content = content)
    }
}

@Composable
private fun TvGeoContent(
    actions: List<TvItem>, startReading: Boolean, padding: Dp, header: @Composable () -> Unit,
) {
    val scroll = remember { ScrollState(0) }
    val reader = remember { TvReader() }
    val scope = rememberCoroutineScope()
    val top = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    var reading by remember { mutableStateOf(false) }
    var focused by remember { mutableIntStateOf(-1) }
    var intro by remember { mutableIntStateOf(0) }
    val gap = 10.dp
    val spacing = with(LocalDensity.current) { gap.roundToPx() }
    val heights = remember(actions.size) { IntArray(actions.size) }
    fun startOf(index: Int) = intro + spacing * (index + 1) + (0 until index).sumOf { heights[it] }
    DisposableEffect(reader) { onDispose { reader.cancel() } }
    // Focus the viewport itself so returning from Cancel doesn't jump over
    // several pages of instructions to bring the QR into view in one step.
    Column(Modifier.onPreviewKeyEvent {
        val down = it.key == Key.DirectionDown
        if (!down && it.key != Key.DirectionUp) return@onPreviewKeyEvent false
        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (!reading) {
            val index = focused
            if (index !in heights.indices) return@onPreviewKeyEvent false
            // A translated instruction or source can be taller than a short
            // window. Page through it before allowing focus to skip to Next.
            val start = startOf(index)
            if (reader.move(scope, scroll, scroll.value) { position ->
                    tvReadingStep(start - position, heights[index], scroll.viewportSize, down)
                }) return@onPreviewKeyEvent true
            if (index != 0 || down || !scroll.canScrollBackward) return@onPreviewKeyEvent false
            top.requestFocus()
        }
        val moving = reader.move(scope, scroll, scroll.value) { position ->
            tvReadingStep(-position, intro, scroll.viewportSize, down, header = true)
        }
        if (!moving && down) first.requestFocus()
        true
    }.focusRequester(top).onFocusChanged { reading = it.isFocused }.focusable()
        .then(if (reading) Modifier.border(2.dp, MaterialTheme.colorScheme.primary,
            MaterialTheme.shapes.extraLarge) else Modifier)
        .verticalScroll(scroll)
        .padding(start = padding, end = padding, bottom = padding),
        verticalArrangement = Arrangement.spacedBy(gap)) {
        Column(Modifier.fillMaxWidth().onSizeChanged { intro = it.height }.padding(top = padding),
            verticalArrangement = Arrangement.spacedBy(10.dp)) { header() }
        actions.forEachIndexed { index, action ->
            key(action.id) {
                val modifier = if (index == 0) Modifier.focusRequester(first) else Modifier
                TvButton(action, modifier.onSizeChanged { heights[index] = it.height }.onFocusChanged {
                    if (it.isFocused) focused = index else if (focused == index) focused = -1
                }, allowHold = false, inView = { height ->
                    !reader.moving && !scroll.isScrollInProgress &&
                        tvActionInView(startOf(index) - scroll.value + height, height, scroll.viewportSize)
                })
            }
        }
    }
    LaunchedEffect(Unit) { (if (startReading) top else first).requestFocus() }
    // Focus relocation only includes the button. Keep Cancel clear of the
    // rounded edge if the row and its trailing padding both fit.
    val tail = with(LocalDensity.current) { padding.roundToPx() }
    LaunchedEffect(focused) {
        if (focused == actions.lastIndex && focused >= 0 &&
            heights[focused] + tail <= scroll.viewportSize && scroll.canScrollForward
        ) scroll.animateScrollTo(scroll.maxValue)
    }
}

@Composable
private fun TvGeoQr(link: String, layout: TvGeoLayout) {
    val matrix by produceState<Result<BitMatrix>?>(null, link) {
        value = withContext(Dispatchers.Default) {
            runCatching { QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0) }
        }
    }
    val modules = matrix?.getOrNull()
    val label = stringResource(R.string.geo_phone)
    val side = layout.side.dp
    if (matrix == null) {
        Text(stringResource(R.string.loading))
    } else if (modules == null || with(LocalDensity.current) { side.roundToPx() } < maxOf(modules.width, modules.height)) {
        Text(stringResource(R.string.geo_error), color = MaterialTheme.colorScheme.error)
    } else {
        val code = @Composable {
            Canvas(Modifier.size(side).semantics { contentDescription = label }) { drawModules(modules) }
        }
        val instructions = @Composable {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(listOf(R.string.paired_devices, R.string.pair_remote, R.string.scan)
                    .map { stringResource(it) }.joinToString(" › "))
                Text(stringResource(R.string.geo_expiry))
            }
        }
        if (layout.inline) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            code()
            instructions()
        } else Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            code()
            instructions()
        }
    }
}

// One scan owns its pending document and selected URIs. Dismissing it or
// scanning again drops them, even if the next scan has the same endpoint.
internal class GeoSendDraft(val target: PairTarget) {
    val lan = GeoLanRequest()
    val files = mutableStateMapOf<String, Uri>()
    var pending by mutableStateOf<String?>(null)
    var defaults by mutableStateOf<GeoSendSnapshot?>(null)

    fun picked(uri: Uri?) {
        val name = pending ?: return
        pending = null
        if (uri?.scheme == "content") files[name] = uri
    }
}

@Composable
internal fun GeoSendDialog(draft: GeoSendDraft, close: () -> Unit) {
    val target = draft.target
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    suspend fun readDefaults() = withContext(Dispatchers.IO) {
        runCatching { app.profileStore().geoSendSnapshot() }.getOrNull()
    }
    LaunchedEffect(draft) {
        if (draft.defaults == null) draft.defaults = readDefaults()
    }
    val available = draft.defaults?.installed.orEmpty()
    val files = draft.files
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), draft::picked)
    fun ready() = scope.isActive && !sending && draft.pending == null && !draft.lan.pending
    // The result may arrive before this window's first frame. Use the exact
    // defaults shown before asking, even across configuration changes.
    val send = rememberLanAction(draft.lan, ::ready, { error = R.string.local_access_denied }) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            status = ""
            sending = true
            error = 0
            try {
                app.sendGeo(target, files.toMap(), draft.defaults) { status = it }
                ensureActive()
                app.automationMessage(R.string.geo_done)
                close()
            } catch (_: LinkageError) { error = R.string.library_failed }
            catch (_: ProfileConflict) {
                ensureActive()
                draft.defaults = readDefaults()
                error = R.string.geo_changed
            }
            catch (_: Exception) { ensureActive(); error = R.string.geo_error }
            finally { sending = false; status = "" }
        }
    }
    val dismiss: () -> Unit = {
        if (scope.isActive) {
            scope.cancel()
            draft.lan.take()
            draft.pending = null
            close()
        }
    }
    KakushiAlertDialog(dismiss, title = { Text(stringResource(R.string.geo_send)) }, scrollBody = true, text = {
        Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
            Text(target.endpoint.text)
            if (error != 0 || sending) {
                val feedback = remember { BringIntoViewRequester() }
                Column(Modifier.bringIntoViewRequester(feedback), verticalArrangement = Arrangement.spacedBy(CardGap)) {
                    if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                    if (sending) {
                        Text(status.ifBlank { stringResource(R.string.loading) })
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                LaunchedEffect(sending, error) { feedback.bringIntoView() }
            }
            if (!sending) for (name in geoFiles) {
                SettingRow(title = geoTitle(name), multilineSummary = true, enabled = ready(),
                    summary = stringResource(when (name) {
                    in files -> R.string.geo_selected
                    in available -> R.string.geo_existing
                    else -> R.string.geo_file_pick
                })) {
                    if (!ready()) return@SettingRow
                    draft.pending = name
                    try { picker.launch(arrayOf("*/*")) }
                    catch (_: Exception) { draft.pending = null; error = R.string.no_file }
                }
            }
        }
    }, confirmButton = {
        Button(send, enabled = ready() && geoFiles.all { it in available || it in files }) {
            Text(stringResource(R.string.geo_send))
        }
    }, dismissButton = { TextButton(dismiss) { Text(stringResource(android.R.string.cancel)) } })
}
