package app.yoshisumi.kakushi

import android.content.Context
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import org.json.JSONObject

internal class InvalidExtraRule(val line: Int) : Exception()

// A small, portable subset. In particular no scripts, unbounded match-all
// redirects or resource definitions in a profile's local routing additions.
private val ruleTypes = setOf(
    "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX", "PROCESS-NAME", "PROCESS-PATH",
    "DST-PORT", "SRC-PORT", "NETWORK", "GEOSITE", "GEOIP", "IP-CIDR", "IP-CIDR6", "IP-ASN",
    "RULE-SET", "SRC-IP-CIDR",
)

internal fun extraRuleLines(text: String): List<String> {
    val rules = mutableListOf<String>()
    var bytes = 0
    text.lineSequence().forEachIndexed { index, line ->
        if (line.isBlank()) return@forEachIndexed
        val fields = line.split(',').map { it.trim() }
        val rule = fields.joinToString(",")
        bytes += rule.toByteArray().size + if (rules.isEmpty()) 0 else 1
        if (bytes > 65536 || rules.size >= 256 || rule.length > 1024 || rule.any(Char::isISOControl) ||
            fields.any(String::isBlank) || fields.first() !in ruleTypes || "://" in rule ||
            !(fields.size == 3 || fields.size == 4 && fields.last() == "no-resolve"))
            throw InvalidExtraRule(index + 1)
        rules += rule
    }
    return rules
}

internal fun extraRuleErrorLine(text: String, result: JSONObject): Int {
    if (result.optString("error") != "extra_rule") return 0
    val position = result.optInt("line")
    require(position in 1..256)
    return text.lineSequence().withIndex().filter { it.value.isNotBlank() }
        .elementAt(position - 1).index + 1
}

// A completed preview belongs to exactly one edit and configuration snapshot.
internal class ExtraRulePreview(
    val input: String, private val version: Long, private val overrides: JSONObject?,
    val summary: JSONObject? = null, val error: Int? = null, val line: Int = 0,
    private val routingVersion: Long = routingWrites.changes.value,
) {
    val canSave get() = line == 0 && (summary != null ||
        (input.isBlank() && error != null && error != R.string.p_changed))

    fun current() = version == ProfileStore.changes.value &&
        overrides === overrideQueue.snapshot.value && routingVersion == routingWrites.changes.value

    fun accepts(text: String) = canSave && input == text && current()
}

// Never place rule text in a saved-state Bundle. Retain the original revision
// with the draft so a rotation cannot rebase edits onto a changed profile.
internal class ProfileEffectsDraft : ViewModel() {
    var profile by mutableStateOf<ProfileInfo?>(null)
        private set
    private var generation = 0L
    val selectionChanged get() = generation != ProfileStore.selectionGeneration
    private var source = ""
    var rules by mutableStateOf("")
    val dirty get() = rules != source
    var error by mutableStateOf<Int?>(null)
    var confirming by mutableStateOf(false)
    var saving by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set

    fun loaded(current: ProfileInfo, initial: String, selection: Long = ProfileStore.selectionGeneration) {
        if (profile != null) return
        generation = selection
        source = initial
        rules = initial
        profile = current
    }

    fun requestBack(): Boolean {
        if (saving || confirming) return false
        if (!dirty) return true
        confirming = true
        return false
    }

    fun editable(state: Dashboard) = !saving && ProfileEditSession.available(state) &&
        (state.idle || profile?.active == true && !selectionChanged)

    fun save(app: Context, preview: ExtraRulePreview, state: Dashboard) {
        val current = profile ?: return
        if (!editable(state) || confirming || !dirty || !preview.accepts(rules)) return
        val edit = ProfileEditSession.capture(state) ?: return
        saving = true
        error = null
        viewModelScope.launch {
            try {
                // Core edits, overrides and connect share this queue. A source
                // update may also complete while waiting for the profile lock:
                // validate the preview inside the same transaction as the save.
                val owner = currentCoroutineContext()
                routingWrites.submit {
                    try {
                        app.profileStore().setExtraRules(current, extraRuleLines(preview.input), edit) {
                            owner.isActive && preview.current()
                        }
                    } catch (e: ProfileConflict) {
                        return@submit R.string.p_changed
                    } catch (e: ProfileBusy) {
                        return@submit R.string.p_disconnect
                    }
                    null
                }.await()?.let { error = it; return@launch }
                saved = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.p_failed }
            finally { if (!saved) saving = false }
        }
    }
}

