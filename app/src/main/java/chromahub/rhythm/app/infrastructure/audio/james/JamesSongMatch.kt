// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import java.text.Normalizer
import java.util.Locale

internal data class JamesSong(val title: String, val artist: String, val genre: String)
internal object JamesSongMatch {
    private val marks = Regex("\\p{M}+")
    private val punctuation = Regex("[^a-z0-9]+")
    private fun words(text: String) = punctuation.replace(
        marks.replace(Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD), ""), " ").trim()
    private val group = Regex("^(?:[0-9]+ )?(qcy h3|c3|citroen c3|kicks|nissan kicks|jbl)(?: |$)")
    private val anc = Regex("\\banc (on|off)\\b")
    private fun human(name: String) = words(name.substringBefore(" / ").replace(Regex(" \\[[a-z0-9-]+]$"), ""))
    private fun family(text: String) = group.find(text)?.groupValues?.get(1)?.removePrefix("citroen ")?.removePrefix("nissan ")
    fun choose(base: String, names: List<String>, song: JamesSong): String? {
        val anchor = human(base)
        val device = family(anchor) ?: return null
        val mode = anc.find(anchor)?.value
        fun usable(value: String) = words(value).takeIf { it.length >= 2 && it !in setOf("unknown", "unknown artist", "various artists", "none") }
        val artist = usable(song.artist)
        val title = usable(song.title)
        val genres = song.genre.split(';','/',',').mapNotNull(::usable)
        var best: String? = null
        var highest = 0
        var tied = false
        for (name in names) {
            val text = human(name)
            if (family(text) != device || anc.find(text)?.value != mode || "archive" in text) continue
            val description = " " + text.substringAfter(group.find(text)!!.value).trim() + " "
            val hasArtist = artist != null && " $artist " in description
            val hasTitle = title != null && " $title " in description
            val score = when {
                hasArtist && hasTitle -> 4
                hasArtist -> 3
                hasTitle && title!!.contains(' ') -> 2
                genres.any { " $it " in description } -> 1
                else -> 0
            }
            if (score > highest) { highest = score; best = name; tied = false }
            else if (score > 0 && score == highest) tied = true
        }
        return best.takeIf { !tied && highest > 0 && human(it.orEmpty()) != anchor }
    }
}
