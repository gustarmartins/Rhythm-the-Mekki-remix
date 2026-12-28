/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.network

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.text.Normalizer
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
import retrofit2.http.Query

internal interface LastFmApi {
    @GET("2.0/?method=artist.getSimilar&format=json&autocorrect=1&limit=60")
    suspend fun similarArtists(@Query("api_key") key: String, @Query("artist") artist: String): JsonObject

    @GET("2.0/?method=track.getSimilar&format=json&autocorrect=1&limit=50")
    suspend fun similarTracks(
        @Query("api_key") key: String,
        @Query("artist") artist: String,
        @Query("track") track: String
    ): JsonObject

    @GET("2.0/?method=track.getTopTags&format=json&autocorrect=1")
    suspend fun trackTopTags(
        @Query("api_key") key: String,
        @Query("artist") artist: String,
        @Query("track") track: String
    ): JsonObject

    @GET("2.0/?method=artist.getTopTags&format=json&autocorrect=1")
    suspend fun artistTopTags(@Query("api_key") key: String, @Query("artist") artist: String): JsonObject

    @GET("2.0/?method=tag.getTopArtists&format=json&limit=60")
    suspend fun tagTopArtists(@Query("api_key") key: String, @Query("tag") tag: String): JsonObject

    @GET("2.0/?method=tag.getTopTracks&format=json&limit=50")
    suspend fun tagTopTracks(@Query("api_key") key: String, @Query("tag") tag: String): JsonObject

    @GET("2.0/?method=user.getTopArtists&format=json&limit=100")
    suspend fun userTopArtists(
        @Query("api_key") key: String,
        @Query("user") user: String,
        @Query("period") period: String = "overall"
    ): JsonObject

    @GET("2.0/?method=user.getTopTracks&format=json&limit=100")
    suspend fun userTopTracks(
        @Query("api_key") key: String,
        @Query("user") user: String,
        @Query("period") period: String = "overall"
    ): JsonObject

    @GET("2.0/?method=user.getLovedTracks&format=json&limit=100")
    suspend fun userLovedTracks(@Query("api_key") key: String, @Query("user") user: String): JsonObject
}

