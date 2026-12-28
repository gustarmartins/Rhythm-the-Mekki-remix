package chromahub.rhythm.app.infrastructure.service

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class LibraryQueueContinuationTest {
    @Test fun shortMostPlayedContextContinuesWithRemainingDeviceLibrary() {
        val library = (1..1905).map { "song$it" }
        val plan = planLibraryContinuation(library, library.take(5), "song5")
        assertEquals(1900, plan.songIds.size)
        assertEquals(library.drop(5).toSet(), plan.songIds.toSet())
        assertNotEquals(library.drop(5), plan.songIds)
        assertFalse(plan.startsNewCycle)
    }
    @Test fun queuedManualRequestsAreNotDuplicatedByTheLibraryPool() {
        val plan = planLibraryContinuation(listOf("Medicina", "Jump", "Brave", "Jet Rocket", "More"),
            listOf("Medicina", "Jump", "Brave", "Jet Rocket"), "Medicina")
        assertEquals(listOf("More"), plan.songIds)
    }
    @Test fun exhaustedLibraryStartsAnotherCycleWithoutImmediatelyRepeatingCurrentSong() {
        val library = listOf("one", "two", "three")
        val plan = planLibraryContinuation(library, listOf("three"), "three", playedIds = library.toSet())
        assertEquals(setOf("one", "two"), plan.songIds.toSet())
        assertTrue(plan.startsNewCycle)
    }
    @Test fun aSingleAvailableSongCanContinuePlaying() {
        assertEquals(listOf("only"), planLibraryContinuation(listOf("only"), listOf("only"), "only").songIds)
    }
    @Test fun removedOrUnavailableSongsDoNotReappear() {
        assertEquals(listOf("available"), planLibraryContinuation(listOf("available"), listOf("missing"), "missing").songIds)
    }
    @Test fun emptyLibraryDoesNotClearOrReplaceExistingQueue() {
        assertTrue(planLibraryContinuation(emptyList(), listOf("queued"), "queued").songIds.isEmpty())
    }
    @Test fun duplicateDatabaseIdsDoNotInflateTheContinuation() {
        assertEquals(listOf("next"), planLibraryContinuation(listOf("next", "next"), listOf("current"), "current").songIds)
    }

    @Test fun sameSearchLaunchDoesNotRecreateAnAlphabeticalOrPopularitySequence() {
        val library = (1..2000).map { "song$it" }
        val first = planLibraryContinuation(library, listOf("song700"), "song700", random = Random(1))
        val second = planLibraryContinuation(library, listOf("song700"), "song700", random = Random(2))
        assertEquals(1999, first.songIds.size)
        assertEquals(first.songIds.toSet(), second.songIds.toSet())
        assertNotEquals(first.songIds.take(50), second.songIds.take(50))
    }

    @Test fun replacingSearchQueuesStillTraversesAllTwoThousandSongsBeforeRepeating() {
        val library = (1..2000).map { "song$it" }
        val played = linkedSetOf("song1")
        var current = "song1"
        repeat(41) { launch ->
            val plan = planLibraryContinuation(library, listOf(current), current,
                playedIds = played.toSet(), allowNewCycle = false, random = Random(launch))
            val heard = plan.songIds.take(49)
            assertTrue(heard.none { it in played })
            played.addAll(heard)
            current = heard.lastOrNull() ?: current
        }
        assertEquals(library.toSet(), played)
        val next = planLibraryContinuation(library, listOf(current), current,
            playedIds = played, random = Random(42))
        assertTrue(next.startsNewCycle)
        assertEquals(1999, next.songIds.size)
        assertFalse(current in next.songIds)
    }

    @Test fun offeringATailDoesNotMarkUnplayedSongsAsHeard() {
        val library = (1..2000).map { "song$it" }
        val played = setOf("song1", "song2")
        val offered = planLibraryContinuation(library, listOf("song2"), "song2", playedIds = played)
        val replacement = planLibraryContinuation(library, listOf("song3"), "song3", playedIds = played)
        assertEquals(offered.songIds.toSet() - "song3", replacement.songIds.toSet())
    }

    @Test fun compactedHistoryAndNewQueueKeepCycleExclusions() {
        val library = (1..2000).map { "song$it" }
        val plan = planLibraryContinuation(library, listOf("song1500"), "song1500",
            playedIds = library.take(1500).toSet())
        assertEquals(library.drop(1500).toSet(), plan.songIds.toSet())
        assertFalse(plan.startsNewCycle)
    }

    @Test fun contextBuilderDoesNotResetCycleWhileItsListStillHasUnplayedSongs() {
        val plan = planLibraryContinuation(listOf("a", "b", "c"), listOf("b", "c"), "b",
            playedIds = setOf("a"), allowNewCycle = false)
        assertTrue(plan.songIds.isEmpty())
        assertFalse(plan.startsNewCycle)
    }

    @Test fun playedHistoryIsNotTreatedAsAnUpcomingQueueInLaterCycles() {
        val library = (1..2000).map { "song$it" }
        val first = planLibraryContinuation(library, listOf("song2000"), "song2000",
            playedIds = library.toSet(), random = Random(1))
        val secondCurrent = first.songIds.last()
        val second = planLibraryContinuation(library, listOf(secondCurrent), secondCurrent,
            playedIds = library.toSet(), random = Random(2))
        assertTrue(first.startsNewCycle && second.startsNewCycle)
        assertNotEquals(first.songIds.take(50), second.songIds.take(50))
        assertEquals(library.toSet() - secondCurrent, second.songIds.toSet())
    }

    @Test fun suggestionsCannotShrinkTheLibraryToRelatedArtists() {
        val library = (1..2000).map { "song$it" }
        val related = library.take(500).toSet()
        val plan = planLibraryContinuation(library, emptyList(), null,
            preferredIds = related, random = Random(5))
        assertEquals(library.toSet(), plan.songIds.toSet())
        assertEquals(13, plan.songIds.take(50).count { it in related })
        assertEquals(2000, plan.songIds.size)
    }

    @Test fun playedRecommendationsAndQueuedManualDuplicatesRemainExcluded() {
        val plan = planLibraryContinuation(listOf("a", "b", "c", "d", "e"), listOf("b", "b", "d"), "b",
            playedIds = setOf("a"), preferredIds = setOf("a", "b", "d", "missing"))
        assertEquals(setOf("c", "e"), plan.songIds.toSet())
    }

    @Test fun newlyAddedSongPlaysBeforeResettingAnOtherwiseExhaustedCycle() {
        val plan = planLibraryContinuation(listOf("a", "b", "new"), listOf("b"), "b", playedIds = setOf("a", "b", "deleted"))
        assertEquals(listOf("new"), plan.songIds)
        assertFalse(plan.startsNewCycle)
    }

    @Test fun skippedSearchPrefixRemainsEligibleOnceSelectedContextFinishes() {
        val plan = planLibraryContinuation(listOf("first", "second", "selected", "last"), listOf("last"), "last",
            playedIds = setOf("selected", "last"))
        assertEquals(setOf("first", "second"), plan.songIds.toSet())
    }

    @Test fun staleCachedRowsCannotBringExcludedFoldersBackIntoAutomaticPlayback() {
        val scope = chromahub.rhythm.app.core.domain.scan.MediaScanScope(
            "WHITELIST", setOf("flac", "mp3"), 30_000L,
            setOf("/storage/emulated/0/Music"), emptySet(), emptySet(), setOf("hidden"))
        val rows = listOf(
            Triple("playing", "/sdcard/Music/current.flac", 180_000L),
            Triple("next", "/sdcard/Music/next.mp3", 180_000L),
            Triple("recording", "/sdcard/Recordings/voice.mp3", 180_000L),
            Triple("hidden", "/sdcard/Music/hidden.mp3", 180_000L),
            Triple("short", "/sdcard/Music/short.mp3", 2_000L),
            Triple("format", "/sdcard/Music/other.wav", 180_000L))
        val library = rows.filter { (id, path, duration) -> scope.includes(id, path, duration) }.map { it.first }
        assertEquals(listOf("next"), planLibraryContinuation(library, listOf("playing"), "playing").songIds)
        val emptyScope = scope.copy(whitelistedFolders = emptySet())
        assertTrue(rows.none { (id, path, duration) -> emptyScope.includes(id, path, duration) })
    }

    @Test fun smartRadioPrioritizesLastFmTracksArtistsAndThemesAndSpacesSameArtist() {
        val metas = listOf(
            LibrarySongMeta("seed", "jennie", setOf("jennie"), "power trip", setOf("pop")),
            LibrarySongMeta("j1", "jennie", setOf("jennie"), "solo", setOf("kpop")),
            LibrarySongMeta("j2", "jennie", setOf("jennie"), "mantra", setOf("kpop")),
            LibrarySongMeta("bp1", "blackpink", setOf("blackpink", "selena gomez"), "ice cream", setOf("kpop")),
            LibrarySongMeta("aespa1", "aespa", setOf("aespa"), "drama", setOf("kpop")),
            LibrarySongMeta("vg1", "newjeans", setOf("newjeans"), "gods", setOf("videogame")),
            LibrarySongMeta("fav1", "daft punk", setOf("daft punk"), "one more time", setOf("electronic")),
            LibrarySongMeta("other1", "huey lewis", setOf("huey lewis"), "the power of love", setOf("rock")),
            LibrarySongMeta("other2", "laura branigan", setOf("laura branigan"), "power of love", setOf("pop80s"))
        )
        val signals = chromahub.rhythm.app.infrastructure.network.LastFmRecommendationSignals(
            similarTracks = mapOf(("aespa" to "drama") to 0.92, ("blackpink" to "ice cream") to 0.88),
            similarArtists = mapOf("blackpink" to 0.95, "aespa" to 0.80),
            tagKeys = setOf("kpop", "videogame"),
            tagArtists = mapOf("newjeans" to 0.9),
            tagTracks = mapOf(("newjeans" to "gods") to 0.95),
            topUserArtists = mapOf("daft punk" to 1.0),
            topUserTracks = mapOf(("daft punk" to "one more time") to 1.0),
            seedArtists = setOf("jennie")
        )
        val scored = scoreLibraryCandidates(metas, setOf("jennie"), setOf("pop"), "SMART", signals)
        val plan = planLibraryContinuation(
            libraryIds = metas.map { it.id },
            queuedIds = listOf("seed"),
            currentId = "seed",
            scores = scored.scores,
            artistKeysById = metas.associate { it.id to it.primaryArtistKey },
            bridgeIds = scored.bridgeIds,
            mixStyle = LibraryMixStyle.RADIO,
            random = Random(7)
        )
        // Entire library survives, seed excluded.
        assertEquals(metas.map { it.id }.toSet() - "seed", plan.songIds.toSet())
        // Top 5 must be Last.fm/theme vibe matches — never the unrelated "Power of Love" 80s tracks!
        val topFive = plan.songIds.take(5).toSet()
        assertFalse("other1" in topFive)
        assertFalse("other2" in topFive)
        assertTrue("bp1" in topFive && "aespa1" in topFive && "vg1" in topFive)
        // Same-artist tracks j1 and j2 should not sit back-to-back while alternatives exist.
        val j1Idx = plan.songIds.indexOf("j1")
        val j2Idx = plan.songIds.indexOf("j2")
        assertTrue(kotlin.math.abs(j1Idx - j2Idx) > 1)
        // Personal favorite bridge track appears ahead of completely unrelated random songs.
        assertTrue(plan.songIds.indexOf("fav1") < plan.songIds.indexOf("other1"))
        assertTrue(plan.songIds.indexOf("fav1") < plan.songIds.indexOf("other2"))
    }

    @Test fun genreAndArtistModesUseDistinctSignalsAndRandomStaysUnbiased() {
        val metas = listOf(
            LibrarySongMeta("seed", "jennie", setOf("jennie"), "power trip", setOf("pop")),
            LibrarySongMeta("sameArtist", "jennie", setOf("jennie"), "solo", setOf("kpop")),
            LibrarySongMeta("themeTrack", "riot", setOf("riot"), "legends never die", setOf("videogame")),
            LibrarySongMeta("other", "laura branigan", setOf("laura branigan"), "power of love", setOf("rock"))
        )
        val signals = chromahub.rhythm.app.infrastructure.network.LastFmRecommendationSignals(
            tagKeys = setOf("videogame"),
            tagArtists = mapOf("riot" to 0.9),
            similarArtists = mapOf("jennie" to 0.9)
        )
        val artistScores = scoreLibraryCandidates(metas, setOf("jennie"), setOf("pop"), "ARTIST_FIRST", signals)
        assertTrue((artistScores.scores["sameArtist"] ?: 0.0) > (artistScores.scores["themeTrack"] ?: 0.0))

        val genreScores = scoreLibraryCandidates(metas, setOf("jennie"), setOf("pop"), "GENRE_FIRST", signals)
        assertTrue((genreScores.scores["themeTrack"] ?: 0.0) > (genreScores.scores["sameArtist"] ?: 0.0))

        val randomScores = scoreLibraryCandidates(metas, setOf("jennie"), setOf("pop"), "RANDOM", signals)
        assertTrue(randomScores.scores.isEmpty())
        assertTrue(randomScores.bridgeIds.isEmpty())
    }

    @Test fun contextQueuePreferenceUpgradesOldRandomDefaultWhenLastFmActiveOnlyIfNotExplicit() {
        assertEquals(
            "SMART",
            chromahub.rhythm.app.shared.data.model.resolveContextQueuePreference("RANDOM", explicit = false, lastFmActive = true)
        )
        assertEquals(
            "RANDOM",
            chromahub.rhythm.app.shared.data.model.resolveContextQueuePreference("RANDOM", explicit = true, lastFmActive = true)
        )
        assertEquals(
            "RANDOM",
            chromahub.rhythm.app.shared.data.model.resolveContextQueuePreference("RANDOM", explicit = false, lastFmActive = false)
        )
        assertEquals(
            "GENRE_FIRST",
            chromahub.rhythm.app.shared.data.model.resolveContextQueuePreference("GENRE_FIRST", explicit = true, lastFmActive = true)
        )
        assertEquals(
            "ARTIST_FIRST",
            chromahub.rhythm.app.shared.data.model.resolveContextQueuePreference("ARTIST_FIRST", explicit = false, lastFmActive = true)
        )
    }
}
