package app.yoshisumi.kakushi

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.text.DateFormat
import java.util.Date

// Only the active filter and paging controls survive a transient service rebind.
// Never hold rows, selection or a strong reference to an old dashboard cache.
internal class InspectBrowser : ViewModel() {
    private var session: WeakReference<OverviewWidgetCache>? = null
    private var page = InspectListState()

    fun forSession(current: OverviewWidgetCache): InspectListState {
        if (session?.get() !== current) {
            session = WeakReference(current)
            page = InspectListState()
        }
        return page
    }
}

internal class InspectListState {
    val query = mutableStateOf("")
    val byTraffic = mutableStateOf(false)
    val history = mutableStateOf(listOf(0))
    val snapshot = mutableStateOf("")
    val before = mutableIntStateOf(0)
}

// One signal per displayed query/page. A close should wake the live poller,
// not recreate the list, clear a different detail or reset its rate samples.
internal class ConnectionPoll {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    var closeFailed by mutableStateOf(false)
        private set

    fun closed(response: JSONObject) {
        closeFailed = response.has("error")
        if (!closeFailed) wake.trySend(Unit)
    }

    suspend fun waitForUpdate() {
        withTimeoutOrNull(2_000) { wake.receive() }
    }
}

internal data class ConnectionIdentity(val id: String, val start: Long) {
    fun find(rows: List<JSONObject>) = rows.singleOrNull { it.connectionIdentity() == this }
}

internal fun JSONObject.connectionIdentity(): ConnectionIdentity? {
    val id = opt("id") as? String ?: return null
    if (id.isBlank()) return null
    return ConnectionIdentity(id, connectionNumber("start") ?: return null)
}

// Same UTF-16 limit as InspectSearch, without splitting a supplementary character.
internal fun connectionSearch(value: String): String =
    value.trim { it.isWhitespace() || it == '\u0085' }.takeUnless { it == "[…]" }.orEmpty()
        .take(180).dropLastWhile { it.isHighSurrogate() }

@Composable
internal fun ConnectionDetails(
    row: JSONObject, rate: ConnectionRate?, dismiss: () -> Unit, search: (String) -> Unit,
) {
    val motion = rememberDialogMotion(dismiss)
    val haptics = LocalHapticFeedback.current
    val filter: (String) -> Unit = { term ->
        if (!motion.closing) {
            haptics.step()
            // Polling can retire the row while the dialog is animating out.
            // The filter must already belong to the parent by then.
            motion.close()
            search(term)
        }
    }
    val start = row.connectionNumber("start")
    val since = remember(start) {
        start?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(it)) }
    }
    Dialog(onDismissRequest = { motion.close() }) {
        motion.BackPreview()
        Surface(motion.modifier, shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
                Text(stringResource(R.string.connection_details), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                ConnectionField(R.string.connection_target, row.optString("target"), filter)
                ConnectionField(R.string.connection_process, row.optString("process"), filter)
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                ConnectionField(R.string.connection_protocol, row.optString("network"), filter)
                ConnectionField(R.string.connection_rule, row.optString("rule"), filter)
                ConnectionField(R.string.connection_chain, row.optString("chain"), filter)
                ConnectionField(R.string.connection_start, since.orEmpty())
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                ConnectionField(R.string.connection_rate, trafficPair(rate?.up, rate?.down, "/s"))
                ConnectionField(R.string.connection_total,
                    trafficPair(row.connectionNumber("up"), row.connectionNumber("down"), ""))
                TextButton(onClick = { motion.close() }, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        }
    }
}

@Composable
private fun trafficPair(up: Long?, down: Long?, suffix: String): String {
    val context = LocalContext.current
    fun amount(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) + suffix } ?: "—"
    return "${stringResource(R.string.upload)}  ${amount(up)}\n${stringResource(R.string.download)}  ${amount(down)}"
}

@Composable
private fun ConnectionField(label: Int, value: String, search: ((String) -> Unit)? = null) {
    val title = stringResource(label)
    val term = if (search != null) connectionSearch(value) else ""
    val action = if (search != null && term.isNotEmpty()) {
        Modifier.roundedInput().clickable(role = Role.Button, onClickLabel = stringResource(R.string.connection_search, title)) {
            search(term)
        }
    } else Modifier
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            Text(value.ifBlank { "—" }, style = MaterialTheme.typography.bodyLarge,
                color = if (term.isEmpty()) colors.onSurface else colors.primary)
        }
        if (term.isNotEmpty()) Icon(Icons.Rounded.Search, null, Modifier.padding(start = 8.dp), tint = colors.primary)
    }
}
