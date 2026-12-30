/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import android.os.Bundle
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MediaNotificationLyricGateTest {
    private fun snapshot(
        startInForegroundRequired: Boolean = true,
        hasMediaItem: Boolean = true,
        mediaId: String? = "song-1",
        entryToken: String? = "tok-1",
        playbackState: Int = Player.STATE_READY,
        playWhenReady: Boolean = true,
        isPlaying: Boolean = true,
        playbackSuppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE,
        canPlayPause: Boolean = true,
        canSkipPrevious: Boolean = true,
        canSkipNext: Boolean = true,
        hasPrevious: Boolean = true,
        hasNext: Boolean = true,
        shuffleModeEnabled: Boolean = false,
        repeatMode: Int = Player.REPEAT_MODE_OFF,
        customLayoutRevision: Long = 1L,
        artworkKey: String? = "content://art/1",
        canonicalTitle: String = "Track One",
        canonicalArtist: String = "Artist One",
        canonicalAlbum: String = "Album One",
        playbackSpeed: Float = 1f,
    ) = MediaNotificationSnapshot(
        startInForegroundRequired = startInForegroundRequired,
        hasMediaItem = hasMediaItem,
        mediaId = mediaId,
        entryToken = entryToken,
        playbackState = playbackState,
        playWhenReady = playWhenReady,
        isPlaying = isPlaying,
        playbackSuppressionReason = playbackSuppressionReason,
        canPlayPause = canPlayPause,
        canSkipPrevious = canSkipPrevious,
        canSkipNext = canSkipNext,
        hasPrevious = hasPrevious,
        hasNext = hasNext,
        shuffleModeEnabled = shuffleModeEnabled,
        repeatMode = repeatMode,
        customLayoutRevision = customLayoutRevision,
        artworkKey = artworkKey,
        canonicalTitle = canonicalTitle,
        canonicalArtist = canonicalArtist,
        canonicalAlbum = canonicalAlbum,
        playbackSpeed = playbackSpeed,
    )

    @Test
    fun screenOffCompatibilityLyricUpdatesSkipPhoneNotificationAndRefreshOnWake() {
        val gate = MediaNotificationLyricGate()
        val snap = snapshot()

        // Initial post while screen is on.
        assertNotNull(gate.beginUpdate(snap, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = false))
        assertFalse(gate.consumeDeferredRefresh())

        // Screen turns off while Bluetooth compatibility mode keeps updating lyric lines (~1/sec).
        repeat(12) {
            assertNull(gate.beginUpdate(snap, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
        }

        // Screen wakes up -> one immediate catch-up refresh, then idempotent.
        assertTrue(gate.consumeDeferredRefresh())
        assertFalse(gate.consumeDeferredRefresh())
        assertNotNull(gate.beginUpdate(snap, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = false))
    }

    @Test
    fun screenOnNeverSuppressesLyricNotificationUpdates() {
        val gate = MediaNotificationLyricGate()
        val snap = snapshot()

        assertNotNull(gate.beginUpdate(snap, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = false))
        assertNotNull(gate.beginUpdate(snap, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = false))
        assertFalse(gate.consumeDeferredRefresh())
    }

    @Test
    fun trackChangeAndTransportChangesWhileScreenOffStillPostNotificationOnce() {
        val gate = MediaNotificationLyricGate()
        val song1 = snapshot()
        assertNotNull(gate.beginUpdate(song1, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = false))

        // Lyric tick on song 1 is suppressed.
        assertNull(gate.beginUpdate(song1, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Track advances to song 2 while screen is off -> posts once, then suppresses song 2 lyrics.
        val song2 = snapshot(mediaId = "song-2", entryToken = "tok-2", canonicalTitle = "Track Two", artworkKey = "content://art/2")
        assertNotNull(gate.beginUpdate(song2, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
        assertNull(gate.beginUpdate(song2, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Same song queued again with a new occurrence token posts once.
        val song2Duplicate = song2.copy(entryToken = "tok-3")
        assertNotNull(gate.beginUpdate(song2Duplicate, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Steering-wheel pause and resume while screen is off each post once.
        val paused = song2Duplicate.copy(playWhenReady = false, isPlaying = false)
        assertNotNull(gate.beginUpdate(paused, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
        val resumed = song2Duplicate.copy(playWhenReady = true, isPlaying = true)
        assertNotNull(gate.beginUpdate(resumed, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Waking up still refreshes to show live lyrics instead of the screen-off canonical fallback.
        assertTrue(gate.consumeDeferredRefresh())
    }

    @Test
    fun foregroundLifecycleAndDemotionAreNeverSuppressed() {
        val gate = MediaNotificationLyricGate()
        val playing = snapshot(startInForegroundRequired = true)

        // First post while already screen off must still promote foreground service.
        assertNotNull(gate.beginUpdate(playing, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = true))
        // If Media3 has not yet transitioned isPlaybackOngoing to true, do not suppress.
        assertNotNull(gate.beginUpdate(playing, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = true))
        // Once ongoing, lyric updates are skipped.
        assertNull(gate.beginUpdate(playing, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Paused foreground timeout expires: startInForegroundRequired flips true -> false -> must post.
        val demoted = playing.copy(startInForegroundRequired = false)
        assertNotNull(gate.beginUpdate(demoted, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Re-promotion flips false -> true -> must post.
        assertNotNull(gate.beginUpdate(playing, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = true))
    }

    @Test
    fun idleEndedEmptyOrRemovedSessionAlwaysPostsAndClearsSnapshot() {
        val gate = MediaNotificationLyricGate()
        val playing = snapshot()
        assertNotNull(gate.beginUpdate(playing, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = false))

        assertNotNull(gate.beginUpdate(playing.copy(playbackState = Player.STATE_ENDED), isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
        assertNotNull(gate.beginUpdate(playing.copy(playbackState = Player.STATE_IDLE), isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
        // After STATE_IDLE cleared the snapshot, returning to READY must post.
        assertNotNull(gate.beginUpdate(playing, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        assertNotNull(gate.beginUpdate(playing.copy(hasMediaItem = false), isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
        assertNotNull(gate.beginUpdate(playing, isPlaybackOngoing = true, isSessionAdded = false, suppressLyricUpdates = true))
    }

    @Test
    fun actionsArtworkCustomLayoutAndCanonicalMetadataChangesStillPost() {
        val gate = MediaNotificationLyricGate()
        val base = snapshot()
        assertNotNull(gate.beginUpdate(base, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = false))

        val changedArtwork = base.copy(artworkKey = "content://art/updated")
        assertNotNull(gate.beginUpdate(changedArtwork, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        val changedCustomLayout = changedArtwork.copy(customLayoutRevision = 2L)
        assertNotNull(gate.beginUpdate(changedCustomLayout, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        val changedNext = changedCustomLayout.copy(hasNext = false)
        assertNotNull(gate.beginUpdate(changedNext, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        val changedStreamTitle = changedNext.copy(canonicalTitle = "New Radio Song")
        assertNotNull(gate.beginUpdate(changedStreamTitle, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
    }

    @Test
    fun failedPostOrPlaceholderNotificationInvalidatesSuppression() {
        val gate = MediaNotificationLyricGate()
        val snap = snapshot()

        val firstGen = gate.beginUpdate(snap, isPlaybackOngoing = false, isSessionAdded = true, suppressLyricUpdates = true)
        assertNotNull(firstGen)
        // Failure of latest generation forces retry.
        gate.onPostFailed(firstGen!!)
        val secondGen = gate.beginUpdate(snap, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true)
        assertNotNull(secondGen)

        // Obsolete failure from firstGen must not invalidate secondGen.
        gate.onPostFailed(firstGen)
        assertNull(gate.beginUpdate(snap, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))

        // Placeholder notification posted directly to NOTIFICATION_ID invalidates cached Media3 post.
        gate.invalidatePostedNotification()
        assertNotNull(gate.beginUpdate(snap, isPlaybackOngoing = true, isSessionAdded = true, suppressLyricUpdates = true))
    }

    @Test
    fun resolveNotificationContentTextUsesCanonicalMetadataOnlyWhenHidingLyrics() {
        val extras = Bundle().apply {
            putString("orig_title", "Real Song Title")
            putString("orig_artist", "Real Artist")
        }
        val metadata = MediaMetadata.Builder()
            .setTitle("Current lyric line")
            .setArtist("Real Song Title - Real Artist")
            .setExtras(extras)
            .build()

        assertEquals(
            "Current lyric line" to "Real Song Title - Real Artist",
            resolveNotificationContentText(metadata, hideLyrics = false, "orig_title", "orig_artist")
        )
        assertEquals(
            "Real Song Title" to "Real Artist",
            resolveNotificationContentText(metadata, hideLyrics = true, "orig_title", "orig_artist")
        )

        val noOriginals = MediaMetadata.Builder()
            .setTitle("Live Stream")
            .setArtist("Station")
            .build()
        assertEquals(
            "Live Stream" to "Station",
            resolveNotificationContentText(noOriginals, hideLyrics = true, "orig_title", "orig_artist")
        )
    }
}
