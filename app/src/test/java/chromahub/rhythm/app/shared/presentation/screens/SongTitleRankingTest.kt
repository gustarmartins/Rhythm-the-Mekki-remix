package chromahub.rhythm.app.shared.presentation.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class SongTitleRankingTest {
    @Test fun exactTitleLeadsThePreviewAndMetadataMatchesAreRetained() {
        val input = listOf("Life’s What You Make It", "You’re My Heart", "We Talk Talk", "Talk Talk (Remix)", "Talk talk")
        assertEquals(
            listOf("Talk talk", "Talk Talk (Remix)", "We Talk Talk", "Life’s What You Make It", "You’re My Heart"),
            rankSongTitles(input, " TALK   TALK ") { it }
        )
    }

    @Test fun mixedSourcesKeepDistinctEditionsAndPreserveTies() {
        val input = listOf("Brave" to "TWICE", "Talk talk" to "local", "Talk Talk" to "streaming")
        assertEquals(listOf(input[1], input[2], input[0]), rankSongTitles(input, "talk talk") { it.first })
        assertEquals(input, rankSongTitles(input, "twice brave") { it.first })
    }
}
