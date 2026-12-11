/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

/** The platform media session and external status broadcasts have independent consumers. */
internal data class MediaLyricsDelivery(val metadata: Boolean, val broadcast: Boolean) {
    val needsTiming: Boolean get() = metadata || broadcast
}

internal fun mediaLyricsDelivery(
    enabled: Boolean,
    pauseWithScreenOff: Boolean,
    interactive: Boolean,
    activeOutputCompatibility: Boolean,
    broadcastEnabled: Boolean,
): MediaLyricsDelivery = MediaLyricsDelivery(
    metadata = enabled && (interactive || !pauseWithScreenOff || activeOutputCompatibility),
    broadcast = enabled && broadcastEnabled,
)
