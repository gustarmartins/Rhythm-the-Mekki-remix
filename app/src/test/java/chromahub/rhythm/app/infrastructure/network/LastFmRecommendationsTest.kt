/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

class LastFmRecommendationsTest {
    private val response = """{"similarartists":{"artist":[{"name":"Björk","match":"0.9"},{"name":"CHVRCHES","match":"0.7"}]}}"""
    private fun parsed(value: String = response) = JsonParser.parseString(value).asJsonObject

    private open class FakeLastFmApi : LastFmApi {
        override suspend fun similarArtists(key: String, artist: String): JsonObject = JsonObject()
        override suspend fun similarTracks(key: String, artist: String, track: String): JsonObject = JsonObject()
        override suspend fun trackTopTags(key: String, artist: String, track: String): JsonObject = JsonObject()
        override suspend fun artistTopTags(key: String, artist: String): JsonObject = JsonObject()
        override suspend fun tagTopArtists(key: String, tag: String): JsonObject = JsonObject()
        override suspend fun tagTopTracks(key: String, tag: String): JsonObject = JsonObject()
        override suspend fun userTopArtists(key: String, user: String, period: String): JsonObject = JsonObject()
        override suspend fun userTopTracks(key: String, user: String, period: String): JsonObject = JsonObject()
        override suspend fun userLovedTracks(key: String, user: String): JsonObject = JsonObject()
    }

