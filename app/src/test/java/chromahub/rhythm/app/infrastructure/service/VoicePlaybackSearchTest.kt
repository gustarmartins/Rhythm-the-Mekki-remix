/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class VoicePlaybackSearchTest {
    private fun row(id: String, title: String, artist: String, track: Int, disc: Int = 1) =
        SongEntity(id, title, artist, "Stage", "stage", 60_000, "content://music/$id", null,
            track, 2026, "Rock", 0, 0, null, null, null, null, null, disc)
    private val rows = listOf(row("2", "Água live", "Lia", 2), row("3", "Água", "Someone", 1, 2),
        row("1", "Água", "Lia", 1))
    private fun ids(search: VoiceSearch) = runBlocking {
        search.localMatches(rows) { if (it == "Road") listOf(rows[1], rows[0], rows[1]) else emptyList() }.map { it.id }
    }

    @Test fun songByArtistResolvesAccentsAndExactTitles() {
        assertEquals(listOf("1"), ids(VoiceSearch(VoiceFocus.SONG, "agua", artist = "Lia")))
        assertEquals(listOf("1"), ids(VoiceSearch(VoiceFocus.ANY, "agua by Lia")))
        assertEquals(listOf("1"), ids(VoiceSearch(VoiceFocus.ANY, "água da Lia")))
        assertEquals(listOf("1"), ids(VoiceSearch(VoiceFocus.ANY, "Lia agua")))
        assertEquals(emptyList<String>(), ids(VoiceSearch(VoiceFocus.SONG, "agua", artist = "nobody")))
    }
    @Test fun artistAndSpokenTitleMatchTaggedEditionsWithoutCrossingArtists() = runBlocking {
        val catalog = listOf(
            row("other", "The Game of Love", "Another artist", 1),
            row("mix", "The Game of Love (feat. Guest) - Radio Mix", "Santana", 2)
        )
        suspend fun result(query: String, rows: List<SongEntity> = catalog) =
            VoiceSearch.from(query, null).localMatches(rows) { emptyList() }.map { it.id }
        assertEquals(listOf("mix"), result("Play Santana The Game of Love on Rhythm."))
        assertEquals(listOf("mix"), result("The Game of Love Santana"))
        assertEquals(listOf("mix"), result("The Game of Love by Santana"))
        assertEquals(emptyList<String>(), result("Santana The Game of Lies"))
        val original = row("original", "The Game of Love", "Santana", 1)
        assertEquals(listOf("original"), result("Santana The Game of Love", catalog + original))
    }
    @Test fun albumsUseDiscAndTrackAndPlaylistsKeepTheirOccurrences() {
        assertEquals(listOf("1", "2", "3"), ids(VoiceSearch(VoiceFocus.ALBUM, "stage")))
        assertEquals(listOf("1", "2"), ids(VoiceSearch(VoiceFocus.ARTIST, "lia")))
        assertEquals(listOf("3", "2", "3"), ids(VoiceSearch(VoiceFocus.PLAYLIST, "Road")))
        assertEquals(listOf("1", "2", "3"), ids(VoiceSearch(VoiceFocus.GENRE, "rock")))
    }
    @Test fun unknownAndPunctuationAreMissesAndAnEmptyRequestCanStartMusic() {
        assertEquals(emptyList<String>(), ids(VoiceSearch(VoiceFocus.ANY, "no such track")))
        assertEquals(emptyList<String>(), ids(VoiceSearch(VoiceFocus.ANY, "!!!")))
        assertEquals(listOf("2"), ids(VoiceSearch(VoiceFocus.ANY, "")))
    }
}
