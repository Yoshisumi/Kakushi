package app.yoshisumi.kakushi

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenSourceTest {
    @Test fun everyBundledDependencyIsSearchableAndProducesReadableBlocks() {
        val path = System.getProperty("kakushi.noticeCatalog") ?: "docs/dependency-notices.json"
        val rows = dependencyNotices(File(path).readText())
        assertEquals(457, rows.size)
        assertTrue(rows.any { it.title == "Rust · rquickjs-core 0.15.0" })
        assertTrue(rows.any { it.title == "Android · androidx.tv:tv-material 1.1.0" })
        assertFalse(rows.any { it.title.contains("mihomo", ignoreCase = true) })
        assertTrue(rows.any { it.title == "Go · gopkg.in/yaml.v3 v3.0.1" })
        val query = SearchTerms("ZXing apache")
        assertTrue(rows.single { query.matches(it.title, it.declaration) }.title.contains("com.google.zxing:core"))
        for (entry in rows) {
            val blocks = entry.blocks()
            assertTrue(entry.title, blocks.isNotEmpty())
            assertTrue(entry.title, blocks.all { it.length in 1..900 && !it.last().isHighSurrogate() })
        }
    }

    @Test fun catalogRejectsUnresolvedNoticesAndDuplicateReaderKeys() {
        val entry = """{"title":"Example","declaration":"MIT","files":{"COPYING":"id"}}"""
        fun read(rows: String, texts: String) =
            dependencyNotices("""{"schema":1,"entries":[$rows],"texts":{$texts}}""")
        val text = """"id":"<no markup>""""
        assertEquals(listOf("MIT", "COPYING", "<no markup>"), read(entry, text).single().blocks())
        assertThrows(org.json.JSONException::class.java) { read(entry, "") }
        assertThrows(IllegalArgumentException::class.java) { read("$entry,$entry", text) }
    }

    @Test fun preservesLiteralMarkupAndIndentation() {
        val markup = "[source](https://example.org) <script>alert(1)</script>"
        val blocks = noticeBlocks(sequenceOf("", "  GPL", "line two", " ", markup, ""))
        assertEquals(listOf("  GPL\nline two", markup), blocks)
        assertTrue(noticeBlocks(sequenceOf("", "\t")).isEmpty())
    }

    @Test fun boundsParagraphsAndKeepsSurrogatePairsTogether() {
        val longLine = "a".repeat(899) + "\uD840\uDC00" + "b".repeat(1800)
        val blocks = noticeBlocks(sequenceOf(longLine))
        assertEquals(longLine, blocks.joinToString(""))
        assertTrue(blocks.all { it.length in 1..900 && !it.last().isHighSurrogate() })
        val lines = List(100) { "x".repeat(78) }
        val paragraphs = noticeBlocks(lines.asSequence())
        assertTrue(paragraphs.all { it.length <= 900 })
        assertEquals(lines, paragraphs.flatMap { it.lines() })
    }
}
