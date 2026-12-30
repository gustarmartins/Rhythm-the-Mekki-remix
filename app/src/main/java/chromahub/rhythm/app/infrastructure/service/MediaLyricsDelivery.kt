/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

/**
 * The platform media session, phone media notification, and external status broadcasts have
 * independent consumers. Bluetooth compatibility outputs still need session metadata while the
 * screen is off without re-posting the phone notification for every lyric line.
 */
internal data class MediaLyricsDelivery(
    val metadata: Boolean,
    val broadcast: Boolean,
    val notification: Boolean = metadata,
) {
    val needsTiming: Boolean get() = metadata || broadcast
    val suppressPhoneNotificationLyrics: Boolean get() = metadata && !notification
}

internal fun mediaLyricsDelivery(
    enabled: Boolean,
    pauseWithScreenOff: Boolean,
    interactive: Boolean,
    activeOutputCompatibility: Boolean,
    broadcastEnabled: Boolean,
): MediaLyricsDelivery {
    val phoneVisible = enabled && (interactive || !pauseWithScreenOff)
    return MediaLyricsDelivery(
        metadata = phoneVisible || (enabled && activeOutputCompatibility),
        broadcast = enabled && broadcastEnabled,
        notification = phoneVisible,
    )
}
