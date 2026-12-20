/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import androidx.media3.common.TrackSelectionParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOffloadPolicyTest {

    @Test
    fun offloadPreferencesDoNotRequireVariableRateSupport() {
        val enabled = buildAudioOffloadPreferences(offloadEligible = true, gaplessPlayback = false)
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED,
            enabled.audioOffloadMode
        )
        assertFalse(enabled.isSpeedChangeSupportRequired)
        assertFalse(enabled.isGaplessSupportRequired)

        val gapless = buildAudioOffloadPreferences(offloadEligible = true, gaplessPlayback = true)
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED,
            gapless.audioOffloadMode
        )
        assertFalse(gapless.isSpeedChangeSupportRequired)
        assertTrue(gapless.isGaplessSupportRequired)

        val disabled = buildAudioOffloadPreferences(offloadEligible = false, gaplessPlayback = true)
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
            disabled.audioOffloadMode
        )
        assertFalse(disabled.isSpeedChangeSupportRequired)
    }

    @Test
    fun offloadEligibilityRequiresAllIncompatibleEffectsAndRateChangesOff() {
        assertTrue(
            isAudioOffloadEligible(
                audioOffloadActive = true,
                hasActiveJamesPreset = false,
                crossfadeEnabled = false,
                equalizerEnabled = false,
                replayGainEnabled = false,
                bassBoostEnabled = false,
                virtualizerEnabled = false,
                monoAudioEnabled = false,
                playbackRateModified = false,
                skipSilenceEnabled = false
            )
        )
        assertFalse(
            isAudioOffloadEligible(
                audioOffloadActive = true,
                hasActiveJamesPreset = false,
                crossfadeEnabled = true,
                equalizerEnabled = false,
                replayGainEnabled = false,
                bassBoostEnabled = false,
                virtualizerEnabled = false,
                monoAudioEnabled = false,
                playbackRateModified = false,
                skipSilenceEnabled = false
            )
        )
        assertFalse(
            isAudioOffloadEligible(
                audioOffloadActive = true,
                hasActiveJamesPreset = false,
                crossfadeEnabled = false,
                equalizerEnabled = false,
                replayGainEnabled = false,
                bassBoostEnabled = false,
                virtualizerEnabled = false,
                monoAudioEnabled = false,
                playbackRateModified = true,
                skipSilenceEnabled = false
            )
        )
        assertFalse(
            isAudioOffloadEligible(
                audioOffloadActive = true,
                hasActiveJamesPreset = true,
                crossfadeEnabled = false,
                equalizerEnabled = false,
                replayGainEnabled = false,
                bassBoostEnabled = false,
                virtualizerEnabled = false,
                monoAudioEnabled = false,
                playbackRateModified = false,
                skipSilenceEnabled = false
            )
        )
        assertFalse(
            isAudioOffloadEligible(
                audioOffloadActive = true,
                hasActiveJamesPreset = false,
                crossfadeEnabled = false,
                equalizerEnabled = false,
                replayGainEnabled = false,
                bassBoostEnabled = false,
                virtualizerEnabled = false,
                monoAudioEnabled = false,
                playbackRateModified = false,
                skipSilenceEnabled = false,
                usbBitPerfectActive = true
            )
        )
    }

    @Test
    fun offloadBlockersReportExactReasons() {
        assertTrue(
            audioOffloadBlockers(
                audioOffloadActive = true,
                hasActiveJamesPreset = false,
                crossfadeEnabled = false,
                equalizerEnabled = false,
                replayGainEnabled = false,
                bassBoostEnabled = false,
                virtualizerEnabled = false,
                monoAudioEnabled = false,
                playbackRateModified = false,
                skipSilenceEnabled = false,
                usbBitPerfectActive = false
            ).isEmpty()
        )

        val blockers = audioOffloadBlockers(
            audioOffloadActive = false,
            hasActiveJamesPreset = true,
            crossfadeEnabled = false,
            equalizerEnabled = true,
            replayGainEnabled = false,
            bassBoostEnabled = false,
            virtualizerEnabled = false,
            monoAudioEnabled = false,
            playbackRateModified = true,
            skipSilenceEnabled = false,
            usbBitPerfectActive = true
        )
        assertEquals(
            listOf(
                "USB Bit-Perfect",
                "Toggle off",
                "In-app James preset",
                "Equalizer",
                "Speed / Pitch"
            ),
            blockers
        )
    }
}
