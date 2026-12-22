package app.yoshisumi.kakushi

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

private const val COLUMNS = "nodeColumns"
private const val LEGACY_COMPACT = "compactNodes"
private const val HIDE = "hideFailedNodes"
private const val ORDER = "nodeOrder"

internal fun readNodeColumns(values: Map<String, *>): Int {
    if (COLUMNS !in values) return if (values[LEGACY_COMPACT] == true) 2 else 1
    return (values[COLUMNS] as? Int)?.takeIf { it in 1..3 } ?: 1
}

internal fun nodeColumnsIcon(columns: Int): Int = when (columns) {
    2 -> R.drawable.node_columns_2
    3 -> R.drawable.node_columns_3
    else -> R.drawable.node_columns_1
}

internal fun nodeColumnsLabel(columns: Int): Int = when (columns) {
    2 -> R.string.node_columns_2_label
    3 -> R.string.node_columns_3_label
    else -> R.string.node_columns_1_label
}

internal fun nodeColumnsTitle(columns: Int): Int = when (columns) {
    2 -> R.string.node_columns_2
    3 -> R.string.node_columns_3
    else -> R.string.node_columns_1
}

internal class NodePreferences(private val prefs: SharedPreferences) {
    var columns by mutableIntStateOf(1)
        private set
    var hideFailed by mutableStateOf(false)
        private set
    var order by mutableStateOf(NodeOrder.Original)
        private set

    init { reload() }

    fun reload() {
        val values = prefs.all
        columns = readNodeColumns(values)
        hideFailed = values[HIDE] as? Boolean ?: false
        order = NodeOrder.from(values[ORDER] as? String)
    }

    fun cycleColumns() {
        columns = columns % 3 + 1
        prefs.edit { putInt(COLUMNS, columns) }
    }

    fun toggleFailed() = prefs.edit { putBoolean(HIDE, !hideFailed) }
    fun sortBy(value: NodeOrder) = prefs.edit { putString(ORDER, value.value) }
}

@Composable
internal fun rememberNodePreferences(): NodePreferences {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("appearance", Context.MODE_PRIVATE) }
    val state = remember(prefs) { NodePreferences(prefs) }
    DisposableEffect(state) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                null, COLUMNS, LEGACY_COMPACT, HIDE, ORDER -> state.reload()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        state.reload()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return state
}
