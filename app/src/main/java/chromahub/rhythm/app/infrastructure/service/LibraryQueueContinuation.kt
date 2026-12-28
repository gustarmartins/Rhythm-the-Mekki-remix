/* SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later */

package chromahub.rhythm.app.infrastructure.service

import chromahub.rhythm.app.infrastructure.network.LastFmRecommendationSignals
import kotlin.math.max
import kotlin.random.Random

internal enum class LibraryMixStyle {
    /** Classic exploration: 1 preferred song every 4 slots, rest random unvisited library. */
    BALANCED_EXPLORE,
    /** Vibe-first radio: ranked Last.fm/local matches with artist-spacing and personal-hit breathing. */
    RADIO
}

internal data class LibrarySongMeta(
    val id: String,
    val primaryArtistKey: String,
    val artistKeys: Set<String>,
    val titleKey: String,
    val genreKeys: Set<String>
)

internal data class LibraryCandidateScores(
    val scores: Map<String, Double>,
    val bridgeIds: Set<String>
)

internal data class LibraryContinuationPlan(val songIds: List<String>, val startsNewCycle: Boolean)

/**
 * Computes relevance scores and personal-favorite bridge tracks for library radio continuation.
 * Works purely on normalized keys so it is fast, deterministic and easy to test without Android.
 */
internal fun scoreLibraryCandidates(
    candidates: List<LibrarySongMeta>,
    seedArtistKeys: Set<String>,
    seedGenreKeys: Set<String>,
    mode: String,
    signals: LastFmRecommendationSignals?
): LibraryCandidateScores {
    if (mode == "RANDOM") return LibraryCandidateScores(emptyMap(), emptySet())

    val scores = HashMap<String, Double>()
    val bridgeIds = HashSet<String>()
    val simTracks = signals?.similarTracks.orEmpty()
    val simArtists = signals?.similarArtists.orEmpty()
    val tagKeys = signals?.tagKeys.orEmpty()
    val tagArtists = signals?.tagArtists.orEmpty()
    val tagTracks = signals?.tagTracks.orEmpty()
    val userArtists = signals?.topUserArtists.orEmpty()
    val userTracks = signals?.topUserTracks.orEmpty()

    for (song in candidates) {
        val exactTrackSim = song.artistKeys.maxOfOrNull { a -> simTracks[a to song.titleKey] ?: 0.0 } ?: 0.0
        val artistSim = song.artistKeys.maxOfOrNull { a -> simArtists[a] ?: 0.0 } ?: 0.0
        val tagTrackMatch = song.artistKeys.maxOfOrNull { a -> tagTracks[a to song.titleKey] ?: 0.0 } ?: 0.0
        val tagArtistMatch = song.artistKeys.maxOfOrNull { a -> tagArtists[a] ?: 0.0 } ?: 0.0
        val sameArtist = song.artistKeys.any { it in seedArtistKeys }
        val localGenreHits = song.genreKeys.count { it in seedGenreKeys }.coerceAtMost(2)
        val lastFmTagHits = song.genreKeys.count { it in tagKeys }.coerceAtMost(2)
        val userTrackAffinity = song.artistKeys.maxOfOrNull { a -> userTracks[a to song.titleKey] ?: 0.0 } ?: 0.0
        val userArtistAffinity = song.artistKeys.maxOfOrNull { a -> userArtists[a] ?: 0.0 } ?: 0.0

        val isPersonalFavorite = userTrackAffinity > 0.0 || userArtistAffinity > 0.0
        if (isPersonalFavorite) bridgeIds.add(song.id)

        val vibeScore = when (mode) {
            "ARTIST_FIRST" -> {
                var s = 0.0
                if (sameArtist) s += 6.0
                if (artistSim > 0.0) s += 3.0 + 4.0 * artistSim
                if (exactTrackSim > 0.0) s += 2.0 + 2.0 * exactTrackSim
                if (s > 0.0) {
                    s += userTrackAffinity * 1.5 + userArtistAffinity * 0.8
                }
                s
            }
            "GENRE_FIRST" -> {
                var s = 0.0
                if (localGenreHits > 0) s += localGenreHits * 2.5
                if (lastFmTagHits > 0) s += lastFmTagHits * 2.2
                if (tagTrackMatch > 0.0) s += 3.0 + 2.0 * tagTrackMatch
                if (tagArtistMatch > 0.0) s += 2.0 + 2.0 * tagArtistMatch
                if (exactTrackSim > 0.0) s += 1.5 + 1.5 * exactTrackSim
                if (s > 0.0) {
                    s += userTrackAffinity * 1.5 + userArtistAffinity * 0.8
                }
                s
            }
            else -> { // SMART (Spotify-like Last.fm radio + theme + personal affinity)
                var s = 0.0
                if (exactTrackSim > 0.0) s += 6.0 + 4.0 * exactTrackSim
                if (artistSim > 0.0) s += 3.5 + 3.5 * artistSim
                if (tagTrackMatch > 0.0) s += 2.5 + 2.0 * tagTrackMatch
                if (tagArtistMatch > 0.0) s += 1.5 + 2.0 * tagArtistMatch
                if (lastFmTagHits > 0) s += lastFmTagHits * 1.6
                if (localGenreHits > 0 && (signals == null || signals.isEmpty || lastFmTagHits == 0)) {
                    s += localGenreHits * 1.4
                }
                if (sameArtist) s += 2.8
                if (s > 0.0) {
                    // Boost user's go-to songs inside the vibe without overwhelming unrelated favorites.
                    s += userTrackAffinity * 2.5 + userArtistAffinity * 1.2
                }
                s
            }
        }

        if (vibeScore > 0.0) {
            scores[song.id] = max(vibeScore, 0.1)
        }
    }

    return LibraryCandidateScores(scores = scores, bridgeIds = bridgeIds)
}