internal fun recommendationArtistKey(artist: String): String =
    Normalizer.normalize(artist, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")

private val TRACK_NOISE_PAREN = Regex(
    """\s*[\(\[](?:feat\.?|ft\.?|with\s+[^)\]]+|\d{4}\s+remaster(?:ed)?|remaster(?:ed)?(?:\s+\d{4})?|explicit|clean|radio\s+edit|album\s+version|single\s+version|from\s+[^)\]]*soundtrack[^)\]]*|original\s+motion\s+picture[^)\]]*|bonus\s+track|deluxe[^)\]]*)[\)\]]\s*$""",
    RegexOption.IGNORE_CASE
)
private val TRACK_NOISE_DASH = Regex(
    """\s+-\s+(?:\d{4}\s+remaster(?:ed)?|remaster(?:ed)?(?:\s+\d{4})?|radio\s+edit|single(?:\s+version)?|album\s+version|explicit|clean|from\s+.*soundtrack.*|bonus\s+track)\s*$""",
    RegexOption.IGNORE_CASE
)

internal fun recommendationTrackKey(title: String): String {
    var value = Normalizer.normalize(title, Normalizer.Form.NFKC).trim()
    repeat(3) {
        val stripped = value.replace(TRACK_NOISE_PAREN, "").replace(TRACK_NOISE_DASH, "").trim()
        if (stripped.isEmpty() || stripped == value) return@repeat
        value = stripped
    }
    return value.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
}

internal fun recommendationTagKey(tag: String): String =
    Normalizer.normalize(tag, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")

internal fun recommendationGenreMatchKey(tagOrGenre: String): String =
    Normalizer.normalize(tagOrGenre, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        .replace(Regex("[\\s\\-_/&]+"), "")

internal val UNKNOWN_RECOMMENDATION_ARTISTS = setOf("", "unknown", "<unknown>", "unknown artist", "various artists")

private val JUNK_LASTFM_TAGS = setOf(
    "seen live", "favorites", "favourites", "favorite", "favourite",
    "my favorite", "my favorites", "my favourite", "my favourites",
    "awesome", "love", "loved", "beautiful", "cool", "best", "great", "good",
    "spotify", "check out", "under 2000 listeners", "albums i own", "owned",
    "heard", "to listen", "want to hear", "all", "music", "song", "songs",
    "tracks", "favorite songs", "favourite songs", "favourites songs", "fav", "favs",
    "playlist", "good music", "amazing", "epic", "perfect", "masterpiece", "fave", "faves",
    "00s", "10s", "20s", "90s", "80s", "70s", "60s"
)

internal fun isUsefulLastFmTag(rawTag: String): Boolean {
    val key = recommendationTagKey(rawTag)
    if (key.length < 2 || key.length > 36) return false
    if (key in JUNK_LASTFM_TAGS) return false
    if (key.startsWith("under ") && key.endsWith(" listeners")) return false
    if (key.all { it.isDigit() }) return false
    return true
}

internal data class LastFmUserTaste(
    val topArtists: Map<String, Double> = emptyMap(),
    val topTracks: Map<Pair<String, String>, Double> = emptyMap()
) {
    val isEmpty: Boolean get() = topArtists.isEmpty() && topTracks.isEmpty()
}

internal data class LastFmRecommendationSignals(
    val similarTracks: Map<Pair<String, String>, Double> = emptyMap(),
    val similarArtists: Map<String, Double> = emptyMap(),
    val tagKeys: Set<String> = emptySet(),
    val tagArtists: Map<String, Double> = emptyMap(),
    val tagTracks: Map<Pair<String, String>, Double> = emptyMap(),
    val topUserArtists: Map<String, Double> = emptyMap(),
    val topUserTracks: Map<Pair<String, String>, Double> = emptyMap(),
    val seedArtists: Set<String> = emptySet()
) {
    val isEmpty: Boolean
        get() = similarTracks.isEmpty() && similarArtists.isEmpty() &&
            tagKeys.isEmpty() && tagArtists.isEmpty() && tagTracks.isEmpty() &&
            topUserArtists.isEmpty() && topUserTracks.isEmpty()
}

/**
 * Optional Last.fm recommendation layer: public read-only API calls with an owner-supplied API key
 * (and optional public username for personal top/loved taste). No OAuth, no login, no scrobbling,
 * and never blocks playback or logs credentials/URLs.
 */
internal class LastFmRecommendations(
    private val api: LastFmApi,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val budgetMs: Long = SIGNAL_BUDGET_MS
) {
    private data class Cached<T>(val value: T, val expiresAt: Long)

    private val mutex = Mutex()
    private val artistCache = linkedMapOf<Pair<String, String>, Cached<Map<String, Double>>>()
    private val trackCache = linkedMapOf<Triple<String, String, String>, Cached<Map<Pair<String, String>, Double>>>()
    private val artistTagCache = linkedMapOf<Pair<String, String>, Cached<List<String>>>()
    private val trackTagCache = linkedMapOf<Triple<String, String, String>, Cached<List<String>>>()
    private val tagArtistCache = linkedMapOf<Pair<String, String>, Cached<Map<String, Double>>>()
    private val tagTrackCache = linkedMapOf<Pair<String, String>, Cached<Map<Pair<String, String>, Double>>>()
    private val userTasteCache = linkedMapOf<Pair<String, String>, Cached<LastFmUserTaste>>()

    private var nextSingleRequestAt = 0L
    private var nextPacedRequestAt = 0L

    private val _lastStatus = MutableStateFlow<String?>(null)
    val lastStatus: StateFlow<String?> = _lastStatus.asStateFlow()

    /** Existing API kept for simple callers and tests (with its 2-second rapid-seed throttle). */
    suspend fun similarArtists(key: String, artist: String): Set<String> {
        val normalized = recommendationArtistKey(artist)
        if (key.isBlank() || normalized in UNKNOWN_RECOMMENDATION_ARTISTS) {
            return emptySet()
        }
        return mutex.withLock {
            val cacheKey = key to normalized
            val timestamp = now()
            artistCache[cacheKey]?.takeIf { it.expiresAt > timestamp }?.let { return@withLock it.value.keys }
            if (timestamp < nextSingleRequestAt) return@withLock emptySet()
            nextSingleRequestAt = timestamp + 2_000L
            val result = safeCall("artist lookup") { parseArtistMatches(api.similarArtists(key, artist)) }
                ?: emptyMap()
            putCache(artistCache, cacheKey, result, timestamp, POSITIVE_TTL_MS, NEGATIVE_TTL_MS)
            result.keys
        }
    }

    /** Full Last.fm signals for Smart / Artist / Genre radio and Home recommendations. */
    suspend fun recommendationSignals(
        key: String,
        artist: String,
        title: String,
        artistNames: List<String> = listOf(artist),
        username: String = "",
        mode: String = "SMART"
    ): LastFmRecommendationSignals {
        val trimmedKey = key.trim()
        if (trimmedKey.isBlank() || mode == "RANDOM") return LastFmRecommendationSignals()
        val cleanArtists = artistNames
            .map { it.trim() }
            .filter { recommendationArtistKey(it) !in UNKNOWN_RECOMMENDATION_ARTISTS }
            .distinctBy(::recommendationArtistKey)
        val primaryArtist = cleanArtists.firstOrNull()
            ?: artist.trim().takeIf { recommendationArtistKey(it) !in UNKNOWN_RECOMMENDATION_ARTISTS }
        val cleanTitle = title.trim()
        val trimmedUser = username.trim()
        if (primaryArtist == null && trimmedUser.isBlank()) return LastFmRecommendationSignals()

        val seedArtistKeys = cleanArtists.mapTo(linkedSetOf(), ::recommendationArtistKey)
            .ifEmpty { primaryArtist?.let { setOf(recommendationArtistKey(it)) }.orEmpty() }
        // Filled as each lookup finishes, so a slow connection keeps what already arrived.
        // Lookups about the current song go first; personal taste only refines them.
        var similarTracks = emptyMap<Pair<String, String>, Double>()
        val similarArtists = linkedMapOf<String, Double>()
        var trackTags = emptyList<String>()
        var artistTags = emptyList<String>()
        val tagArtists = linkedMapOf<String, Double>()
        val tagTracks = linkedMapOf<Pair<String, String>, Double>()
        var userTaste = LastFmUserTaste()

        val completed = withTimeoutOrNull(budgetMs) {
            if (primaryArtist != null && cleanTitle.isNotBlank() && mode != "ARTIST_FIRST") {
                similarTracks = fetchSimilarTracks(trimmedKey, primaryArtist, cleanTitle)
            }
            if (primaryArtist != null && mode != "GENRE_FIRST") {
                for (seedArtist in cleanArtists.ifEmpty { listOf(primaryArtist) }.take(2)) {
                    for ((artistKey, match) in fetchSimilarArtistsWeighted(trimmedKey, seedArtist)) {
                        similarArtists[artistKey] = max(similarArtists[artistKey] ?: 0.0, match)
                    }
                }
            }
            if (primaryArtist != null && mode != "ARTIST_FIRST") {
                if (cleanTitle.isNotBlank()) trackTags = fetchTrackTags(trimmedKey, primaryArtist, cleanTitle)
                artistTags = fetchArtistTags(trimmedKey, primaryArtist)
                for ((index, tag) in pickThemeTags(trackTags, artistTags, maxCount = 2).withIndex()) {
                    val decay = if (index == 0) 1.0 else 0.78
                    for ((artistKey, weight) in fetchTagTopArtists(trimmedKey, tag)) {
                        tagArtists[artistKey] = max(tagArtists[artistKey] ?: 0.0, weight * decay)
                    }
                    for ((trackKey, weight) in fetchTagTopTracks(trimmedKey, tag)) {
                        tagTracks[trackKey] = max(tagTracks[trackKey] ?: 0.0, weight * decay)
                    }
                }
            }
            if (trimmedUser.isNotBlank()) userTaste = fetchUserTaste(trimmedKey, trimmedUser)
            true
        } == true

        val signals = LastFmRecommendationSignals(
            similarTracks = similarTracks,
            similarArtists = similarArtists,
            tagKeys = (trackTags + artistTags).map(::recommendationGenreMatchKey)
                .filter { it.isNotEmpty() }.toSet(),
            tagArtists = tagArtists,
            tagTracks = tagTracks,
            topUserArtists = userTaste.topArtists,
            topUserTracks = userTaste.topTracks,
            seedArtists = seedArtistKeys
        )
        if (!completed && signals.isEmpty) {
            _lastStatus.value = "Timed out reaching Last.fm; used local library mix"
        } else if (!signals.isEmpty) {
            val parts = buildList {
                if (signals.similarTracks.isNotEmpty()) add("${signals.similarTracks.size} tracks")
                if (signals.similarArtists.isNotEmpty()) add("${signals.similarArtists.size} artists")
                if (signals.tagKeys.isNotEmpty()) add("${signals.tagKeys.size} tags")
                if (signals.topUserArtists.isNotEmpty() || signals.topUserTracks.isNotEmpty()) {
                    add("${signals.topUserArtists.size} top artists from @$trimmedUser")
                }
            }
            val label = primaryArtist ?: "@$trimmedUser"
            _lastStatus.value = "Active ($label): ${parts.joinToString(", ")}"
        } else if (_lastStatus.value?.startsWith("Last.fm error") != true) {
            _lastStatus.value = "No Last.fm matches for ${primaryArtist ?: "track"}; using local mix"
        }
        return signals
    }

    /** Lightweight credential verification invoked explicitly from the Settings dialog. */
    suspend fun verifyCredentials(key: String, username: String = ""): Result<String> {
        val trimmedKey = key.trim()
        if (trimmedKey.isBlank()) return Result.failure(IllegalArgumentException("Enter a Last.fm API key first"))
        val trimmedUser = username.trim()
        return try {
            val response = if (trimmedUser.isNotBlank()) {
                api.userTopArtists(trimmedKey, trimmedUser, "overall")
            } else {
                api.artistTopTags(trimmedKey, "BLACKPINK")
            }
            val error = extractLastFmError(response)
            if (error != null) {
                _lastStatus.value = error
                Result.failure(IllegalStateException(error))
            } else if (trimmedUser.isNotBlank()) {
                val count = response.getAsJsonObject("topartists").jsonArrayOrSingle("artist").size()
                val msg = "Connected • loaded $count top artists from @$trimmedUser"
                _lastStatus.value = msg
                Result.success(msg)
            } else {
                val count = response.getAsJsonObject("toptags").jsonArrayOrSingle("tag").size()
                val msg = "API key valid • $count tags returned"
                _lastStatus.value = msg
                Result.success(msg)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val msg = "Could not reach Last.fm (offline or timed out)"
            _lastStatus.value = msg
            Result.failure(IllegalStateException(msg))
        }
    }

    private suspend fun pace() {
        val waitMs = mutex.withLock {
            val timestamp = now()
            val delay = (nextPacedRequestAt - timestamp).coerceAtLeast(0L)
            nextPacedRequestAt = max(timestamp, nextPacedRequestAt) + PACED_INTERVAL_MS
            delay
        }
        if (waitMs > 0L) pause(waitMs)
    }

    private suspend fun fetchSimilarArtistsWeighted(key: String, artist: String): Map<String, Double> {
        val cacheKey = key to recommendationArtistKey(artist)
        mutex.withLock { artistCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("artist.getSimilar") { parseArtistMatches(api.similarArtists(key, artist)) }
            ?: return emptyMap()
        mutex.withLock { putCache(artistCache, cacheKey, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS) }
        return result
    }

    private suspend fun fetchSimilarTracks(key: String, artist: String, title: String): Map<Pair<String, String>, Double> {
        val cacheKey = Triple(key, recommendationArtistKey(artist), recommendationTrackKey(title))
        mutex.withLock { trackCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("track.getSimilar") { parseTrackMatches(api.similarTracks(key, artist, title)) }
            ?: return emptyMap()
        mutex.withLock { putCache(trackCache, cacheKey, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS) }
        return result
    }

    private suspend fun fetchTrackTags(key: String, artist: String, title: String): List<String> {
        val cacheKey = Triple(key, recommendationArtistKey(artist), recommendationTrackKey(title))
        mutex.withLock { trackTagCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("track.getTopTags") { parseTopTags(api.trackTopTags(key, artist, title)) }
            ?: return emptyList()
        mutex.withLock { putCache(trackTagCache, cacheKey, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS) }
        return result
    }

    private suspend fun fetchArtistTags(key: String, artist: String): List<String> {
        val cacheKey = key to recommendationArtistKey(artist)
        mutex.withLock { artistTagCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("artist.getTopTags") { parseTopTags(api.artistTopTags(key, artist)) }
            ?: return emptyList()
        mutex.withLock { putCache(artistTagCache, cacheKey, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS) }
        return result
    }

    private suspend fun fetchTagTopArtists(key: String, tag: String): Map<String, Double> {
        val cacheKey = key to recommendationTagKey(tag)
        mutex.withLock { tagArtistCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("tag.getTopArtists") { parseRankedArtists(api.tagTopArtists(key, tag)) }
            ?: return emptyMap()
        mutex.withLock { putCache(tagArtistCache, cacheKey, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS) }
        return result
    }

    private suspend fun fetchTagTopTracks(key: String, tag: String): Map<Pair<String, String>, Double> {
        val cacheKey = key to recommendationTagKey(tag)
        mutex.withLock { tagTrackCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }
        pace()
        val result = safeCall("tag.getTopTracks") { parseRankedTracks(api.tagTopTracks(key, tag)) }
            ?: return emptyMap()
        mutex.withLock { putCache(tagTrackCache, cacheKey, result, now(), POSITIVE_TTL_MS, NEGATIVE_TTL_MS) }
        return result
    }

    private suspend fun fetchUserTaste(key: String, username: String): LastFmUserTaste {
        val normalizedUser = username.trim().lowercase(Locale.ROOT)
        val cacheKey = key to normalizedUser
        mutex.withLock { userTasteCache[cacheKey]?.takeIf { it.expiresAt > now() }?.value }?.let { return it }

        val artists = linkedMapOf<String, Double>()
        val tracks = linkedMapOf<Pair<String, String>, Double>()

        var complete = true

        fun mergeArtists(source: Map<String, Double>, scale: Double) {
            for ((k, v) in source) artists[k] = max(artists[k] ?: 0.0, v * scale)
        }
        fun mergeTracks(source: Map<Pair<String, String>, Double>, scale: Double) {
            for ((k, v) in source) tracks[k] = max(tracks[k] ?: 0.0, v * scale)
        }

        pace()
        safeCall("user.getTopArtists") { parseRankedArtists(api.userTopArtists(key, username, "overall"), "topartists") }
            ?.let { mergeArtists(it, 0.85) } ?: run { complete = false }
        pace()
        safeCall("user.getTopArtists") { parseRankedArtists(api.userTopArtists(key, username, "3month"), "topartists") }
            ?.let { mergeArtists(it, 1.0) } ?: run { complete = false }
        pace()
        safeCall("user.getTopTracks") { parseRankedTracks(api.userTopTracks(key, username, "overall"), "toptracks") }
            ?.let { mergeTracks(it, 0.85) } ?: run { complete = false }
        pace()
        safeCall("user.getTopTracks") { parseRankedTracks(api.userTopTracks(key, username, "3month"), "toptracks") }
            ?.let { mergeTracks(it, 1.0) } ?: run { complete = false }
        pace()
        safeCall("user.getLovedTracks") { parseRankedTracks(api.userLovedTracks(key, username), "lovedtracks") }
            ?.let { mergeTracks(it, 1.0) } ?: run { complete = false }

        val taste = LastFmUserTaste(artists, tracks)
        mutex.withLock {
            putCache(userTasteCache, cacheKey, taste, now(),
                if (complete) USER_TASTE_TTL_MS else NEGATIVE_TTL_MS, NEGATIVE_TTL_MS, maxEntries = 16)
        }
        return taste
    }

    private suspend fun <T> safeCall(label: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Never log URLs or API keys; offline playback continues seamlessly.
        _lastStatus.value = "Offline or Last.fm unreachable ($label)"
        null
    }

    private fun extractLastFmError(response: JsonObject): String? {
        if (!response.has("error")) return null
        val code = response.get("error")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
        val message = response.get("message")?.takeUnless { it.isJsonNull }?.asString
            ?.replace(Regex("""api_key=[^&\s]+""", RegexOption.IGNORE_CASE), "api_key=<redacted>")
            ?.take(80)
            .orEmpty()
        return if (message.isNotBlank()) "Last.fm error $code: $message" else "Last.fm error $code"
    }

    private fun parseArtistMatches(response: JsonObject): Map<String, Double> {
        extractLastFmError(response)?.let { _lastStatus.value = it; return emptyMap() }
        val array = response.getAsJsonObject("similarartists").jsonArrayOrSingle("artist")
        val out = linkedMapOf<String, Double>()
        for (item in array) {
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = obj.stringOrNull("name")?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() } ?: continue
            val match = obj.doubleOrNull("match")?.coerceIn(0.0, 1.0) ?: 0.5
            out[name] = max(out[name] ?: 0.0, match)
        }
        return out
    }

    private fun parseTrackMatches(response: JsonObject): Map<Pair<String, String>, Double> {
        extractLastFmError(response)?.let { _lastStatus.value = it; return emptyMap() }
        val array = response.getAsJsonObject("similartracks").jsonArrayOrSingle("track")
        val out = linkedMapOf<Pair<String, String>, Double>()
        for (item in array) {
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val title = obj.stringOrNull("name")?.let(::recommendationTrackKey)?.takeIf { it.isNotEmpty() } ?: continue
            val artist = obj.artistNameOrNull()?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() } ?: continue
            val match = obj.doubleOrNull("match")?.coerceIn(0.0, 1.0) ?: 0.5
            val key = artist to title
            out[key] = max(out[key] ?: 0.0, match)
        }
        return out
    }

    private fun parseTopTags(response: JsonObject): List<String> {
        extractLastFmError(response)?.let { _lastStatus.value = it; return emptyList() }
        val array = response.getAsJsonObject("toptags").jsonArrayOrSingle("tag")
        return array.mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val name = obj.stringOrNull("name")?.trim()?.takeIf(::isUsefulLastFmTag) ?: return@mapNotNull null
            val count = obj.doubleOrNull("count") ?: 1.0
            if (count <= 0.0) return@mapNotNull null
            name to count
        }.sortedByDescending { it.second }.map { recommendationTagKey(it.first) }.distinct().take(10)
    }

    private fun parseRankedArtists(response: JsonObject, rootName: String = "topartists"): Map<String, Double> {
        extractLastFmError(response)?.let { _lastStatus.value = it; return emptyMap() }
        val array = response.getAsJsonObject(rootName).jsonArrayOrSingle("artist")
        val total = array.size().coerceAtLeast(1)
        val out = linkedMapOf<String, Double>()
        array.forEachIndexed { index, item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
            val name = obj.stringOrNull("name")?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
            val weight = rankWeight(index, total)
            out[name] = max(out[name] ?: 0.0, weight)
        }
        return out
    }

    private fun parseRankedTracks(response: JsonObject, rootName: String = "tracks"): Map<Pair<String, String>, Double> {
        extractLastFmError(response)?.let { _lastStatus.value = it; return emptyMap() }
        val array = response.getAsJsonObject(rootName).jsonArrayOrSingle("track")
        val total = array.size().coerceAtLeast(1)
        val out = linkedMapOf<Pair<String, String>, Double>()
        array.forEachIndexed { index, item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
            val title = obj.stringOrNull("name")?.let(::recommendationTrackKey)?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
            val artist = obj.artistNameOrNull()?.let(::recommendationArtistKey)?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
            val weight = rankWeight(index, total)
            val key = artist to title
            out[key] = max(out[key] ?: 0.0, weight)
        }
        return out
    }

    private fun rankWeight(index: Int, total: Int): Double =
        if (total <= 1) 1.0 else (1.0 - (index.toDouble() / total) * 0.7).coerceIn(0.3, 1.0)

    /** Picks up to [maxCount] tags blending track-specific theme/mood tags with artist identity tags. */
    internal fun pickThemeTags(trackTags: List<String>, artistTags: List<String>, maxCount: Int = 2): List<String> {
        val cleanTrack = trackTags.filter(::isUsefulLastFmTag).distinctBy(::recommendationGenreMatchKey)
        val cleanArtist = artistTags.filter(::isUsefulLastFmTag).distinctBy(::recommendationGenreMatchKey)
        val picked = mutableListOf<String>()
        val seenKeys = hashSetOf<String>()
        fun addIfNew(tag: String) {
            val matchKey = recommendationGenreMatchKey(tag)
            if (matchKey.isNotEmpty() && seenKeys.add(matchKey) && picked.size < maxCount) picked.add(tag)
        }
        // Track-specific theme tag first (e.g., "video game", "synthpop"), then distinct artist tag (e.g., "k-pop").
        val artistMatchKeys = cleanArtist.mapTo(hashSetOf(), ::recommendationGenreMatchKey)
        cleanTrack.firstOrNull { recommendationGenreMatchKey(it) !in artistMatchKeys }?.let(::addIfNew)
        cleanArtist.firstOrNull()?.let(::addIfNew)
        cleanTrack.forEach(::addIfNew)
        cleanArtist.forEach(::addIfNew)
        return picked
    }

    private fun <K, V> putCache(
        cache: LinkedHashMap<K, Cached<V>>,
        key: K,
        value: V,
        timestamp: Long,
        positiveTtlMs: Long,
        negativeTtlMs: Long,
        maxEntries: Int = MAX_CACHE_ENTRIES
    ) {
        val empty = when (value) {
            is Collection<*> -> value.isEmpty()
            is Map<*, *> -> value.isEmpty()
            is LastFmUserTaste -> value.isEmpty
            else -> false
        }
        cache.remove(key)
        cache[key] = Cached(value, timestamp + if (empty) negativeTtlMs else positiveTtlMs)
        while (cache.size > maxEntries) cache.remove(cache.keys.first())
    }

    private fun JsonObject?.jsonArrayOrSingle(member: String): JsonArray {
        val element: JsonElement = this?.get(member)?.takeUnless { it.isJsonNull } ?: return JsonArray()
        return when {
            element.isJsonArray -> element.asJsonArray
            element.isJsonObject -> JsonArray().apply { add(element) }
            else -> JsonArray()
        }
    }

    private fun JsonObject.stringOrNull(member: String): String? =
        get(member)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.doubleOrNull(member: String): Double? {
        val prim = get(member)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
            ?: return null
        return when {
            prim.isNumber -> prim.asDouble
            prim.isString -> prim.asString.toDoubleOrNull()
            else -> null
        }
    }

    private fun JsonObject.artistNameOrNull(): String? {
        val artist = get("artist")?.takeUnless { it.isJsonNull } ?: return null
        return when {
            artist.isJsonObject -> artist.asJsonObject.stringOrNull("name")
            artist.isJsonPrimitive -> artist.asString
            else -> null
        }
    }

    companion object {
        internal const val POSITIVE_TTL_MS = 24 * 60 * 60_000L
        internal const val USER_TASTE_TTL_MS = 6 * 60 * 60_000L
        internal const val NEGATIVE_TTL_MS = 15 * 60_000L
        internal const val PACED_INTERVAL_MS = 250L
        internal const val SIGNAL_BUDGET_MS = 4_500L
        private const val MAX_CACHE_ENTRIES = 128

        val shared by lazy {
            val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS)
                .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).build()
            LastFmRecommendations(
                Retrofit.Builder().baseUrl("https://ws.audioscrobbler.com/")
                    .client(client).addConverterFactory(GsonConverterFactory.create()).build()
                    .create(LastFmApi::class.java)
            )
        }
    }
}
