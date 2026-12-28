/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.features.local.presentation.viewmodel

import android.os.SystemClock
import chromahub.rhythm.app.infrastructure.network.LastFmRecommendationSignals
import chromahub.rhythm.app.infrastructure.network.LastFmRecommendations
import chromahub.rhythm.app.infrastructure.network.OpenMusicRecommendations
import chromahub.rhythm.app.infrastructure.network.UNKNOWN_RECOMMENDATION_ARTISTS
import chromahub.rhythm.app.infrastructure.network.mergeRecommendationSignals
import chromahub.rhythm.app.infrastructure.network.recommendationArtistKey
import chromahub.rhythm.app.infrastructure.network.recommendationGenreMatchKey
import chromahub.rhythm.app.infrastructure.network.recommendationTrackKey
import chromahub.rhythm.app.shared.data.model.Album
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.util.ArtistSeparator
import chromahub.rhythm.app.util.GenreUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

internal data class HomeFeedInput(
    val albums: List<Album>,
    val songs: List<Song>,
    val recentlyPlayed: List<Song>,
    val favoriteIds: Set<String>,
    val discoverCount: Int,
    val recommendedCount: Int,
    val showRecommendations: Boolean,
    val lastFmEnabled: Boolean,
    val lastFmKey: String,
    val splitArtists: Boolean,
    val artistDelimiters: String,
    val lastFmUsername: String = "",
    val openSuggestionsEnabled: Boolean = false,
    val listenBrainzUsername: String = "",
    val deezerSuggestionsEnabled: Boolean = true
)

internal data class HomeFeedSnapshot(
    val albums: List<Album> = emptyList(),
    val recommendations: List<Song> = emptyList(),
    val usesLastFm: Boolean = false
)

