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
    skipSilenceEnabled: Boolean
): Boolean = audioOffloadActive &&
    !hasActiveJamesPreset &&
    !crossfadeEnabled &&
    !equalizerEnabled &&
    !replayGainEnabled &&
    !bassBoostEnabled &&
    !virtualizerEnabled &&
    !monoAudioEnabled &&
    !playbackRateModified &&
    !skipSilenceEnabled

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