/**
 * Draw from the whole library, without replacement. [queuedIds] is the selected context or
 * pending queue, not retained playback history. Only actually visited songs enter [playedIds].
 * Context builders permit a new cycle only after all available songs were actually visited;
 * merely including the remaining songs in a selected list does not exhaust that cycle.
 */
internal fun planLibraryContinuation(
    libraryIds: List<String>,
    queuedIds: List<String>,
    currentId: String?,
    playedIds: Set<String> = emptySet(),
    preferredIds: Set<String> = emptySet(),
    allowNewCycle: Boolean = true,
    random: Random = Random.Default,
    scores: Map<String, Double> = emptyMap(),
    artistKeysById: Map<String, String> = emptyMap(),
    bridgeIds: Set<String> = emptySet(),
    mixStyle: LibraryMixStyle = LibraryMixStyle.BALANCED_EXPLORE
): LibraryContinuationPlan {
    val library = libraryIds.filter { it.isNotBlank() }.distinct()
    if (library.isEmpty()) return LibraryContinuationPlan(emptyList(), false)
    val excluded = queuedIds.toHashSet().apply { currentId?.let(::add) }
    val available = library.filterNot { it in excluded }
    val fresh = available.filterNot { it in playedIds }
    val currentArtist = currentId?.let { artistKeysById[it] }.orEmpty()
    if (fresh.isNotEmpty()) {
        return LibraryContinuationPlan(
            mixLibrarySongs(fresh, preferredIds, scores, artistKeysById, bridgeIds, currentArtist, mixStyle, random),
            false
        )
    }
    if (!allowNewCycle) return LibraryContinuationPlan(emptyList(), false)
    val nextCycle = if (library.size == 1 && library.single() == currentId) library else available
    return LibraryContinuationPlan(
        mixLibrarySongs(nextCycle, preferredIds, scores, artistKeysById, bridgeIds, currentArtist, mixStyle, random),
        nextCycle.isNotEmpty()
    )
}

