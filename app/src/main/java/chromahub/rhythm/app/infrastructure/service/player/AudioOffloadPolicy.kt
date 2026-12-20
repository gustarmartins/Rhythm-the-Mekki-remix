/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import androidx.media3.common.TrackSelectionParameters

internal fun isAudioOffloadEligible(
    audioOffloadActive: Boolean,
    hasActiveJamesPreset: Boolean,
    crossfadeEnabled: Boolean,
    equalizerEnabled: Boolean,
    replayGainEnabled: Boolean,
    bassBoostEnabled: Boolean,
    virtualizerEnabled: Boolean,
    monoAudioEnabled: Boolean,
    playbackRateModified: Boolean,
    skipSilenceEnabled: Boolean,
    usbBitPerfectActive: Boolean = false
): Boolean = audioOffloadActive &&
    !usbBitPerfectActive &&
    !hasActiveJamesPreset &&
    !crossfadeEnabled &&
    !equalizerEnabled &&
    !replayGainEnabled &&
    !bassBoostEnabled &&
    !virtualizerEnabled &&
    !monoAudioEnabled &&
    !playbackRateModified &&
    !skipSilenceEnabled

internal fun audioOffloadBlockers(
    audioOffloadActive: Boolean,
    hasActiveJamesPreset: Boolean,
    crossfadeEnabled: Boolean,
    equalizerEnabled: Boolean,
    replayGainEnabled: Boolean,
    bassBoostEnabled: Boolean,
    virtualizerEnabled: Boolean,
    monoAudioEnabled: Boolean,
    playbackRateModified: Boolean,
    skipSilenceEnabled: Boolean,
    usbBitPerfectActive: Boolean = false
): List<String> = buildList {
    if (usbBitPerfectActive) add("USB Bit-Perfect")
    if (!audioOffloadActive) add("Toggle off")
    if (hasActiveJamesPreset) add("In-app James preset")
    if (crossfadeEnabled) add("Crossfade")
    if (equalizerEnabled) add("Equalizer")
    if (replayGainEnabled) add("ReplayGain")
    if (bassBoostEnabled) add("Bass Boost")
    if (virtualizerEnabled) add("Virtualizer")
    if (monoAudioEnabled) add("Mono Audio")
    if (playbackRateModified) add("Speed / Pitch")
    if (skipSilenceEnabled) add("Skip Silence")
}

/**
 * Speed/pitch changes already disable offload before PlaybackParameters are applied, so
 * requiring variable-rate offload support is redundant and causes Samsung One UI AudioFlinger
 * (which filters `offloadVariableRateSupported`) to reject valid Speaker/USB offload.
 */
internal fun buildAudioOffloadPreferences(
    offloadEligible: Boolean,
    gaplessPlayback: Boolean
): TrackSelectionParameters.AudioOffloadPreferences =
    TrackSelectionParameters.AudioOffloadPreferences.Builder()
        .setAudioOffloadMode(
            if (offloadEligible) {
                TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
            } else {
                TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
            }
        )
        .setIsSpeedChangeSupportRequired(false)
        .setIsGaplessSupportRequired(gaplessPlayback)
        .build()