class ProfileEffectsActivity : KakushiActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("profile") ?: return finish()
        val draft = ViewModelProvider(this)[ProfileEffectsDraft::class.java]
        setContent { KakushiTheme {
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) { Editor(id, draft) }
        } }
    }

    @Composable
    private fun Editor(id: String, draft: ProfileEffectsDraft) {
        val haptics = LocalHapticFeedback.current
        val profile = draft.profile
        val rules = draft.rules
        // Capture values now; delegated reads after JNI could tag an old result
        // with a newer configuration before recomposition cancels the effect.
        val version = ProfileStore.changes.collectAsState().value
        val overrides = overrideQueue.snapshot.collectAsState().value
        val routingVersion = routingWrites.changes.collectAsState().value
        val saving = draft.saving
        var preview by remember(profile, rules, version, overrides, routingVersion, saving) {
            mutableStateOf<ExtraRulePreview?>(null)
        }
        LaunchedEffect(id) {
            if (profile != null) return@LaunchedEffect
            try {
                val (current, initial, selection) = withContext(Dispatchers.IO) {
                    val store = profileStore()
                    store.snapshot {
                        val current = store.list().singleOrNull { it.id == id } ?: throw ProfileConflict()
                        Triple(current, store.extraRules(current).joinToString("\n"), ProfileStore.selectionGeneration)
                    }
                }
                draft.loaded(current, initial, selection)
            } catch (e: CancellationException) { throw e }
            catch (_: ProfileConflict) { draft.error = R.string.p_changed }
            catch (_: ProfileBusy) { draft.error = R.string.p_disconnect }
            catch (_: Exception) { draft.error = R.string.p_failed }
        }
        LaunchedEffect(profile, rules, version, overrides, routingVersion, saving) {
            if (profile == null || saving) return@LaunchedEffect
            fun failure(message: Int, line: Int = 0) =
                ExtraRulePreview(rules, version, overrides, error = message, line = line, routingVersion = routingVersion)
            preview = try {
                if (draft.dirty) delay(400)
                val result = withContext(compositeIO) {
                    previewProfile(profile, extraRuleLines(rules))
                }
                val line = extraRuleErrorLine(rules, result)
                when {
                    line > 0 -> failure(R.string.profile_extra_reference, line)
                    result.has("error") -> failure(when (val code = result.optString("error")) {
                        "overrides" -> R.string.ov_error
                        else -> serviceError(code)
                    })
                    else -> ExtraRulePreview(rules, version, overrides, summary = result, routingVersion = routingVersion)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: InvalidExtraRule) { ExtraRulePreview(rules, version, overrides, line = e.line, routingVersion = routingVersion) }
            catch (_: ProfileConflict) { failure(R.string.p_changed) }
            catch (_: ProfileBusy) { failure(R.string.p_disconnect) }
            catch (_: InvalidPreviewPlan) { failure(R.string.cp_invalid_plan) }
            catch (_: MissingCompositeSource) { failure(R.string.cp_missing_source) }
            catch (_: LinkageError) { failure(R.string.library_failed) }
            catch (_: Exception) { failure(if (profile.composited) R.string.cp_error else R.string.p_failed) }
        }
        val checked = preview
        val line = checked?.line ?: 0
        val writable = draft.editable(state)
        fun back() { if (draft.requestBack()) finish() }
        BackHandler(enabled = draft.dirty || draft.saving, onBack = ::back)
        if (draft.saved) LaunchedEffect(draft) { haptics.step(); finish() }
        Page(stringResource(R.string.profile_effects), back = ::back) {
            item {
                if (profile == null && draft.error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                draft.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                profile?.let {
                    Section(it.name)
                    OutlinedTextField(rules, { next ->
                        if (draft.editable(state) && next.length <= 65536) { draft.rules = next; draft.error = null }
                    }, Modifier.fillMaxWidth(), minLines = 4, maxLines = 12, readOnly = !writable,
                        label = { Text(stringResource(R.string.profile_extra)) },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        isError = line > 0,
                        supportingText = {
                            Text(when {
                                line > 0 -> stringResource(checked?.error ?: R.string.profile_extra_error, line)
                                state.running && draft.selectionChanged -> stringResource(R.string.p_changed)
                                state.running && !it.active -> stringResource(R.string.p_disconnect)
                                else -> stringResource(R.string.profile_extra_hint)
                            })
                        })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Button({ checked?.let { draft.save(applicationContext, it, state) } },
                            enabled = writable && draft.dirty && checked?.canSave == true) {
                            Text(stringResource(R.string.ov_save))
                        }
                    }
                }
            }
            if (profile != null && line == 0 && !saving) {
                item {
                    Section(stringResource(R.string.profile_effective))
                    val message = checked?.error
                    val value = checked?.summary
                    when {
                        message != null -> Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                        value != null -> ProfileSummaryRows(value)
                        else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }
        if (draft.confirming) {
            val motion = rememberDialogMotion { draft.confirming = false }
            KakushiAlertDialog(scrollBody = true,
                modifier = motion.modifier, onDismissRequest = { motion.close() },
                text = { motion.BackPreview(); Text(stringResource(R.string.discard_changes)) },
                confirmButton = { TextButton({ motion.close { finish() } }) { Text(stringResource(android.R.string.ok)) } },
                dismissButton = { TextButton({ motion.close() }) { Text(stringResource(android.R.string.cancel)) } },
            )
        }
    }
}

@Composable
private fun ProfileSummaryRows(value: JSONObject) {
    val yes = stringResource(R.string.ov_on)
    val no = stringResource(R.string.ov_off)
    val mode = when (value.optString("mode")) {
        "direct" -> R.string.direct
        "global" -> R.string.global
        else -> R.string.rule
    }
    val ports = listOf("mixed" to R.string.ov_mixed, "port" to R.string.ov_http, "socks" to R.string.ov_socks)
        .mapNotNull { (key, label) -> if (value.optInt(key) == 0) null else "${stringResource(label)} ${value.optInt(key)}" }
    GroupedRows {
        // SettingRow caps its subtitle at two lines. Keep variable-length
        // counts and port lists in the wrapping title for large font scales.
        val kernel = Kernel.entries.first { it.id == value.getString("kernel") }
        SettingRow(Icons.Rounded.Build, "${kernel.displayName} · ${stringResource(mode)}\n" +
            stringResource(R.string.profile_summary, value.optInt("nodes"), value.optInt("groups"),
                value.optInt("providers"), value.optInt("rules")), last = false)
        SettingRow(Icons.Rounded.Search, "DNS · ${value.optString("dns")}",
            "IPv6 · ${if (value.optBoolean("ipv6")) yes else no}", first = false, last = false)
        SettingRow(Icons.Rounded.Settings, stringResource(R.string.ov_sniffer),
            if (value.optBoolean("sniff")) yes else no, first = false, last = false)
        SettingRow(Icons.Rounded.Refresh, stringResource(R.string.ov_tcp),
            if (value.optBoolean("tcp")) yes else no, first = false, last = false)
        SettingRow(Icons.Rounded.DateRange, stringResource(R.string.ov_delay),
            if (value.optBoolean("delay")) yes else no, first = false, last = false)
        SettingRow(Icons.Rounded.Search, stringResource(R.string.ov_process),
            value.optString("process"), first = false, last = false)
        SettingRow(Icons.Rounded.Lock, stringResource(R.string.ov_ports) + "\n" +
            ports.joinToString(" · ").ifBlank { no }, first = false)
    }
}