/** A Home session belongs to the ViewModel, not a lazy item or a navigation composition. */
internal class HomeFeedStateHolder(
    private val scope: CoroutineScope,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val random: Random = Random.Default,
    private val similarArtists: suspend (String, String) -> Set<String> = DEFAULT_SIMILAR_ARTISTS,
    private val fetchSignals: (suspend (HomeFeedInput, String, String, List<String>) -> LastFmRecommendationSignals)? = null
) {
    private val _feed = MutableStateFlow(HomeFeedSnapshot())
    val feed = _feed.asStateFlow()
    private val _refreshing = MutableStateFlow(false)
    val refreshing = _refreshing.asStateFlow()
    private var input: HomeFeedInput? = null
    private var refreshedAt: Long? = null
    private var job: Job? = null
    private var generation = 0L
    private var signals = LastFmRecommendationSignals()

    fun update(next: HomeFeedInput, force: Boolean = false) {
        val previous = input
        val timestamp = now()
        val expired = refreshedAt?.let { timestamp < it || timestamp - it >= FRESHNESS_MS } ?: true
        if (!force && !expired && next == previous) return
        input = next
        val rotate = force || expired
        val recommendationSettingsChanged = previous == null ||
            previous.lastFmEnabled != next.lastFmEnabled ||
            previous.lastFmKey != next.lastFmKey ||
            previous.lastFmUsername != next.lastFmUsername ||
            previous.openSuggestionsEnabled != next.openSuggestionsEnabled ||
            previous.listenBrainzUsername != next.listenBrainzUsername ||
            previous.deezerSuggestionsEnabled != next.deezerSuggestionsEnabled ||
            previous.splitArtists != next.splitArtists ||
            previous.artistDelimiters != next.artistDelimiters ||
            previous.showRecommendations != next.showRecommendations
        // Metadata/history emissions can arrive during the lookup. Coalesce them into its
        // final reconciliation instead of cancelling the same request and hitting the throttle.
        if (job?.isActive == true && !force && !recommendationSettingsChanged) return
        val refreshRecommendations = rotate || recommendationSettingsChanged ||
            (_feed.value.recommendations.isEmpty() && next.songs.isNotEmpty())
        if (recommendationSettingsChanged) signals = LastFmRecommendationSignals()
        job?.cancel()
        val request = ++generation
        _refreshing.value = true
        job = scope.launch {
            suspend fun publish(rotateAlbums: Boolean, rotateRecommendations: Boolean) {
                while (request == generation) {
                    val source = input ?: return
                    val selected = withContext(Dispatchers.Default) {
                        select(source, rotateAlbums, rotateRecommendations)
                    }
                    if (request != generation) return
                    if (source !== input) continue
                    _feed.value = selected
                    return
                }
            }
            try {
                publish(rotate, refreshRecommendations)
                if (request != generation) return@launch
                // Rebinding metadata/history must not keep extending the rotation deadline.
                val publishedInput = input ?: next
                if (rotate && (publishedInput.albums.isNotEmpty() || publishedInput.songs.isNotEmpty())) refreshedAt = timestamp
                // Local results stay available while this optional, bounded request is pending.
                val openActive = next.openSuggestionsEnabled && (next.deezerSuggestionsEnabled || next.listenBrainzUsername.isNotBlank())
                val lastFmActive = next.lastFmEnabled && next.lastFmKey.isNotBlank()
                if (refreshRecommendations && next.showRecommendations && (openActive || lastFmActive)) {
                    val seedSong = withContext(Dispatchers.Default) { recommendationSeedSong(input ?: next) }
                    val seedArtistNames = seedSong?.let { artistNames(it, input ?: next) }
                        ?.filter { recommendationArtistKey(it) !in UNKNOWN_RECOMMENDATION_ARTISTS }
                        .orEmpty()
                    val seedArtist = seedArtistNames.firstOrNull().orEmpty()
                    val seedTitle = seedSong?.title.orEmpty()
                    val hasSeed = seedArtist.isNotBlank() ||
                        next.listenBrainzUsername.isNotBlank() ||
                        next.lastFmUsername.isNotBlank()
                    val fetched = when {
                        !hasSeed -> LastFmRecommendationSignals()
                        fetchSignals != null -> fetchSignals.invoke(next, seedArtist, seedTitle, seedArtistNames)
                        else -> if (isDefaultSimilarArtistsLambda) {
                            val openSignals = if (openActive) {
                                OpenMusicRecommendations.shared.recommendationSignals(
                                    artist = seedArtist,
                                    title = seedTitle,
                                    artistNames = seedArtistNames,
                                    listenBrainzUsername = next.listenBrainzUsername,
                                    useDeezer = next.deezerSuggestionsEnabled,
                                    mode = "SMART"
                                )
                            } else null
                            val lfmSignals = if (lastFmActive) {
                                LastFmRecommendations.shared.recommendationSignals(
                                    key = next.lastFmKey,
                                    artist = seedArtist,
                                    title = seedTitle,
                                    artistNames = seedArtistNames,
                                    username = next.lastFmUsername,
                                    mode = "SMART"
                                )
                            } else null
                            mergeRecommendationSignals(openSignals, lfmSignals)
                        } else {
                            LastFmRecommendationSignals(
                                similarArtists = if (seedArtist.isNotBlank()) {
                                    similarArtists(next.lastFmKey, seedArtist).associateWith { 0.8 }
                                } else emptyMap()
                            )
                        }
                    }
                    if (request != generation) return@launch
                    signals = fetched
                    publish(rotateAlbums = false, rotateRecommendations = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the already published local feed. Never log credentials or request URLs.
                publish(rotateAlbums = false, rotateRecommendations = false)
            } finally {
                if (request == generation) _refreshing.value = false
            }
        }
    }

    private val isDefaultSimilarArtistsLambda: Boolean = similarArtists === DEFAULT_SIMILAR_ARTISTS

    fun refresh() { input?.let { update(it, force = true) } }

    private fun artistNames(song: Song, input: HomeFeedInput): List<String> =
        ArtistSeparator.splitArtistNames(song.artist, input.artistDelimiters, input.splitArtists)

    private fun recommendationSeedSong(input: HomeFeedInput): Song? =
        (input.recentlyPlayed.asSequence() + input.songs.asSequence().filter { it.id in input.favoriteIds })
            .firstOrNull { song ->
                artistNames(song, input).any { recommendationArtistKey(it) !in UNKNOWN_RECOMMENDATION_ARTISTS }
            }

    private fun select(input: HomeFeedInput, rotateAlbums: Boolean, rotateRecommendations: Boolean): HomeFeedSnapshot {
        val old = _feed.value
        val byAlbumId = input.albums.associateBy { it.id }
        val keptAlbums = if (rotateAlbums) emptyList() else old.albums.mapNotNull { byAlbumId[it.id] }
        val keptAlbumIds = keptAlbums.mapTo(hashSetOf()) { it.id }
        val albums = (keptAlbums + input.albums.filter { it.id !in keptAlbumIds }.shuffled(random))
            .take(input.discoverCount.coerceAtLeast(1))
        if (!input.showRecommendations) return HomeFeedSnapshot(albums)

        val recentIds = input.recentlyPlayed.mapTo(hashSetOf()) { it.id }
        val seeds = input.recentlyPlayed + input.songs.filter { it.id in input.favoriteIds }
        val seedArtists = seeds.flatMap { artistNames(it, input) }.map(::recommendationArtistKey)
            .filterNot { it in UNKNOWN_RECOMMENDATION_ARTISTS }.toSet()
        // An album title alone is not an identity (many unrelated artists release "Greatest Hits").
        val seedAlbums = seeds.mapNotNull { it.albumId.takeIf(String::isNotBlank) }.toSet()
        val namesById = input.songs.associate { song ->
            song.id to artistNames(song, input).map(::recommendationArtistKey).toSet()
        }
        val titleKeysById = input.songs.associate { song ->
            song.id to recommendationTrackKey(song.title)
        }
        val genreKeysById = input.songs.associate { song ->
            song.id to GenreUtils.splitGenres(song.genre).map(::recommendationGenreMatchKey)
                .filter { it.isNotEmpty() }.toSet()
        }
        val onlineEnabled = input.openSuggestionsEnabled || input.lastFmEnabled
        val activeSignals = if (onlineEnabled) signals else LastFmRecommendationSignals()

        fun lastFmScore(song: Song): Double {
            val artists = namesById[song.id].orEmpty()
            val titleKey = titleKeysById[song.id].orEmpty()
            val genres = genreKeysById[song.id].orEmpty()
            var s = 0.0
            val trackSim = artists.maxOfOrNull { a -> activeSignals.similarTracks[a to titleKey] ?: 0.0 } ?: 0.0
            val artistSim = artists.maxOfOrNull { a -> activeSignals.similarArtists[a] ?: 0.0 } ?: 0.0
            val tagTrack = artists.maxOfOrNull { a -> activeSignals.tagTracks[a to titleKey] ?: 0.0 } ?: 0.0
            val tagArtist = artists.maxOfOrNull { a -> activeSignals.tagArtists[a] ?: 0.0 } ?: 0.0
            val tagHits = genres.count { it in activeSignals.tagKeys }.coerceAtMost(2)
            val userTrack = artists.maxOfOrNull { a -> activeSignals.topUserTracks[a to titleKey] ?: 0.0 } ?: 0.0
            val userArtist = artists.maxOfOrNull { a -> activeSignals.topUserArtists[a] ?: 0.0 } ?: 0.0
            if (trackSim > 0.0) s += 10.0 + 4.0 * trackSim
            if (artistSim > 0.0) s += 7.0 + 3.0 * artistSim
            if (tagTrack > 0.0) s += 5.5 + 2.0 * tagTrack
            if (tagArtist > 0.0) s += 4.5 + 1.5 * tagArtist
            if (tagHits > 0) s += tagHits * 2.5
            if (userTrack > 0.0) s += 4.0 + 2.0 * userTrack
            if (userArtist > 0.0) s += 2.5 + 1.5 * userArtist
            return s
        }

        val lastFmMatchedIds = if (!activeSignals.isEmpty) {
            input.songs.filter { lastFmScore(it) > 0.0 }.mapTo(hashSetOf()) { it.id }
        } else emptySet()

        fun score(song: Song): Double {
            val lfm = lastFmScore(song)
            if (lfm > 0.0) return 100.0 + lfm
            return when {
                namesById[song.id].orEmpty().any { it in seedArtists } -> 3.0
                song.albumId.isNotBlank() && song.albumId in seedAlbums -> 2.0
                song.id in input.favoriteIds -> 1.0
                else -> 0.0
            }
        }
        // Keep recent songs out while there are unheard alternatives, comparing occurrence-independent IDs.
        val candidates = input.songs.distinctBy { it.id }.filter { it.id !in recentIds }
            .ifEmpty { input.songs.distinctBy { it.id } }
        val byId = candidates.associateBy { it.id }
        val kept = if (rotateRecommendations) emptyList() else old.recommendations.mapNotNull { byId[it.id] }
        val keptIds = kept.mapTo(hashSetOf()) { it.id }
        val recommendations = (kept + candidates.filter { it.id !in keptIds }.shuffled(random).sortedByDescending(::score))
            .take(input.recommendedCount.coerceAtLeast(1))
        return HomeFeedSnapshot(
            albums,
            recommendations,
            onlineEnabled && recommendations.any { it.id in lastFmMatchedIds }
        )
    }

    companion object {
        const val FRESHNESS_MS = 6 * 60 * 60_000L
        private val DEFAULT_SIMILAR_ARTISTS: suspend (String, String) -> Set<String> = { key, artist ->
            LastFmRecommendations.shared.similarArtists(key, artist)
        }
    }
}
