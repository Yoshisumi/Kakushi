package app.yoshisumi.kakushi

import org.json.JSONObject

internal class DependencyNotice(
    val title: String, val declaration: String, private val files: List<Pair<String, String>>,
) {
    fun blocks() = noticeBlocks(sequence {
        if (declaration.isNotBlank()) yield(declaration)
        for ((name, text) in files) {
            yield("")
            yield(name)
            yield("")
            yieldAll(text.lineSequence())
        }
    })
}

// Repeated upstream licenses share a single string. Break only the selected
// dependency's notices into bounded text layouts.
internal fun dependencyNotices(data: String): List<DependencyNotice> {
    val catalog = JSONObject(data)
    require(catalog.getInt("schema") == 1)
    val texts = catalog.getJSONObject("texts")
    val rows = catalog.getJSONArray("entries")
    val titles = mutableSetOf<String>()
    return List(rows.length()) { i ->
        val row = rows.getJSONObject(i)
        val title = row.getString("title")
        require(title.isNotBlank() && titles.add(title))
        val files = row.getJSONObject("files")
        DependencyNotice(title, row.getString("declaration"),
            files.keys().asSequence().sorted().map { it to texts.getString(files.getString(it)) }.toList())
    }
}
