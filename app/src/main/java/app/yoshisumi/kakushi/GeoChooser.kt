package app.yoshisumi.kakushi

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*

@Composable
private fun rememberLanAction(denied: () -> Unit, action: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it && context.hasLanPermission()) action() else denied()
    }
    return {
        if (Build.VERSION.SDK_INT < 37 || context.hasLanPermission()) action()
        else try { permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) } catch (_: Exception) { denied() }
    }
}

@Composable
internal fun GeoChooser(refresh: Boolean = false, finish: (Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val tv = LocalTelevision.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var partial by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var qr by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf<String?>(null) }
    var local by remember { mutableStateOf(false) }
    var remaining by remember { mutableStateOf(geoFiles.toSet()) }
    suspend fun missing() = withContext(Dispatchers.IO) { geoFiles.toSet() - app.availableGeo().keys }
    LaunchedEffect(Unit) {
        if (!refresh) remaining = runCatching { missing() }.getOrDefault(remaining)
    }
    fun run(failure: Int, work: suspend () -> Boolean) {
        if (working) return
        working = true
        error = 0
        partial = 0
        status = ""
        scope.launch {
            try {
                val done = work()
                ensureActive()
                if (done) finish(true)
                else if (!local) error = failure
            } catch (_: LinkageError) { error = R.string.library_failed }
            catch (_: Exception) { ensureActive(); error = failure }
            finally { working = false; qr = null }
        }
    }
    fun download(source: GeoSource) = run(R.string.geo_download_failed) {
        val files = if (refresh) geoFiles.toSet() else missing()
        val count = GeoUpdates.download(app, source, files) {
            val percent = if (it.total > 0) "${it.bytes * 100 / it.total}%" else "${it.bytes / 1024} KiB"
            val label = if (source == GeoSource.GitHub) "GitHub" else "jsDelivr"
            status = "$label · ${it.name} · $percent"
        }
        remaining = missing()
        val complete = count == files.size && remaining.isEmpty()
        if (complete && refresh) app.automationMessage(R.string.geo_download_done)
        if (!complete && count in 1..2) partial = count
        complete
    }
    val receive = rememberLanAction({ error = R.string.local_access_summary }) {
        run(R.string.geo_error) {
            app.receiveGeo({ qr = it }, { status = it })
            true
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val name = picking
        picking = null
        if (uri != null && name != null && !tv) run(R.string.geo_error) {
            GeoUpdates.local(app, name, uri)
            remaining = if (refresh) remaining - name else missing()
            remaining.isEmpty()
        }
    }
    val cancel = stringResource(android.R.string.cancel)
    val title = stringResource(R.string.geo_source_pick)
    val choices = buildList<TvItem> {
        if (!working && !local) {
            add(TvItem("github", "GitHub") { download(GeoSource.GitHub) })
            add(TvItem("mirror", "jsDelivr", stringResource(R.string.geo_source_mirror)) { download(GeoSource.JsDelivr) })
            add(TvItem("import", stringResource(if (tv) R.string.geo_phone else R.string.geo_file_pick)) {
                if (tv) receive() else { local = true; error = 0 }
            })
        } else if (!working) {
            for (name in remaining) add(TvItem(name, geoTitle(name)) {
                picking = name
                try { picker.launch(arrayOf("*/*")) } catch (_: Exception) { picking = null; error = R.string.no_file }
            })
            add(TvItem("sources", title) { local = false; error = 0 })
        }
    }
    val dismiss = { finish(false) }
    val body: @Composable () -> Unit = {
        if (error != 0) Text(if (partial > 0) stringResource(R.string.geo_download_partial, partial)
            else stringResource(error), color = MaterialTheme.colorScheme.error)
        val link = qr
        if (link != null) key(link) {
            val matrix by produceState<com.google.zxing.common.BitMatrix?>(null) {
                value = withContext(Dispatchers.Default) {
                    QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Canvas(Modifier.size(212.dp)) { matrix?.let { drawModules(it) } }
                Text(listOf(R.string.paired_devices, R.string.pair_remote, R.string.scan).map { stringResource(it) }
                    .joinToString(" › ") + "\n\n" + stringResource(R.string.geo_expiry))
            }
        } else if (working) {
            Text(status.ifEmpty { stringResource(R.string.loading) })
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (tv) Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 600.dp).fillMaxWidth(.9f).heightIn(max = 460.dp),
            shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                body()
                val focus = remember { FocusRequester() }
                (choices + TvItem("cancel", cancel) { dismiss() }).forEachIndexed { i, item ->
                    key(item.id) {
                        TvButton(item, if (i == 0) Modifier.focusRequester(focus) else Modifier, allowHold = false)
                    }
                }
                LaunchedEffect(working) { focus.requestFocus() }
            }
        }
    } else KakushiAlertDialog(dismiss, title = { Text(title) }, scrollBody = true, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            body()
            choices.forEach { SettingRow(title = it.title, summary = it.detail, onClick = it.click) }
        }
    }, confirmButton = { TextButton(dismiss) { Text(cancel) } })
}

@Composable
internal fun GeoSendDialog(target: PairTarget, close: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val available by produceState<Set<String>>(emptySet()) {
        value = withContext(Dispatchers.IO) { runCatching { app.availableGeo().keys }.getOrDefault(emptySet()) }
    }
    val files = remember { mutableStateMapOf<String, Uri>() }
    var pending by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pending?.let { if (uri != null) files[it] = uri }
        pending = null
    }
    val send = rememberLanAction({ error = R.string.local_access_summary }) {
        if (!sending) scope.launch {
            sending = true
            error = 0
            try {
                app.sendGeo(target, files.toMap()) { status = it }
                app.automationMessage(R.string.geo_done)
                close()
            } catch (_: LinkageError) { error = R.string.library_failed }
            catch (_: Exception) { ensureActive(); error = R.string.geo_error }
            finally { sending = false }
        }
    }
    KakushiAlertDialog(close, title = { Text(stringResource(R.string.geo_send)) }, scrollBody = true, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(target.endpoint.text)
            if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            if (sending) {
                Text(status)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else for (name in geoFiles) {
                SettingRow(title = geoTitle(name), summary = stringResource(when (name) {
                    in files -> R.string.geo_selected
                    in available -> R.string.geo_existing
                    else -> R.string.geo_file_pick
                })) {
                    pending = name
                    try { picker.launch(arrayOf("*/*")) } catch (_: Exception) { pending = null; error = R.string.no_file }
                }
            }
        }
    }, confirmButton = {
        Button(send, enabled = !sending && geoFiles.all { it in available || it in files }) {
            Text(stringResource(R.string.geo_send))
        }
    }, dismissButton = { TextButton(close) { Text(stringResource(android.R.string.cancel)) } })
}
