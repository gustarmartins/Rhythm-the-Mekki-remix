package chromahub.rhythm.app.shared.presentation.screens

private val titleWhitespace = Regex("\\s+")

/** Rank an already matched result set; preserve the source order inside each tier. */
internal fun <T> rankSongTitles(items: List<T>, query: String, title: (T) -> String): List<T> {
    val phrase = query.trim().replace(titleWhitespace, " ")
    if (phrase.isEmpty() || items.size < 2) return items
    val tiers = List(4) { mutableListOf<T>() }
    for (item in items) {
        val name = title(item).trim().replace(titleWhitespace, " ")
        val tier = when {
            name.equals(phrase, ignoreCase = true) -> 0
            name.startsWith(phrase, ignoreCase = true) -> 1
            name.contains(phrase, ignoreCase = true) -> 2
            else -> 3
        }
        tiers[tier].add(item)
    }
    return tiers.flatten()
}