    @Test fun officialLookupEncodesArtistAndUsesCachedNormalizedResults() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body(response).build())
            val client = OkHttpClient()
            try {
                val api = Retrofit.Builder().baseUrl(server.url("/"))
                    .client(client).addConverterFactory(GsonConverterFactory.create()).build().create(LastFmApi::class.java)
                val recommendations = LastFmRecommendations(api)
                val expected = setOf("björk", "chvrches")
                assertEquals(expected, recommendations.similarArtists("test-key", "Florence + The Machine"))
                assertEquals(expected, recommendations.similarArtists("test-key", "  FLORENCE + The Machine "))
                val request = server.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("GET", request.method)
                assertEquals("artist.getSimilar", request.url.queryParameter("method"))
                assertEquals("Florence + The Machine", request.url.queryParameter("artist"))
                assertEquals("test-key", request.url.queryParameter("api_key"))
                assertEquals(1, server.requestCount)
            } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun blankKeyOrUnknownArtistNeverMakesARequest() = runBlocking {
        var calls = 0
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String): JsonObject {
                calls++
                return parsed()
            }
        })
        assertTrue(recommendations.similarArtists("", "Artist").isEmpty())
        assertTrue(recommendations.similarArtists("key", "<unknown>").isEmpty())
        assertTrue(recommendations.similarArtists("key", "  ").isEmpty())
        assertEquals(0, calls)
    }

    @Test fun apiErrorsBackOffInsteadOfRetryingOnEveryTransition() = runBlocking {
        var time = 10_000L
        var calls = 0
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String): JsonObject {
                calls++
                return parsed("""{"error":29,"message":"Rate limit exceeded"}""")
            }
        }, now = { time })
        assertTrue(recommendations.similarArtists("key", "Artist").isEmpty())
        time += 3_000
        assertTrue(recommendations.similarArtists("key", "Artist").isEmpty())
        assertEquals(1, calls)
        time += 15 * 60_000
        recommendations.similarArtists("key", "Artist")
        assertEquals(2, calls)
    }

    @Test fun successfulCacheExpiresAndRapidNewSeedsAreThrottled() = runBlocking {
        var time = 10_000L
        var calls = 0
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String): JsonObject {
                calls++
                return parsed()
            }
        }, now = { time })
        assertEquals(2, recommendations.similarArtists("key", "Artist").size)
        assertTrue(recommendations.similarArtists("key", "Another artist").isEmpty())
        time += 2_000
        assertEquals(2, recommendations.similarArtists("key", "Another artist").size)
        time += 24 * 60 * 60_000L
        assertEquals(2, recommendations.similarArtists("key", "Artist").size)
        assertEquals(3, calls)
    }

    @Test fun networkFailureAndMalformedResponseLeaveLocalSelectionAvailable() = runBlocking {
        val failing = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String): JsonObject = throw java.io.IOException("offline")
        })
        assertTrue(failing.similarArtists("key", "Artist").isEmpty())
        val malformed = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String) = parsed("""{"similarartists":"bad"}""")
        })
        assertTrue(malformed.similarArtists("key", "Artist").isEmpty())
    }

    @Test fun cancellationDoesNotCommitAStaleRecommendation() = runBlocking {
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String): JsonObject = throw CancellationException()
        })
        try {
            recommendations.similarArtists("key", "Artist")
            fail("Cancellation must propagate to the replaced queue job")
        } catch (_: CancellationException) { }
    }

    @Test fun smartSignalsCombineTrackArtistThemeTagsAndUserTasteAndHandleSingleObjects() = runBlocking {
        var time = 10_000L
        var userCalls = 0
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarArtists(key: String, artist: String) = parsed(
                """{"similarartists":{"artist":{"name":"BLACKPINK","match":0.95}}}"""
            )
            override suspend fun similarTracks(key: String, artist: String, track: String) = parsed(
                """{"similartracks":{"track":[{"name":"SOLO (2024 Remaster)","artist":{"name":"JENNIE"},"match":"0.9"},{"name":"Drama","artist":{"name":"aespa"},"match":0.72}]}}"""
            )
            override suspend fun trackTopTags(key: String, artist: String, track: String) = parsed(
                """{"toptags":{"tag":[{"name":"seen live","count":100},{"name":"video game","count":90},{"name":"pop","count":80}]}}"""
            )
            override suspend fun artistTopTags(key: String, artist: String) = parsed(
                """{"toptags":{"tag":[{"name":"k-pop","count":100},{"name":"korean","count":70}]}}"""
            )
            override suspend fun tagTopArtists(key: String, tag: String) = parsed(
                if (tag == "video game") """{"topartists":{"artist":[{"name":"Riot Games"}]}}"""
                else """{"topartists":{"artist":[{"name":"NewJeans"},{"name":"IVE"}]}}"""
            )
            override suspend fun tagTopTracks(key: String, tag: String) = parsed(
                if (tag == "video game") """{"tracks":{"track":[{"name":"GODS","artist":{"name":"NewJeans"}}]}}"""
                else """{"tracks":{"track":[{"name":"Super Shy","artist":{"name":"NewJeans"}}]}}"""
            )
            override suspend fun userTopArtists(key: String, user: String, period: String): JsonObject {
                userCalls++
                return parsed("""{"topartists":{"artist":[{"name":"Daft Punk"},{"name":"aespa"}]}}""")
            }
            override suspend fun userTopTracks(key: String, user: String, period: String) = parsed(
                """{"toptracks":{"track":[{"name":"One More Time","artist":{"name":"Daft Punk"}}]}}"""
            )
            override suspend fun userLovedTracks(key: String, user: String) = parsed(
                """{"lovedtracks":{"track":{"name":"Whiplash","artist":{"name":"aespa"}}}}"""
            )
        }, now = { time }, pause = { time += it })

        val signals = recommendations.recommendationSignals(
            key = "valid-key",
            artist = "JENNIE",
            title = "Power Trip",
            artistNames = listOf("JENNIE"),
            username = "mekki",
            mode = "SMART"
        )
        assertEquals(0.95, signals.similarArtists["blackpink"] ?: 0.0, 0.001)
        assertEquals(0.9, signals.similarTracks["jennie" to "solo"] ?: 0.0, 0.001)
        assertEquals(0.72, signals.similarTracks["aespa" to "drama"] ?: 0.0, 0.001)
        assertTrue("kpop" in signals.tagKeys)
        assertTrue("videogame" in signals.tagKeys)
        assertFalse("seenlive" in signals.tagKeys)
        assertTrue("riot games" in signals.tagArtists)
        assertTrue("newjeans" in signals.tagArtists)
        assertTrue(("newjeans" to "gods") in signals.tagTracks)
        assertTrue("daft punk" in signals.topUserArtists)
        assertTrue(("daft punk" to "one more time") in signals.topUserTracks)
        assertTrue(("aespa" to "whiplash") in signals.topUserTracks)
        assertEquals(2, userCalls) // overall + 3month fetched once
        assertTrue(recommendations.lastStatus.value!!.contains("@mekki"))
        assertFalse(recommendations.lastStatus.value!!.contains("valid-key"))

        // Second seed reuses cached user taste with zero extra user calls.
        recommendations.recommendationSignals("valid-key", "BLACKPINK", "Pink Venom", listOf("BLACKPINK"), "mekki", "SMART")
        assertEquals(2, userCalls)
    }

    @Test fun slowConnectionKeepsLookupsThatAlreadyArrived() = runBlocking {
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarTracks(key: String, artist: String, track: String) = parsed(
                """{"similartracks":{"track":[{"name":"Next","artist":{"name":"Near"},"match":0.8}]}}""")
            override suspend fun similarArtists(key: String, artist: String) = parsed(
                """{"similarartists":{"artist":[{"name":"Near","match":0.9}]}}""")
            override suspend fun trackTopTags(key: String, artist: String, track: String): JsonObject =
                kotlinx.coroutines.awaitCancellation()
        }, now = { 0L }, pause = {}, budgetMs = 200L)
        val signals = recommendations.recommendationSignals("key", "Seed", "Song", username = "someone")
        assertEquals(0.8, signals.similarTracks["near" to "next"] ?: 0.0, 0.001)
        assertEquals(0.9, signals.similarArtists["near"] ?: 0.0, 0.001)
        assertTrue(recommendations.lastStatus.value!!.startsWith("Active"))
    }

    @Test fun currentSongIsLookedUpBeforePersonalTaste() = runBlocking {
        val order = mutableListOf<String>()
        LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarTracks(key: String, artist: String, track: String) =
                JsonObject().also { order += "song" }
            override suspend fun userTopArtists(key: String, user: String, period: String) =
                JsonObject().also { order += "taste" }
        }, now = { 0L }, pause = {}).recommendationSignals("key", "Seed", "Song", username = "someone")
        assertEquals("song", order.first())
        assertTrue("taste" in order)
    }

    @Test fun droppedConnectionIsNotRememberedAsNoMatches() = runBlocking {
        var calls = 0
        val recommendations = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun similarTracks(key: String, artist: String, track: String): JsonObject {
                if (++calls == 1) throw java.io.IOException("offline")
                return parsed("""{"similartracks":{"track":[{"name":"Next","artist":{"name":"Near"},"match":0.8}]}}""")
            }
        }, now = { 0L }, pause = {})
        assertTrue(recommendations.recommendationSignals("key", "Seed", "Song").similarTracks.isEmpty())
        assertEquals(1, recommendations.recommendationSignals("key", "Seed", "Song").similarTracks.size)
    }

    @Test fun verifyCredentialsNeverExposesKeyInErrorsOrSuccess() = runBlocking {
        val failing = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun userTopArtists(key: String, user: String, period: String) =
                parsed("""{"error":10,"message":"Invalid API key api_key=super-secret"}""")
        })
        val error = failing.verifyCredentials("super-secret", "mekki")
        assertTrue(error.isFailure)
        assertFalse(error.exceptionOrNull()!!.message!!.contains("super-secret"))

        val ok = LastFmRecommendations(object : FakeLastFmApi() {
            override suspend fun userTopArtists(key: String, user: String, period: String) =
                parsed("""{"topartists":{"artist":[{"name":"BLACKPINK"},{"name":"aespa"}]}}""")
        })
        val success = ok.verifyCredentials("super-secret", "mekki")
        assertTrue(success.isSuccess)
        assertTrue(success.getOrThrow().contains("@mekki"))
        assertFalse(success.getOrThrow().contains("super-secret"))
    }
}
