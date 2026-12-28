/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.network

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query

internal interface ListenBrainzApi {
    @GET("1/stats/user/{user}/artists")
    suspend fun userTopArtists(
        @Path("user") user: String,
        @Query("range") range: String = "all_time",
        @Query("count") count: Int = 100
    ): JsonObject

    @GET("1/stats/user/{user}/recordings")
    suspend fun userTopRecordings(
        @Path("user") user: String,
        @Query("range") range: String = "all_time",
        @Query("count") count: Int = 100
    ): JsonObject

    @GET("1/feedback/user/{user}/get-feedback?score=1&count=100&metadata=true")
    suspend fun userLovedTracks(@Path("user") user: String): JsonObject
}

internal interface ListenBrainzLabsApi {
    @GET("similar-artists/json")
    suspend fun similarArtists(
        @Query("artist_mbids") artistMbid: String,
        @Query("algorithm") algorithm: String = DEFAULT_SIMILAR_ARTISTS_ALGO
    ): JsonArray

    companion object {
        const val DEFAULT_SIMILAR_ARTISTS_ALGO =
            "session_based_days_9000_session_300_contribution_5_threshold_15_limit_50_skip_30"
    }
}

internal interface DeezerRecommendationApi {
    @GET("search/artist")
    suspend fun searchArtists(
        @Query("q") query: String,
        @Query("limit") limit: Int = 5
    ): JsonObject

    @GET("search/track")
    suspend fun searchTracks(
        @Query("q") query: String,
        @Query("limit") limit: Int = 5
    ): JsonObject

    @GET("artist/{id}/related")
    suspend fun relatedArtists(
        @Path("id") id: Long,
        @Query("limit") limit: Int = 50
    ): JsonObject

    @GET("artist/{id}/radio")
    suspend fun artistRadio(
        @Path("id") id: Long,
        @Query("limit") limit: Int = 50
    ): JsonObject

    @GET("artist/{id}/top")
    suspend fun artistTopTracks(
        @Path("id") id: Long,
        @Query("limit") limit: Int = 25
    ): JsonObject

    @GET("album/{id}")
    suspend fun album(@Path("id") id: Long): JsonObject
}

internal data class ListenBrainzUserTaste(
    val topArtists: Map<String, Double> = emptyMap(),
    val topTracks: Map<Pair<String, String>, Double> = emptyMap(),
    val artistMbids: Map<String, String> = emptyMap()
) {
    val isEmpty: Boolean get() = topArtists.isEmpty() && topTracks.isEmpty()
}

internal fun mergeRecommendationSignals(
    primary: LastFmRecommendationSignals?,
    secondary: LastFmRecommendationSignals?
): LastFmRecommendationSignals {
    if (primary == null || primary.isEmpty) return secondary ?: LastFmRecommendationSignals()
    if (secondary == null || secondary.isEmpty) return primary
    fun mergeArtistMap(a: Map<String, Double>, b: Map<String, Double>): Map<String, Double> =
        LinkedHashMap<String, Double>(a).apply {
            for ((k, v) in b) put(k, max(get(k) ?: 0.0, v))
        }
    fun mergeTrackMap(
        a: Map<Pair<String, String>, Double>,
        b: Map<Pair<String, String>, Double>
    ): Map<Pair<String, String>, Double> =
        LinkedHashMap<Pair<String, String>, Double>(a).apply {
            for ((k, v) in b) put(k, max(get(k) ?: 0.0, v))
        }
    return LastFmRecommendationSignals(
        similarTracks = mergeTrackMap(primary.similarTracks, secondary.similarTracks),
        similarArtists = mergeArtistMap(primary.similarArtists, secondary.similarArtists),
        tagKeys = primary.tagKeys + secondary.tagKeys,
        tagArtists = mergeArtistMap(primary.tagArtists, secondary.tagArtists),
        tagTracks = mergeTrackMap(primary.tagTracks, secondary.tagTracks),
        topUserArtists = mergeArtistMap(primary.topUserArtists, secondary.topUserArtists),
        topUserTracks = mergeTrackMap(primary.topUserTracks, secondary.topUserTracks),
        seedArtists = primary.seedArtists + secondary.seedArtists
    )
}

