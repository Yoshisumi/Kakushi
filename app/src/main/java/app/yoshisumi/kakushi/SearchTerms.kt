package app.yoshisumi.kakushi

/** Compile one literal, whitespace-separated query per search, not per row.
 * All words must match, but each may be in a different displayed field. */
internal class SearchTerms(query: String) {
    private val terms = buildList {
        var start = 0
        for (i in 0..query.length) {
            if (i == query.length || query[i].isWhitespace() || query[i] == '\u0085') {
                if (i > start) add(query.substring(start, i))
                start = i + 1
            }
        }
    }
    val isEmpty get() = terms.isEmpty()

    fun matches(vararg fields: String) = terms.all { term -> fields.any { it.contains(term, true) } }

    // Avoid a temporary array per rule when searching large route tables.
    fun matches(first: String, second: String, third: String) = terms.all {
        first.contains(it, true) || second.contains(it, true) || third.contains(it, true)
    }
}
