/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.network

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

// Top level, so the nested fakes can use them too.
private fun obj(json: String): JsonObject = JsonParser.parseString(json).asJsonObject
private fun arr(json: String): JsonArray = JsonParser.parseString(json).asJsonArray

class OpenMusicRecommendationsTest {
    private open class FakeLbApi : ListenBrainzApi {
        override suspend fun userTopArtists(user: String, range: String, count: Int) = obj("""{"payload":{"artists":[]}}""")
        override suspend fun userTopRecordings(user: String, range: String, count: Int) = obj("""{"payload":{"recordings":[]}}""")
        override suspend fun userLovedTracks(user: String) = obj("""{"feedback":[]}""")
    }

    private open class FakeLabsApi : ListenBrainzLabsApi {
        override suspend fun similarArtists(artistMbid: String, algorithm: String) = JsonArray()
    }

    private open class FakeDeezerApi : DeezerRecommendationApi {
        override suspend fun searchArtists(query: String, limit: Int) = obj("""{"data":[]}""")
        override suspend fun searchTracks(query: String, limit: Int) = obj("""{"data":[]}""")
        override suspend fun relatedArtists(id: Long, limit: Int) = obj("""{"data":[]}""")
        override suspend fun artistRadio(id: Long, limit: Int) = obj("""{"data":[]}""")
        override suspend fun artistTopTracks(id: Long, limit: Int) = obj("""{"data":[]}""")
        override suspend fun album(id: Long) = obj("""{"genres":{"data":[]}}""")
    }

    @Test fun deezerAndListenBrainzCombineRelatedArtistsRadioGenresTasteAndLabs() = runBlocking {
        var time = 10_000L
        var labsCalledWith: String? = null
        var userCalls = 0
        val open = OpenMusicRecommendations(
            listenBrainz = object : FakeLbApi() {
                override suspend fun userTopArtists(user: String, range: String, count: Int): JsonObject {
                    userCalls++
                    return obj(
                        """{"payload":{"artists":[
                            {"artist_name":"JENNIE","artist_mbid":"mbid-jennie","listen_count":400},
                            {"artist_name":"Daft Punk","artist_mbid":"mbid-daft","listen_count":250}
                        ]}}"""
                    )
                }
                override suspend fun userTopRecordings(user: String, range: String, count: Int) = obj(
                    """{"payload":{"recordings":[
                        {"artist_name":"Daft Punk","track_name":"One More Time (2024 Remaster)","artist_mbids":["mbid-daft"]}
                    ]}}"""
                )
                override suspend fun userLovedTracks(user: String) = obj(
                    """{"feedback":[
                        {"track_metadata":{"artist_name":"aespa","track_name":"Whiplash","mbid_mapping":{"artist_mbids":["mbid-aespa"]}}}
                    ]}"""
                )
            },
            listenBrainzLabs = object : FakeLabsApi() {
                override suspend fun similarArtists(artistMbid: String, algorithm: String): JsonArray {
                    labsCalledWith = artistMbid
                    return arr("""[{"name":"LE SSERAFIM","score":100},{"name":"IVE","score":50}]""")
                }
            },
            deezer = object : FakeDeezerApi() {
                override suspend fun searchTracks(query: String, limit: Int) = obj(
                    """{"data":[{"title":"Power Trip","artist":{"id":1228100,"name":"JENNIE"},"album":{"id":1119883012}}]}"""
                )
                override suspend fun album(id: Long) = obj(
                    """{"genres":{"data":[{"id":173,"name":"Films/Games"},{"id":174,"name":"Film Scores"}]}}"""
                )
                override suspend fun relatedArtists(id: Long, limit: Int): JsonObject {
                    assertEquals(1228100L, id)
                    return obj("""{"data":[{"name":"BLACKPINK"},{"name":"aespa"}]}""")
                }
                override suspend fun artistRadio(id: Long, limit: Int) = obj(
                    """{"data":[{"title":"Super Shy","artist":{"name":"NewJeans"}}]}"""
                )
            },
            now = { time },
            pause = { time += it }
        )

        val signals = open.recommendationSignals(
            artist = "JENNIE",
            title = "Power Trip",
            artistNames = listOf("JENNIE"),
            listenBrainzUsername = "@mekki",
            useDeezer = true,
            mode = "SMART"
        )
        assertEquals("mbid-jennie", labsCalledWith)
        assertTrue("blackpink" in signals.similarArtists)
        assertTrue("aespa" in signals.similarArtists)
        assertTrue("le sserafim" in signals.similarArtists)
        assertTrue("ive" in signals.similarArtists)
        assertTrue(("newjeans" to "super shy") in signals.similarTracks)
        assertTrue("filmsgames" in signals.tagKeys)
        assertTrue("games" in signals.tagKeys)
        assertTrue("filmscores" in signals.tagKeys)
        assertTrue("daft punk" in signals.topUserArtists)
        assertTrue(("daft punk" to "one more time") in signals.topUserTracks)
        assertTrue(("aespa" to "whiplash") in signals.topUserTracks)
        assertEquals(2, userCalls)
        assertTrue(open.lastStatus.value!!.contains("ListenBrainz"))
        assertTrue(open.lastStatus.value!!.contains("Deezer"))

        // Second lookup reuses cached ListenBrainz user taste without re-fetching.
        open.recommendationSignals("JENNIE", "Power Trip", listOf("JENNIE"), "mekki", true, "SMART")
        assertEquals(2, userCalls)
    }

