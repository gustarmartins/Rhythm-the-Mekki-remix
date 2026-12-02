package chromahub.rhythm.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothMetadataRateLimiterTest {
    private val limiter = BluetoothMetadataRateLimiter(defaultMinimumIntervalMs = 1_500L)

    @Test
    fun coalescesRapidLineChangesAndEventuallyPublishesTheLatestLine() {
        assertTrue(limiter.shouldPublish("song", "first", 0L))
        assertFalse(limiter.shouldPublish("song", "second", 350L))
        assertFalse(limiter.shouldPublish("song", "third", 700L))
        assertTrue(limiter.shouldPublish("song", "third", 1_500L))
        assertFalse(limiter.shouldPublish("song", "third", 1_850L))
    }

    @Test
    fun publishesTheFirstLineOfANewSongImmediately() {
        assertTrue(limiter.shouldPublish("first", "line", 0L))
        assertTrue(limiter.shouldPublish("second", "line", 100L))
    }

    @Test
    fun fastPresetCanLowerIntervalWithoutChangingConservativeDefault() {
        assertTrue(limiter.shouldPublish("song", "first", 0L))
        assertFalse(
            limiter.shouldPublish(
                songId = "song",
                line = "second",
                nowMs = 350L,
                minimumIntervalMs = 400L
            )
        )
        assertTrue(
            limiter.shouldPublish(
                songId = "song",
                line = "second",
                nowMs = 400L,
                minimumIntervalMs = 400L
            )
        )
    }

    @Test
    fun minChunkHoldHoldsDisplayedPieceLongerThanUpdateIntervalWithoutDelayingNewSongs() {
        // Song starts with blank/title -> first lyric publishes immediately
        assertTrue(
            limiter.shouldPublish(
                songId = "song-1",
                line = null,
                nowMs = 0L,
                minimumIntervalMs = 750L,
                minChunkHoldMs = 1_050L
            )
        )
        // Transition from blank/title to first lyric line uses minimumIntervalMs (750ms), not minChunkHoldMs
        assertTrue(
            limiter.shouldPublish(
                songId = "song-1",
                line = "piece 1",
                nowMs = 750L,
                minimumIntervalMs = 750L,
                minChunkHoldMs = 1_050L
            )
        )
        // Replacing a displayed piece before minChunkHoldMs (1050ms) is held even after 750ms
        assertFalse(
            limiter.shouldPublish(
                songId = "song-1",
                line = "piece 2",
                nowMs = 1_550L,
                minimumIntervalMs = 750L,
                minChunkHoldMs = 1_050L
            )
        )
        // Once minChunkHoldMs has elapsed (750 + 1050 = 1800), piece 2 publishes
        assertTrue(
            limiter.shouldPublish(
                songId = "song-1",
                line = "piece 2",
                nowMs = 1_800L,
                minimumIntervalMs = 750L,
                minChunkHoldMs = 1_050L
            )
        )
        // New song publishes immediately regardless of minChunkHoldMs
        assertTrue(
            limiter.shouldPublish(
                songId = "song-2",
                line = "new song piece",
                nowMs = 1_900L,
                minimumIntervalMs = 750L,
                minChunkHoldMs = 1_050L
            )
        )
    }
}
