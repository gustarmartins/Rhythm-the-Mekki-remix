/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player

/**
 * Non-lyric state represented by the Android media notification and its foreground lifecycle.
 * Two snapshots compare equal only when a notification update carries solely a lyric text change.
 */
internal data class MediaNotificationSnapshot(
    val startInForegroundRequired: Boolean,
    val hasMediaItem: Boolean,
    val mediaId: String?,
    val entryToken: String?,
    val playbackState: Int,
    val playWhenReady: Boolean,
    val isPlaying: Boolean,
    val playbackSuppressionReason: Int,
    val canPlayPause: Boolean,
    val canSkipPrevious: Boolean,
    val canSkipNext: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    val shuffleModeEnabled: Boolean,
    val repeatMode: Int,
    val customLayoutRevision: Long,
    val artworkKey: String?,
    val canonicalTitle: String,
    val canonicalArtist: String,
    val canonicalAlbum: String,
    val playbackSpeed: Float,
)

/**
 * Decouples Bluetooth AVRCP metadata updates from Android notification re-posts while the screen
 * is off. Platform MediaSession metadata still updates on every lyric line for Bluetooth
 * compatibility displays, while phone notifications only post for real track, transport, action,
 * artwork, or foreground-service transitions until the screen wakes up.
 */
internal class MediaNotificationLyricGate {
    private var lastPostedSnapshot: MediaNotificationSnapshot? = null
    private var deferredRefresh = false
    private var postGeneration = 0L

    /**
     * Evaluates whether Media3 should post/update the Android notification now.
     *
     * Returns a non-null post generation token when the update must proceed, or `null` when this
     * callback is a redundant screen-off lyric-only refresh and should be skipped.
     */
    fun beginUpdate(
        snapshot: MediaNotificationSnapshot,
        isPlaybackOngoing: Boolean,
        isSessionAdded: Boolean,
        suppressLyricUpdates: Boolean,
    ): Long? {
        val canSkip = suppressLyricUpdates &&
            isSessionAdded &&
            snapshot.hasMediaItem &&
            snapshot.playbackState != Player.STATE_IDLE &&
            snapshot.playbackState != Player.STATE_ENDED &&
            !(snapshot.startInForegroundRequired && !isPlaybackOngoing) &&
            lastPostedSnapshot != null &&
            lastPostedSnapshot == snapshot

        if (canSkip) {
            deferredRefresh = true
            return null
        }

        val generation = ++postGeneration
        if (!isSessionAdded || !snapshot.hasMediaItem || snapshot.playbackState == Player.STATE_IDLE) {
            lastPostedSnapshot = null
            deferredRefresh = false
        } else {
            lastPostedSnapshot = snapshot
            // If we posted while screen-off lyrics were suppressed (e.g. track change or pause/play
            // with canonical title fallback), remember to refresh once the screen wakes up.
            deferredRefresh = suppressLyricUpdates
        }
        return generation
    }

    /** Clears the last-posted snapshot if an attempted notification post failed. */
    fun onPostFailed(generation: Long) {
        if (generation != postGeneration) return
        lastPostedSnapshot = null
        deferredRefresh = true
    }

    /**
     * Marks the active notification as replaced by a non-Media3 placeholder or switched player,
     * ensuring the next Media3 notification callback always posts.
     */
    fun invalidatePostedNotification() {
        lastPostedSnapshot = null
    }

    /**
     * Returns `true` once when a screen-off lyric update or canonical-title post occurred and the
     * phone notification should now catch up (for example on `ACTION_SCREEN_ON`).
     */
    fun consumeDeferredRefresh(): Boolean {
        if (!deferredRefresh) return false
        deferredRefresh = false
        lastPostedSnapshot = null
        return true
    }
}

/**
 * Resolves the title and text shown on the phone notification. While screen-off phone lyrics are
 * suppressed for a Bluetooth compatibility session, real track/transport updates display the
 * canonical song title and artist rather than a frozen lyric line.
 */
internal fun resolveNotificationContentText(
    metadata: MediaMetadata,
    hideLyrics: Boolean,
    originalTitleKey: String,
    originalArtistKey: String,
): Pair<CharSequence?, CharSequence?> {
    if (!hideLyrics) return metadata.title to metadata.artist
    val extras = metadata.extras
    val canonicalTitle = extras?.getString(originalTitleKey)?.takeIf { it.isNotBlank() }
    val canonicalArtist = extras?.getString(originalArtistKey)?.takeIf { it.isNotBlank() }
    return (canonicalTitle ?: metadata.title) to (canonicalArtist ?: metadata.artist)
}