    @Test fun deezerExactArtistBeatsHigherFanPartialNameMatch() {
        val open = OpenMusicRecommendations(FakeLbApi(), FakeLabsApi(), FakeDeezerApi())
        val candidates = arr(
            """[
                {"id":999,"name":"Jennie Something","nb_fan":900000},
                {"id":1228100,"name":"JENNIE","nb_fan":500000}
            ]"""
        )
        assertEquals(1228100L, open.pickBestDeezerArtistId(candidates, "jennie"))
    }

    @Test fun droppedConnectionIsNotCachedAsEmptyResult() = runBlocking {
        var attempts = 0
        val open = OpenMusicRecommendations(
            listenBrainz = FakeLbApi(),
            listenBrainzLabs = FakeLabsApi(),
            deezer = object : FakeDeezerApi() {
                override suspend fun searchArtists(query: String, limit: Int): JsonObject {
                    attempts++
                    if (attempts == 1) throw IOException("offline")
                    return obj("""{"data":[{"id":1228100,"name":"JENNIE","nb_fan":100}]}""")
                }
                override suspend fun relatedArtists(id: Long, limit: Int) =
                    obj("""{"data":[{"name":"BLACKPINK"}]}""")
            },
            now = { 10_000L },
            pause = {}
        )
        val first = open.recommendationSignals("JENNIE", "", listOf("JENNIE"), "", true, "ARTIST_FIRST")
        assertTrue(first.isEmpty)
        val second = open.recommendationSignals("JENNIE", "", listOf("JENNIE"), "", true, "ARTIST_FIRST")
        assertTrue("blackpink" in second.similarArtists)
        assertEquals(2, attempts)
    }

    @Test fun mergeSignalsCombinesMaxWeightsAndUnionsTags() {
        val open = LastFmRecommendationSignals(
            similarArtists = mapOf("blackpink" to 0.7, "aespa" to 0.8),
            tagKeys = setOf("games")
        )
        val lfm = LastFmRecommendationSignals(
            similarArtists = mapOf("blackpink" to 0.95, "ive" to 0.6),
            tagKeys = setOf("kpop")
        )
        val merged = mergeRecommendationSignals(open, lfm)
        assertEquals(0.95, merged.similarArtists["blackpink"] ?: 0.0, 0.001)
        assertEquals(0.8, merged.similarArtists["aespa"] ?: 0.0, 0.001)
        assertEquals(0.6, merged.similarArtists["ive"] ?: 0.0, 0.001)
        assertEquals(setOf("games", "kpop"), merged.tagKeys)
    }
}
