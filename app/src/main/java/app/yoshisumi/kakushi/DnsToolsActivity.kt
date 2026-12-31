package app.yoshisumi.kakushi

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import org.json.JSONObject

internal class DnsDraft : ViewModel {
    constructor() : super()
    internal constructor(scope: CoroutineScope) : super(scope)

    private var current: Form? = null
    private var observer: Job? = null

    // The shared Dashboard can stop while this activity's composition is paused.
    fun observe(state: Dashboard) {
        if (observer != null) return
        observer = viewModelScope.launch {
            snapshotFlow { state.phase to state.overviewCache }.collect { forState(state) }
        }
    }

    fun forState(state: Dashboard): Form? {
        val session = state.overviewCache
        if (current?.session !== session || (!state.running && state.phase != "checking")) {
            val previous = current
            current = null
            previous?.reset()
        }
        if (!state.running) return null
        return current ?: Form(session).also { current = it }
    }

    class Form(val session: OverviewWidgetCache) {
        var input by mutableStateOf("")
            private set
        var type by mutableStateOf("A")
            private set
        var capabilities by mutableStateOf<JSONObject?>(null)
            private set
        var failed by mutableStateOf(false)
            private set
        var result by mutableStateOf<JSONObject?>(null)
            internal set
        var busy by mutableStateOf(false)
            internal set
        var message by mutableIntStateOf(0)
        var confirm by mutableStateOf<String?>(null)
        internal var revision = 0L
            private set
        internal var request: Job? = null

        fun edit(input: String = this.input, type: String = this.type) {
            if (this.input == input && this.type == type) return
            invalidate()
            this.input = input
            this.type = type
        }

        private fun invalidate() {
            revision++
            result = null
        }

        fun reset() {
            request?.cancel()
            edit("", "A")
            invalidate()
            capabilities = null
            message = 0
            confirm = null
        }

        fun refresh(reply: JSONObject) {
            failed = reply.has("error")
            if (failed) return
            if (!reply.optBoolean("query")) invalidate()
            capabilities = reply
        }
    }

    fun submit(state: Dashboard, form: Form, operation: String,
        inspect: suspend (String, JSONObject) -> JSONObject): Boolean {
        if (forState(state) !== form || form.busy || form.failed) return false
        val caps = form.capabilities ?: return false
        val args = when (operation) {
            DNS_QUERY -> dnsQueryArgs(form.input, form.type, caps) ?: return false
            DNS_CLEAR -> if (caps.optBoolean("cache")) JSONObject() else return false
            DNS_FLUSH -> if (caps.optBoolean("fakeIp")) JSONObject() else return false
            else -> return false
        }
        val revision = form.revision
        if (operation == DNS_QUERY) form.result = null
        form.busy = true
        form.request = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ensureActive()
                val reply = inspect(operation, args)
                ensureActive()
                forState(state)
                if (current !== form) return@launch
                if (operation == DNS_QUERY) {
                    if (revision == form.revision) form.result = reply
                } else {
                    if (!reply.has("error")) form.result = null
                    form.message = if (reply.has("error")) R.string.inspect_failed else R.string.dns_cleared
                }
            } finally {
                form.busy = false
            }
        }
        return true
    }
}

class DnsToolsActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KakushiTheme { DnsToolsPage() } }
    }

    @Composable
    private fun DnsToolsPage() {
        val title = stringResource(R.string.nav_dns_tools)
        val draft = remember { ViewModelProvider(this@DnsToolsActivity)[DnsDraft::class.java] }
        LaunchedEffect(draft) { draft.observe(state) }
        val form = draft.forState(state)
        if (form == null) {
            Page(title, back = ::finish) {
                item { SectionNote(stringResource(if (state.idle) R.string.idle else R.string.checking)) }
            }
            return
        }
        key(form) { RunningDnsTools(title, draft, form) }
    }

    @Composable
    private fun RunningDnsTools(title: String, draft: DnsDraft, form: DnsDraft.Form) {
        val haptic = LocalHapticFeedback.current
        val focus = LocalFocusManager.current
        val caps = form.capabilities
        val input = form.input
        val type = form.type
        val result = form.result
        var confirm by form::confirm
        val busy = form.busy
        val name = remember(input) { dnsToolsName(input) }
        var retry by remember { mutableIntStateOf(0) }
        InspectWhileVisible(proxy, retry) {
            val reply = proxy.inspect(DNS_CAPABILITIES)
            if (draft.forState(state) === form) form.refresh(reply)
        }
        LaunchedEffect(form.message) {
            if (form.message != 0 && draft.forState(state) === form) {
                Toast.makeText(this@DnsToolsActivity, form.message, Toast.LENGTH_SHORT).show()
                form.message = 0
            }
        }
        fun submit(operation: String) {
            if (input != form.input || type != form.type) return
            if (draft.submit(state, form, operation, proxy::inspect)) focus.clearFocus()
        }
        val fake = caps?.optBoolean("fakeIp") == true
        Page(title, back = ::finish) {
            inspectStatus((caps == null && !form.failed) || busy, form.failed, false) { retry++ }
            if (caps == null) return@Page
            if (caps.optBoolean("query")) {
                item {
                    val invalid = input.isNotBlank() && name == null
                    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        OutlinedTextField(input, {
                            if (it.length <= 512) {
                                form.edit(input = it)
                            }
                        }, Modifier.fillMaxWidth().padding(vertical = 6.dp), enabled = !busy,
                            singleLine = true, shape = RoundedCornerShape(22.dp),
                            label = { Text(stringResource(R.string.dns_name)) },
                            isError = invalid, supportingText = if (invalid) {
                                { Text(stringResource(R.string.dns_invalid)) }
                            } else null,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { submit(DNS_QUERY) }),
                            trailingIcon = if (input.isEmpty() || busy) null else {
                                { Action(stringResource(R.string.inspect_clear), Icons.Rounded.Close) {
                                    form.edit(input = "")
                                } }
                            })
                    }
                    FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(CardGap)) {
                        Box {
                            var open by remember { mutableStateOf(false) }
                            FilledTonalButton({ open = true }, enabled = !busy) {
                                Text(type)
                                Icon(Icons.Rounded.ArrowDropDown, null)
                            }
                            DropdownMenu(open, { open = false }) {
                                dnsRecordTypes.values.forEach { entry ->
                                    DropdownMenuItem(modifier = Modifier.roundedInput(), text = { Text(entry) }, onClick = {
                                        open = false
                                        if (type != entry) {
                                            haptic.step()
                                            form.edit(type = entry)
                                        }
                                    })
                                }
                            }
                        }
                        Button({ submit(DNS_QUERY) }, enabled = name != null && !busy && !form.failed) {
                            Icon(Icons.Rounded.Search, null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.dns_query))
                        }
                    }
                }
                result?.let { dnsRecords(it) }
            } else item { SectionNote(stringResource(R.string.dns_disabled)) }
            if (caps.optBoolean("cache") || fake) item { Section(stringResource(R.string.dns_cache)) }
            if (caps.optBoolean("cache")) item {
                SettingRow(Icons.Rounded.Delete, stringResource(R.string.dns_clear),
                    last = !fake, enabled = !busy && !form.failed) { confirm = DNS_CLEAR }
            }
            if (fake) item {
                SettingRow(Icons.Rounded.Delete, stringResource(R.string.dns_flush),
                    first = !caps.optBoolean("cache"), enabled = !busy && !form.failed) { confirm = DNS_FLUSH }
            }
        }
        confirm?.let { operation ->
            val flush = operation == DNS_FLUSH
            val label = stringResource(if (flush) R.string.dns_flush else R.string.dns_clear)
            val motion = rememberDraftMotion { if (confirm == operation) confirm = null }
            KakushiAlertDialog(scrollBody = true, modifier = motion.modifier, onDismissRequest = { motion.close() },
                title = { Text(label) },
                text = {
                    motion.BackPreview()
                    Text(stringResource(if (flush) R.string.dns_flush_warning else R.string.dns_clear_warning))
                },
                dismissButton = {
                    TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) }
                },
                confirmButton = {
                    TextButton({
                        if (motion.closing || confirm != operation) return@TextButton
                        motion.close()
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        submit(operation)
                    }, enabled = !busy && !form.failed && !motion.closing && if (flush) fake else caps?.optBoolean("cache") == true) {
                        Text(label)
                    }
                })
        }
    }
}

private fun LazyListScope.dnsRecords(reply: JSONObject) {
    if (reply.has("error")) {
        item {
            val message = when (reply.optString("error")) {
                "large" -> R.string.dns_large
                "timeout" -> R.string.p_batch_timeout
                "disabled" -> R.string.dns_disabled
                "query" -> R.string.dns_query_failed
                else -> R.string.inspect_failed
            }
            Text(stringResource(message), color = MaterialTheme.colorScheme.error)
        }
        return
    }
    val code = reply.optInt("rcode", -1)
    val status = listOf("NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED")
        .getOrNull(code) ?: "RCODE $code"
    item { SectionNote(if (reply.optBoolean("truncated")) "$status · TC" else status) }
    for ((key, label) in listOf("answers" to R.string.dns_answers, "authorities" to R.string.dns_authority,
        "additionals" to R.string.dns_additional)) {
        val records = reply.optJSONArray(key) ?: continue
        if (records.length() == 0) {
            if (key == "answers" && code == 0) item { Text(stringResource(R.string.inspect_empty)) }
            continue
        }
        item { Section(stringResource(label)) }
        items(records.length()) { index ->
            if (index > 0) PageCardGap()
            val record = records.getJSONObject(index)
            val number = record.optInt("rtype")
            val kind = dnsRecordTypes[number] ?: "TYPE$number"
            SelectionContainer {
                InspectRow(record.optString("data"),
                    "${record.optString("name")} · $kind · TTL ${record.optLong("ttl")}")
            }
        }
    }
}
