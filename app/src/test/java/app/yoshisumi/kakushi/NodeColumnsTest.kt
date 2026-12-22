package app.yoshisumi.kakushi

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class NodeColumnsTest {
    @Test fun onlyLegacyCompactDefaultsToTwoColumns() {
        assertEquals(1, readNodeColumns(emptyMap<String, Any>()))
        assertEquals(1, readNodeColumns(mapOf("compactNodes" to false)))
        assertEquals(1, readNodeColumns(mapOf("compactNodes" to "true")))
        assertEquals(2, readNodeColumns(mapOf("compactNodes" to true)))
    }

    @Test fun explicitColumnCountWinsAndInvalidValuesResetToOne() {
        for (count in 1..3) {
            assertEquals(count, readNodeColumns(mapOf("compactNodes" to true, "nodeColumns" to count)))
        }
        for (invalid in listOf(0, -1, 4, "2", 3L, true)) {
            assertEquals(1, readNodeColumns(mapOf("nodeColumns" to invalid, "compactNodes" to true)))
        }
    }

    @Test fun eachTapUpdatesTheCurrentCountAndPersistsItAcrossReopens() {
        val values = mutableMapOf<String, Any>("compactNodes" to true)
        val pending = mutableMapOf<String, Int>()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putInt" -> {
                    pending[args[0] as String] = args[1] as Int
                    proxy
                }
                "apply" -> {
                    values.putAll(pending)
                    pending.clear()
                }
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, _ ->
            when (method.name) {
                "getAll" -> values.toMap()
                "edit" -> editor
                else -> error(method.name)
            }
        } as SharedPreferences
        val state = NodePreferences(prefs)
        assertEquals(2, state.columns)
        for (expected in listOf(3, 1, 2, 3)) {
            state.cycleColumns()
            assertEquals(expected, state.columns)
            assertEquals(expected, values["nodeColumns"])
            assertEquals(expected, NodePreferences(prefs).columns)
        }
        values["nodeColumns"] = 1
        state.reload()
        assertEquals(1, state.columns)
    }

    @Test fun iconLabelAndMenuTitleDescribeTheCurrentCount() {
        val counts = 1..3
        assertEquals(
            listOf(R.drawable.node_columns_1, R.drawable.node_columns_2, R.drawable.node_columns_3),
            counts.map(::nodeColumnsIcon)
        )
        assertEquals(
            listOf(R.string.node_columns_1_label, R.string.node_columns_2_label, R.string.node_columns_3_label),
            counts.map(::nodeColumnsLabel)
        )
        assertEquals(
            listOf(R.string.node_columns_1, R.string.node_columns_2, R.string.node_columns_3),
            counts.map(::nodeColumnsTitle)
        )
    }
}