/**
 * Keyless recommendation layer powered by open-source ListenBrainz (public user stats, loved
 * tracks, and Labs session-similarity when an artist MBID is known) plus Deezer's free public
 * catalog endpoints (related artists, artist radio, top tracks, and English album genres).
 *
 * No API keys, OAuth tokens, passwords, or scrobbling are required. Network failures never poison
 * the cache and never block offline playback.
 */
internal class OpenMusicRecommendations(
    private val listenBrainz: ListenBrainzApi,
    private val listenBrainzLabs: ListenBrainzLabsApi,
    private val deezer: DeezerRecommendationApi,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val budgetMs: Long = SIGNAL_BUDGET_MS
) {
    private data class Cached<T>(val value: T, val expiresAt: Long)
    private data class DeezerTrackHit(val artistId: Long, val albumId: Long)

    private val mutex = Mutex()
    private val userTasteCache = linkedMapOf<String, Cached<ListenBrainzUserTaste>>()
    private val artistMbidCache = linkedMapOf<String, String>()
    private val labsSimilarCache = linkedMapOf<String, Cached<Map<String, Double>>>()
    private val deezerArtistIdCache = linkedMapOf<String, Cached<Long>>()
    private val deezerRelatedCache = linkedMapOf<Long, Cached<Map<String, Double>>>()
    private val deezerRadioCache = linkedMapOf<Long, Cached<Map<Pair<String, String>, Double>>>()
    private val deezerTopCache = linkedMapOf<Long, Cached<Map<Pair<String, String>, Double>>>()
    private val deezerTrackHitCache = linkedMapOf<Pair<String, String>, Cached<DeezerTrackHit?>>()
    private val deezerAlbumGenresCache = linkedMapOf<Long, Cached<Set<String>>>()

    private var nextPacedAt = 0L

    private val _lastStatus = MutableStateFlow<String?>(null)
    val lastStatus: StateFlow<String?> = _lastStatus.asStateFlow()

    suspend fun recommendationSignals(
        artist: String,
        title: String,
        artistNames: List<String> = listOf(artist),
        listenBrainzUsername: String = "",
        useDeezer: Boolean = true,
        mode: String = "SMART"
    ): LastFmRecommendationSignals {
        if (mode == "RANDOM") return LastFmRecommendationSignals()
        val cleanArtists = artistNames
            .map { it.trim() }
            .filter { recommendationArtistKey(it) !in UNKNOWN_RECOMMENDATION_ARTISTS }
            .distinctBy(::recommendationArtistKey)
        val primaryArtist = cleanArtists.firstOrNull()
            ?: artist.trim().takeIf { recommendationArtistKey(it) !in UNKNOWN_RECOMMENDATION_ARTISTS }
        val cleanTitle = title.trim()
        val trimmedUser = listenBrainzUsername.trim().removePrefix("@")
        if (primaryArtist == null && trimmedUser.isBlank()) return LastFmRecommendationSignals()
        if (!useDeezer && trimmedUser.isBlank()) return LastFmRecommendationSignals()

        val seedArtistKeys = cleanArtists.mapTo(linkedSetOf(), ::recommendationArtistKey)
            .ifEmpty { primaryArtist?.let { setOf(recommendationArtistKey(it)) }.orEmpty() }

        val similarArtists = linkedMapOf<String, Double>()
        val similarTracks = linkedMapOf<Pair<String, String>, Double>()
        val tagKeys = linkedSetOf<String>()
        var userTaste = ListenBrainzUserTaste()
        var cachedMbidsSnapshot: Map<String, String> = mutex.withLock { HashMap(artistMbidCache) }
        var usedDeezerOk = false
        var usedLabsOk = false
        var usedLbUserOk = false

        val completed = withTimeoutOrNull(budgetMs) {
            // 1. Song/artist lookups go first so current-track vibe is ready even on slow links.
            if (useDeezer && primaryArtist != null) {
                var primaryArtistId: Long? = null
                if (cleanTitle.isNotBlank() && mode != "ARTIST_FIRST") {
                    val trackHit = fetchDeezerTrackHit(primaryArtist, cleanTitle)
                    if (trackHit != null) {
                        primaryArtistId = trackHit.artistId.takeIf { it > 0L }
                        if (trackHit.albumId > 0L) {
                            val genres = fetchDeezerAlbumGenres(trackHit.albumId)
                            if (genres.isNotEmpty()) {
                                tagKeys.addAll(genres)
                                usedDeezerOk = true
                            }
                        }
                    }
                }
                val seedIds = linkedSetOf<Long>()
                primaryArtistId?.let(seedIds::add)
                for (seedName in cleanArtists.ifEmpty { listOf(primaryArtist) }.take(2)) {
                    if (seedIds.size >= 2) break
                    fetchDeezerArtistId(seedName)?.let(seedIds::add)
                }
                for ((idx, artistId) in seedIds.withIndex()) {
                    val decay = if (idx == 0) 1.0 else 0.85
                    if (mode != "GENRE_FIRST") {
                        val related = fetchDeezerRelated(artistId)
                        if (related.isNotEmpty()) {
                            usedDeezerOk = true
                            for ((k, v) in related) similarArtists[k] = max(similarArtists[k] ?: 0.0, v * decay)
                        }
                    }
                    val radio = fetchDeezerRadio(artistId)
                    if (radio.isNotEmpty()) {
                        usedDeezerOk = true
                        for ((k, v) in radio) similarTracks[k] = max(similarTracks[k] ?: 0.0, v * decay)
                    }
                    if (idx == 0 && mode == "ARTIST_FIRST") {
                        val top = fetchDeezerArtistTop(artistId)
                        if (top.isNotEmpty()) {
                            usedDeezerOk = true
                            for ((k, v) in top) similarTracks[k] = max(similarTracks[k] ?: 0.0, v * 0.8)
                        }
                    }
                }
            }

            // 2. ListenBrainz Labs co-listening similar artists when we already know an MBID.
            if (mode != "GENRE_FIRST") {
                for (seedKey in seedArtistKeys.take(2)) {
                    val mbid = cachedMbidsSnapshot[seedKey] ?: continue
                    val labsRelated = fetchLabsSimilarArtists(mbid)
                    if (labsRelated.isNotEmpty()) {
                        usedLabsOk = true
                        for ((k, v) in labsRelated) {
                            similarArtists[k] = max(similarArtists[k] ?: 0.0, v)
                        }
                    }
                }
            }

            // 3. Open-source ListenBrainz personal stats + loved tracks (also warms MBID map!).
            if (trimmedUser.isNotBlank()) {
                userTaste = fetchListenBrainzUserTaste(trimmedUser)
                if (!userTaste.isEmpty) {
                    usedLbUserOk = true
                    // If the user's stats just taught us an MBID for the current seed, fetch Labs too.
                    if (mode != "GENRE_FIRST" && !usedLabsOk) {
                        for (seedKey in seedArtistKeys.take(1)) {
                            val mbid = userTaste.artistMbids[seedKey] ?: continue
                            val labsRelated = fetchLabsSimilarArtists(mbid)
                            if (labsRelated.isNotEmpty()) {
                                usedLabsOk = true
                                for ((k, v) in labsRelated) {
                                    similarArtists[k] = max(similarArtists[k] ?: 0.0, v)
                                }
                            }
                        }
                    }
                }
            }
            true
        } == true

        val signals = LastFmRecommendationSignals(
            similarTracks = similarTracks,
            similarArtists = similarArtists,
            tagKeys = tagKeys,
            topUserArtists = userTaste.topArtists,
            topUserTracks = userTaste.topTracks,
            seedArtists = seedArtistKeys
        )

        if (!completed && signals.isEmpty) {
            _lastStatus.value = "Timed out reaching ListenBrainz/Deezer; used local mix"
        } else if (!signals.isEmpty) {
            val sources = buildList {
                if (usedLabsOk || usedLbUserOk) add("ListenBrainz")
                if (usedDeezerOk) add("Deezer")
            }.joinToString(" + ").ifBlank { "Open mix" }
            val parts = buildList {
                if (signals.similarTracks.isNotEmpty()) add("${signals.similarTracks.size} tracks")
                if (signals.similarArtists.isNotEmpty()) add("${signals.similarArtists.size} artists")
                if (signals.tagKeys.isNotEmpty()) add("${signals.tagKeys.size} genres")
                if (usedLbUserOk) add("${userTaste.topArtists.size} top artists from @$trimmedUser")
            }
            val label = primaryArtist ?: "@$trimmedUser"
            _lastStatus.value = "$sources ($label): ${parts.joinToString(", ")}"
        } else {
            _lastStatus.value = "No online matches for ${primaryArtist ?: "track"}; using local mix"
        }
        return signals
    }

    /** Explicit Settings check for ListenBrainz username and/or Deezer availability. */
    suspend fun verify(listenBrainzUsername: String, useDeezer: Boolean): Result<String> {
        val trimmedUser = listenBrainzUsername.trim().removePrefix("@")
        val notes = mutableListOf<String>()
        var anyOk = false

        if (trimmedUser.isNotBlank()) {
            try {
                val res = listenBrainz.userTopArtists(trimmedUser, "all_time", 25)
                val count = res.getAsJsonObject("payload")?.getAsJsonArray("artists")?.size() ?: 0
                if (count > 0) {
                    anyOk = true
                    notes.add("ListenBrainz @$trimmedUser: $count top artists")
                } else {
                    notes.add("ListenBrainz @$trimmedUser: profile reachable (no stats yet)")
                    anyOk = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notes.add("ListenBrainz @$trimmedUser: unreachable or unknown user")
            }
        }

        if (useDeezer) {
            try {
                val res = deezer.searchArtists("BLACKPINK", 1)
                val count = res.getAsJsonArray("data")?.size() ?: 0
                if (count > 0) {
                    anyOk = true
                    notes.add("Deezer radio: reachable (free, no key)")
                } else {
                    notes.add("Deezer radio: empty response")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notes.add("Deezer radio: unreachable")
            }
        }

        if (notes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a ListenBrainz username or enable Deezer"))
        }
        val summary = notes.joinToString(" • ")
        _lastStatus.value = summary
        return if (anyOk) Result.success(summary) else Result.failure(IllegalStateException(summary))
    }

    private suspend fun pace() {
        val waitMs = mutex.withLock {
            val timestamp = now()
            val delay = (nextPacedAt - timestamp).coerceAtLeast(0L)
            nextPacedAt = max(timestamp, nextPacedAt) + PACED_INTERVAL_MS
            delay
        }
        if (waitMs > 0L) pause(waitMs)
    }

    private suspend fun fetchDeezerArtistId(artist: String): Long? {
        val key = recommendationArtistKey(artist)
        if (key in UNKNOWN_RECOMMENDATION_ARTISTS) return null
        mutex.withLock { deezerArtistIdCache[key]?.takeIf { it.expiresAt > now() }?.value }?.let {
            return it.takeIf { id -> id > 0L }
        }
        pace()
        val id = safeCall("deezer.searchArtist") {
            val array = deezer.searchArtists(artist, 5).jsonArrayOrNull("data") ?: return@safeCall 0L
            pickBestDeezerArtistId(array, key)
        } ?: return null
        mutex.withLock { putCache(deezerArtistIdCache, key, id, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = id <= 0L) }
        return id.takeIf { it > 0L }
    }

    private suspend fun fetchDeezerTrackHit(artist: String, title: String): DeezerTrackHit? {
        val artistKey = recommendationArtistKey(artist)
        val titleKey = recommendationTrackKey(title)
        val cacheKey = artistKey to titleKey
        mutex.withLock { deezerTrackHitCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let {
            return it
        }
        if (mutex.withLock { deezerTrackHitCache[cacheKey]?.takeIf { it.expiresAt > now() } != null }) return null
        pace()
        val hit = safeCall("deezer.searchTrack") {
            val array = deezer.searchTracks("$artist $title", 5).jsonArrayOrNull("data") ?: return@safeCall null
            pickBestDeezerTrackHit(array, artistKey, titleKey)
        } ?: return null
        mutex.withLock {
            putCache(deezerTrackHitCache, cacheKey, hit, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = false)
            if (hit.artistId > 0L && artistKey !in UNKNOWN_RECOMMENDATION_ARTISTS) {
                putCache(deezerArtistIdCache, artistKey, hit.artistId, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = false)
            }
        }
        return hit
    }

    private suspend fun fetchDeezerAlbumGenres(albumId: Long): Set<String> {
        mutex.withLock { deezerAlbumGenresCache[albumId]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val genres = safeCall("deezer.album") {
            parseDeezerAlbumGenres(deezer.album(albumId))
        } ?: return emptySet()
        mutex.withLock {
            putCache(deezerAlbumGenresCache, albumId, genres, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = genres.isEmpty())
        }
        return genres
    }

    private suspend fun fetchDeezerRelated(artistId: Long): Map<String, Double> {
        mutex.withLock { deezerRelatedCache[artistId]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val related = safeCall("deezer.related") {
            parseDeezerRankedArtists(deezer.relatedArtists(artistId, 50))
        } ?: return emptyMap()
        mutex.withLock {
            putCache(deezerRelatedCache, artistId, related, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = related.isEmpty())
        }
        return related
    }

    private suspend fun fetchDeezerRadio(artistId: Long): Map<Pair<String, String>, Double> {
        mutex.withLock { deezerRadioCache[artistId]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val tracks = safeCall("deezer.radio") {
            parseDeezerTracks(deezer.artistRadio(artistId, 50))
        } ?: return emptyMap()
        mutex.withLock {
            putCache(deezerRadioCache, artistId, tracks, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = tracks.isEmpty())
        }
        return tracks
    }

    private suspend fun fetchDeezerArtistTop(artistId: Long): Map<Pair<String, String>, Double> {
        mutex.withLock { deezerTopCache[artistId]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val tracks = safeCall("deezer.top") {
            parseDeezerTracks(deezer.artistTopTracks(artistId, 25))
        } ?: return emptyMap()
        mutex.withLock {
            putCache(deezerTopCache, artistId, tracks, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = tracks.isEmpty())
        }
        return tracks
    }

    private suspend fun fetchLabsSimilarArtists(mbid: String): Map<String, Double> {
        mutex.withLock { labsSimilarCache[mbid]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("listenbrainz.similarArtists") {
            parseLabsSimilarArtists(listenBrainzLabs.similarArtists(mbid))
        } ?: return emptyMap()
        mutex.withLock {
            putCache(labsSimilarCache, mbid, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS, empty = result.isEmpty())
        }
        return result
    }

    private suspend fun fetchListenBrainzUserTaste(username: String): ListenBrainzUserTaste {
        val cacheKey = username.lowercase(Locale.ROOT)
        mutex.withLock { userTasteCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }

        val artists = linkedMapOf<String, Double>()
        val tracks = linkedMapOf<Pair<String, String>, Double>()
        val mbids = linkedMapOf<String, String>()
        var complete = true

        fun mergeArtists(parsed: Pair<Map<String, Double>, Map<String, String>>, scale: Double) {
            for ((k, v) in parsed.first) artists[k] = max(artists[k] ?: 0.0, v * scale)
            for ((k, id) in parsed.second) if (k !in mbids) mbids[k] = id
        }
        fun mergeTracks(parsed: Pair<Map<Pair<String, String>, Double>, Map<String, String>>, scale: Double) {
            for ((k, v) in parsed.first) tracks[k] = max(tracks[k] ?: 0.0, v * scale)
            for ((k, id) in parsed.second) if (k !in mbids) mbids[k] = id
        }

        pace()
        safeCall("lb.topArtists.allTime") { parseLbArtists(listenBrainz.userTopArtists(username, "all_time", 100)) }
            ?.let { mergeArtists(it, 0.85) } ?: run { complete = false }
        pace()
        safeCall("lb.topArtists.year") { parseLbArtists(listenBrainz.userTopArtists(username, "year", 100)) }
            ?.let { mergeArtists(it, 1.0) } ?: run { complete = false }
        pace()
        safeCall("lb.topRecordings.allTime") { parseLbRecordings(listenBrainz.userTopRecordings(username, "all_time", 100)) }
            ?.let { mergeTracks(it, 0.85) } ?: run { complete = false }
        pace()
        safeCall("lb.topRecordings.year") { parseLbRecordings(listenBrainz.userTopRecordings(username, "year", 100)) }
            ?.let { mergeTracks(it, 1.0) } ?: run { complete = false }
        pace()
        safeCall("lb.loved") { parseLbLoved(listenBrainz.userLovedTracks(username)) }
            ?.let { mergeTracks(it, 1.0) } ?: run { complete = false }

        val taste = ListenBrainzUserTaste(artists, tracks, mbids)
        mutex.withLock {
            for ((k, id) in mbids) {
                artistMbidCache[k] = id
                while (artistMbidCache.size > 512) artistMbidCache.remove(artistMbidCache.keys.first())
            }
            putCache(
                userTasteCache,
                cacheKey,
                taste,
                now(),
                if (complete) USER_TASTE_TTL_MS else NEGATIVE_TTL_MS,
                NEGATIVE_TTL_MS,
                maxEntries = 16,
                empty = taste.isEmpty
            )
        }
        return taste
    }

    private suspend fun <T> safeCall(label: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (_lastStatus.value == null) _lastStatus.value = "Offline or unreachable ($label)"
        null
    }

    internal fun pickBestDeezerArtistId(array: JsonArray, targetArtistKey: String): Long {
        var bestExactId = 0L
        var bestExactFans = -1L
        var fallbackId = 0L
        var fallbackFans = -1L
        for (item in array) {
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = obj.longOrNull("id") ?: continue
            val name = obj.stringOrNull("name")?.let(::recommendationArtistKey).orEmpty()
            val fans = obj.longOrNull("nb_fan") ?: 0L
            if (name == targetArtistKey && fans > bestExactFans) {
                bestExactId = id
                bestExactFans = fans
            }
            if (fans > fallbackFans) {
                fallbackId = id
                fallbackFans = fans
            }
        }
        return if (bestExactId > 0L) bestExactId else fallbackId
    }

    private fun pickBestDeezerTrackHit(
        array: JsonArray,
        targetArtistKey: String,
        targetTitleKey: String
    ): DeezerTrackHit? {
        for (item in array) {
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val title = obj.stringOrNull("title")?.let(::recommendationTrackKey).orEmpty()
            val artistObj = obj.getAsJsonObject("artist") ?: continue
            val artist = artistObj.stringOrNull("name")?.let(::recommendationArtistKey).orEmpty()
            if (artist == targetArtistKey && (title == targetTitleKey || title.startsWith(targetTitleKey))) {
                val artistId = artistObj.longOrNull("id") ?: 0L
                val albumId = obj.getAsJsonObject("album")?.longOrNull("id") ?: 0L
                return DeezerTrackHit(artistId, albumId)
            }
        }
        return null
    }

    private fun parseDeezerAlbumGenres(response: JsonObject): Set<String> {
        val data = response.getAsJsonObject("genres").jsonArrayOrNull("data") ?: return emptySet()
        return data.mapNotNull { item ->
            val name = item.takeIf { it.isJsonObject }?.asJsonObject?.stringOrNull("name") ?: return@mapNotNull null
            val parts = name.split('/', '&', ',')
            (listOf(name) + parts).map(::recommendationGenreMatchKey).filter { it.length >= 2 }
        }.flatten().toSet()
    }

    private fun parseDeezerRankedArtists(response: JsonObject): Map<String, Double> {
        val data = response.jsonArrayOrNull("data") ?: return emptyMap()
        val total = data.size().coerceAtLeast(1)
        val out = linkedMapOf<String, Double>()
        data.forEachIndexed { index, item ->
            val name = item.takeIf { it.isJsonObject }?.asJsonObject
                ?.stringOrNull("name")?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() }
                ?: return@forEachIndexed
            out[name] = max(out[name] ?: 0.0, rankWeight(index, total))
        }
        return out
    }

    private fun parseDeezerTracks(response: JsonObject): Map<Pair<String, String>, Double> {
        val data = response.jsonArrayOrNull("data") ?: return emptyMap()
        val total = data.size().coerceAtLeast(1)
        val out = linkedMapOf<Pair<String, String>, Double>()
        data.forEachIndexed { index, item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
            val title = obj.stringOrNull("title")?.let(::recommendationTrackKey)?.takeIf { it.isNotEmpty() }
                ?: return@forEachIndexed
            val artist = obj.getAsJsonObject("artist")?.stringOrNull("name")
                ?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() }
                ?: return@forEachIndexed
            val key = artist to title
            out[key] = max(out[key] ?: 0.0, rankWeight(index, total))
        }
        return out
    }

    private fun parseLabsSimilarArtists(array: JsonArray): Map<String, Double> {
        val scores = array.mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val name = (obj.stringOrNull("name") ?: obj.stringOrNull("artist_name"))
                ?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val rawScore = obj.doubleOrNull("score") ?: 1.0
            if (rawScore <= 0.0) return@mapNotNull null
            name to rawScore
        }
        val maxScore = scores.maxOfOrNull { it.second } ?: return emptyMap()
        val out = linkedMapOf<String, Double>()
        for ((name, rawScore) in scores.take(60)) {
            val normalized = (rawScore / maxScore).coerceIn(0.25, 1.0)
            out[name] = max(out[name] ?: 0.0, normalized)
        }
        return out
    }

    private fun parseLbArtists(response: JsonObject): Pair<Map<String, Double>, Map<String, String>> {
        val array = response.getAsJsonObject("payload").jsonArrayOrNull("artists") ?: return emptyMap<String, Double>() to emptyMap()
        val total = array.size().coerceAtLeast(1)
        val weights = linkedMapOf<String, Double>()
        val mbids = linkedMapOf<String, String>()
        array.forEachIndexed { index, item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
            val name = obj.stringOrNull("artist_name")?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() }
                ?: return@forEachIndexed
            weights[name] = max(weights[name] ?: 0.0, rankWeight(index, total))
            obj.stringOrNull("artist_mbid")?.takeIf { it.isNotBlank() }?.let { mbids[name] = it }
        }
        return weights to mbids
    }

    private fun parseLbRecordings(response: JsonObject): Pair<Map<Pair<String, String>, Double>, Map<String, String>> {
        val array = response.getAsJsonObject("payload").jsonArrayOrNull("recordings")
            ?: return emptyMap<Pair<String, String>, Double>() to emptyMap()
        val total = array.size().coerceAtLeast(1)
        val weights = linkedMapOf<Pair<String, String>, Double>()
        val mbids = linkedMapOf<String, String>()
        array.forEachIndexed { index, item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
            val artist = obj.stringOrNull("artist_name")?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() }
                ?: return@forEachIndexed
            val title = obj.stringOrNull("track_name")?.let(::recommendationTrackKey)?.takeIf { it.isNotEmpty() }
                ?: return@forEachIndexed
            val key = artist to title
            weights[key] = max(weights[key] ?: 0.0, rankWeight(index, total))
            val firstMbid = obj.jsonArrayOrNull("artist_mbids")?.firstOrNull()
                ?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            if (firstMbid != null) mbids[artist] = firstMbid
        }
        return weights to mbids
    }

    private fun parseLbLoved(response: JsonObject): Pair<Map<Pair<String, String>, Double>, Map<String, String>> {
        val array = response.jsonArrayOrNull("feedback")
            ?: return emptyMap<Pair<String, String>, Double>() to emptyMap()
        val weights = linkedMapOf<Pair<String, String>, Double>()
        val mbids = linkedMapOf<String, String>()
        for (item in array) {
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val meta = obj.getAsJsonObject("track_metadata") ?: continue
            val artist = meta.stringOrNull("artist_name")?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() }
                ?: continue
            val title = meta.stringOrNull("track_name")?.let(::recommendationTrackKey)?.takeIf { it.isNotEmpty() }
                ?: continue
            weights[artist to title] = 1.0
            val firstMbid = meta.getAsJsonObject("mbid_mapping")?.jsonArrayOrNull("artist_mbids")?.firstOrNull()
                ?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            if (firstMbid != null) mbids[artist] = firstMbid
        }
        return weights to mbids
    }

    private fun rankWeight(index: Int, total: Int): Double =
        if (total <= 1) 1.0 else (1.0 - (index.toDouble() / total) * 0.7).coerceIn(0.3, 1.0)

    private fun <K, V> putCache(
        cache: LinkedHashMap<K, Cached<V>>,
        key: K,
        value: V,
        timestamp: Long,
        positiveTtlMs: Long,
        negativeTtlMs: Long,
        maxEntries: Int = MAX_CACHE_ENTRIES,
        empty: Boolean
    ) {
        cache.remove(key)
        cache[key] = Cached(value, timestamp + if (empty) negativeTtlMs else positiveTtlMs)
        while (cache.size > maxEntries) cache.remove(cache.keys.first())
    }

    private fun JsonObject?.jsonArrayOrNull(member: String): JsonArray? {
        val el: JsonElement = this?.get(member)?.takeUnless { it.isJsonNull } ?: return null
        return el.takeIf { it.isJsonArray }?.asJsonArray
    }

    private fun JsonObject.stringOrNull(member: String): String? =
        get(member)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.longOrNull(member: String): Long? {
        val prim = get(member)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
            ?: return null
        return when {
            prim.isNumber -> prim.asLong
            prim.isString -> prim.asString.toLongOrNull()
            else -> null
        }
    }

    private fun JsonObject.doubleOrNull(member: String): Double? {
        val prim = get(member)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
            ?: return null
        return when {
            prim.isNumber -> prim.asDouble
            prim.isString -> prim.asString.toDoubleOrNull()
            else -> null
        }
    }

    companion object {
        internal const val POSITIVE_TTL_MS = 24 * 60 * 60_000L
        internal const val USER_TASTE_TTL_MS = 6 * 60 * 60_000L
        internal const val NEGATIVE_TTL_MS = 15 * 60_000L
        internal const val PACED_INTERVAL_MS = 180L
        internal const val SIGNAL_BUDGET_MS = 5_000L
        private const val MAX_CACHE_ENTRIES = 128

        val shared by lazy {
            val client = OkHttpClient.Builder()
                .callTimeout(3, TimeUnit.SECONDS)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .addInterceptor { chain ->
                    val req = chain.request().newBuilder()
                        .header("User-Agent", "Rhythm/6.2 (https://github.com/gustarmartins/Rhythm-the-Mekki-remix)")
                        .header("Accept-Language", "en")
                        .build()
                    chain.proceed(req)
                }
                .build()
            OpenMusicRecommendations(
                listenBrainz = Retrofit.Builder().baseUrl("https://api.listenbrainz.org/")
                    .client(client).addConverterFactory(GsonConverterFactory.create()).build()
                    .create(ListenBrainzApi::class.java),
                listenBrainzLabs = Retrofit.Builder().baseUrl("https://labs.api.listenbrainz.org/")
                    .client(client).addConverterFactory(GsonConverterFactory.create()).build()
                    .create(ListenBrainzLabsApi::class.java),
                deezer = Retrofit.Builder().baseUrl("https://api.deezer.com/")
                    .client(client).addConverterFactory(GsonConverterFactory.create()).build()
                    .create(DeezerRecommendationApi::class.java)
            )
        }
    }
}