private fun mixLibrarySongs(
    ids: List<String>,
    preferredIds: Set<String>,
    scores: Map<String, Double>,
    artistKeysById: Map<String, String>,
    bridgeIds: Set<String>,
    currentArtistKey: String,
    mixStyle: LibraryMixStyle,
    random: Random
): List<String> {
    if (mixStyle == LibraryMixStyle.RADIO && (scores.isNotEmpty() || bridgeIds.isNotEmpty())) {
        return mixRadioSongs(ids, scores, artistKeysById, bridgeIds, currentArtistKey, random)
    }
    val shuffled = ids.shuffled(random)
    if (preferredIds.isEmpty()) return shuffled
    val related = ArrayDeque(shuffled.filter { it in preferredIds })
    val other = ArrayDeque(shuffled.filterNot { it in preferredIds })
    return buildList(ids.size) {
        while (related.isNotEmpty() || other.isNotEmpty()) {
            add(if (related.isNotEmpty() && (size % 4 == 0 || other.isEmpty())) related.removeFirst()
                else other.removeFirst())
        }
    }
}

/**
 * Vibe-first ordering with gentle randomization, artist-spacing (avoids repeating the same artist
 * back-to-back while alternatives exist), and occasional personal-favorite bridge songs every 6th
 * slot so the radio breathes and pivots organically when vibes thin out. Every candidate survives.
 */
private fun mixRadioSongs(
    ids: List<String>,
    scores: Map<String, Double>,
    artistKeysById: Map<String, String>,
    bridgeIds: Set<String>,
    currentArtistKey: String,
    random: Random
): List<String> {
    val jitteredScores = HashMap<String, Double>(ids.size)
    val scoredPool = ArrayList<String>()
    val bridgeOnlyPool = ArrayList<String>()
    val restPool = ArrayList<String>()

    for (id in ids) {
        val raw = scores[id] ?: 0.0
        if (raw > 0.0) {
            jitteredScores[id] = raw * (0.75 + 0.50 * random.nextDouble())
            scoredPool.add(id)
        } else if (id in bridgeIds) {
            bridgeOnlyPool.add(id)
        } else {
            restPool.add(id)
        }
    }

    scoredPool.sortByDescending { jitteredScores[it] ?: 0.0 }
    bridgeOnlyPool.shuffle(random)
    restPool.shuffle(random)

    val scoredList = ArrayDeque(scoredPool)
    val bridgeDeque = ArrayDeque(bridgeOnlyPool)
    val remaining = scoredList.toMutableList()
    val result = ArrayList<String>(ids.size)
    val recentArtists = ArrayDeque<String>()
    if (currentArtistKey.isNotBlank()) recentArtists.addLast(currentArtistKey)

    fun recordArtist(id: String) {
        val artist = artistKeysById[id].orEmpty()
        if (artist.isNotBlank()) {
            recentArtists.addLast(artist)
            while (recentArtists.size > 2) recentArtists.removeFirst()
        }
    }

    fun pickNextFrom(pool: MutableList<String>): String? {
        if (pool.isEmpty()) return null
        val bestDistinctIdx = pool.indices.firstOrNull { idx ->
            val artist = artistKeysById[pool[idx]].orEmpty()
            artist.isBlank() || artist !in recentArtists
        }
        val chosenIdx = bestDistinctIdx ?: run {
            val lastArtist = recentArtists.lastOrNull()
            pool.indices.firstOrNull { idx ->
                val artist = artistKeysById[pool[idx]].orEmpty()
                artist.isBlank() || artist != lastArtist
            } ?: 0
        }
        return pool.removeAt(chosenIdx)
    }

    val bridgeRemaining = bridgeDeque.toMutableList()

    while (remaining.isNotEmpty() || bridgeRemaining.isNotEmpty()) {
        val lastArtist = recentArtists.lastOrNull()
        val remainingOnlyRepeatsArtist = lastArtist != null &&
            remaining.isNotEmpty() &&
            remaining.all { artistKeysById[it] == lastArtist } &&
            bridgeRemaining.any { artistKeysById[it] != lastArtist }
        val shouldWeaveBridge = result.isNotEmpty() &&
            ((result.size + 1) % 6 == 0 || remainingOnlyRepeatsArtist) &&
            bridgeRemaining.isNotEmpty()
        val chosen = if (shouldWeaveBridge) {
            pickNextFrom(bridgeRemaining) ?: pickNextFrom(remaining)
        } else {
            pickNextFrom(remaining) ?: pickNextFrom(bridgeRemaining)
        } ?: break
        result.add(chosen)
        recordArtist(chosen)
    }

    result.addAll(restPool)
    return result
}
