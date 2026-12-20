/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import chromahub.rhythm.app.util.BtCodecCapabilityStatus
import chromahub.rhythm.app.util.BtCodecInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOutputStatusTest {

    @Test
    fun cleanPcmPathReportsGoodStatus() {
        val verdict = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                route = AudioOutputRouteSnapshot(typeLabel = "Speaker"),
                track = AudioTrackSnapshot(
                    formatMime = "audio/flac",
                    sampleRateHz = 44100,
                    channelCount = 2,
                    isFloatPipeline = true,
                    outputEncodingLabel = "32-bit Float",
                    audioTrackInitialized = true,
                    peakDbfs = -3.2f,
                    clippedSampleCount = 0L,
                    totalScannedSamples = 44100L
                ),
                offload = OffloadProbeSnapshot(requested = false, eligible = false, blockers = listOf("Toggle off"))
            )
        )

        assertEquals(AudioHealthLevel.GOOD, verdict.healthLevel)
        assertEquals("Audio path OK", verdict.healthLabel)
        assertEquals("Off · Software PCM", verdict.offloadTitle)
        assertEquals("Rhythm DSP: Off (Float 32-bit)", verdict.rhythmDspSummary)
        assertNull(verdict.btCodecLine)
        assertTrue(verdict.clippingLine?.contains("No clipping detected") == true)
        assertTrue(verdict.warnings.isEmpty())
    }

    @Test
    fun bluetoothA2dpShowsCodecCapabilitiesAndLossyHeadroomWarning() {
        val verdict = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                route = AudioOutputRouteSnapshot(
                    typeLabel = "Bluetooth A2DP",
                    deviceName = "QCY H3",
                    isBluetoothA2dp = true
                ),
                btCodec = BtCodecInfo(
                    codec = "AAC",
                    sampleRateHz = 44100,
                    channelConfig = 12,
                    bitsPerSample = 16,
                    quality = null,
                    selectableCodecs = listOf("AAC", "SBC"),
                    codecSpecific1 = 133L,
                    capabilityStatus = BtCodecCapabilityStatus.AVAILABLE,
                    deviceName = "QCY H3"
                ),
                offload = OffloadProbeSnapshot(
                    requested = true,
                    eligible = true,
                    routeSupportsOffload = false,
                    probedFormatLabel = "MP3 44.1 kHz"
                )
            )
        )

        assertEquals("QCY H3 · Bluetooth A2DP", verdict.routeSummary)
        assertEquals("AAC · 44.1 kHz · 16-bit · Stereo", verdict.btCodecLine)
        assertEquals("Supports: AAC, SBC", verdict.btCapabilitiesLine)
        assertEquals("On · Route uses PCM mixer", verdict.offloadTitle)
        assertEquals(AudioHealthLevel.CAUTION, verdict.healthLevel)
        assertTrue(verdict.warnings.any { it.contains("Lossy Bluetooth codec (AAC)") && it.contains("AAC/SBC") })
        assertTrue(verdict.warnings.any { it.contains("PCM mixer") })
    }

    @Test
    fun bluetoothPrivilegedDenialExplainsAndroidRestriction() {
        val verdict = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                route = AudioOutputRouteSnapshot(
                    typeLabel = "Bluetooth A2DP",
                    deviceName = "QCY H3",
                    isBluetoothA2dp = true
                ),
                btCodec = BtCodecInfo.unavailable(BtCodecCapabilityStatus.PRIVILEGED_DENIED, "QCY H3")
            )
        )

        assertTrue(verdict.btCodecLine?.contains("hidden by Android") == true)
        assertTrue(verdict.btCapabilitiesLine?.contains("hidden by Android") == true)
    }

    @Test
    fun offloadStatesCoverActiveBlockedFallbackAndUsbBitPerfect() {
        val active = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(audioTrackInitialized = true, isActualOffload = true),
                offload = OffloadProbeSnapshot(requested = true, eligible = true, routeSupportsOffload = true)
            )
        )
        assertEquals("On · Active (Hardware Offload)", active.offloadTitle)
        assertEquals(AudioHealthLevel.GOOD, active.healthLevel)

        val blocked = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                offload = OffloadProbeSnapshot(
                    requested = true,
                    eligible = false,
                    blockers = listOf("Equalizer", "ReplayGain")
                )
            )
        )
        assertEquals("On · Blocked", blocked.offloadTitle)
        assertTrue(blocked.offloadDetail.contains("Equalizer, ReplayGain"))
        assertEquals(AudioHealthLevel.CAUTION, blocked.healthLevel)

        val fallback = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(audioTrackInitialized = true, isActualOffload = false),
                offload = OffloadProbeSnapshot(requested = true, eligible = true, routeSupportsOffload = true)
            )
        )
        assertEquals("On · Fallback to PCM", fallback.offloadTitle)

        val usbBitPerfect = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                route = AudioOutputRouteSnapshot(typeLabel = "USB Audio", isUsb = true),
                offload = OffloadProbeSnapshot(requested = true, eligible = false, blockers = listOf("USB Bit-Perfect")),
                dsp = DspStatusSnapshot(usbBitPerfectActive = true)
            )
        )
        assertEquals("Off · USB Bit-Perfect", usbBitPerfect.offloadTitle)
        assertEquals(AudioHealthLevel.GOOD, usbBitPerfect.healthLevel)
    }

    @Test
    fun clippingAndNearClippingProduceDistinctHealthLevels() {
        val clipped = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(
                    peakDbfs = 0.0f,
                    clippedSampleCount = 12L,
                    totalScannedSamples = 44100L
                )
            )
        )
        assertEquals(AudioHealthLevel.WARNING, clipped.healthLevel)
        assertEquals("Clipping detected", clipped.healthLabel)
        assertTrue(clipped.clippingLine?.contains("12 full-scale clipped samples") == true)
        assertTrue(clipped.warnings.any { it.contains("Lowering volume won't stop digital clipping") })

        val nearClip = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(
                    peakDbfs = -0.02f,
                    clippedSampleCount = 0L,
                    totalScannedSamples = 44100L
                )
            )
        )
        assertEquals(AudioHealthLevel.CAUTION, nearClip.healthLevel)
        assertEquals("Hot peak / check DSP", nearClip.healthLabel)
        assertTrue(nearClip.clippingLine?.contains("very hot") == true)
    }

    @Test
    fun dspWarningsFlagUntaggedReplayGainProjectionJamesOmittedStagesAndStackedEq() {
        val verdict = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                dsp = DspStatusSnapshot(
                    platformEqualizerAttached = true,
                    equalizerEnabled = true,
                    replayGainEnabled = true,
                    replayGainHasTags = false,
                    replayGainUntaggedPreampDb = 0f,
                    jamesInAppScope = "PROJECTION",
                    jamesInAppActive = false,
                    externalEffectSessionSent = 42,
                    systemEffectDescriptors = listOf("Dolby Atmos", "SoundAlive"),
                    installedDspApps = listOf(InstalledDspApp("james.dsp", "JamesDSP", true))
                )
            )
        )

        assertEquals(AudioHealthLevel.CAUTION, verdict.healthLevel)
        assertTrue(verdict.rhythmDspSummary.contains("EQ (Platform)"))
        assertTrue(verdict.rhythmDspSummary.contains("ReplayGain (no tags, +0.0 dB)"))
        assertTrue(verdict.externalDspSummary.contains("Dolby Atmos, SoundAlive, JamesDSP"))
        assertTrue(verdict.externalDspSummary.contains("Session #42 broadcast"))
        assertTrue(verdict.warnings.any { it.contains("no ReplayGain tags") })
        assertTrue(verdict.warnings.any { it.contains("Android Auto only") })
        assertTrue(verdict.warnings.any { it.contains("turning Rhythm EQ off") })

        val omitted = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                dsp = DspStatusSnapshot(
                    jamesInAppScope = "ALL",
                    jamesInAppActive = true,
                    jamesInAppGainDb = -6.5,
                    jamesInAppOmittedStages = listOf("compander")
                )
            )
        )
        assertTrue(omitted.rhythmDspSummary.contains("In-app JamesDSP -6.5 dB"))
        assertTrue(omitted.warnings.any { it.contains("compander") })
        assertFalse(omitted.visibilityNote.isBlank())
    }

    @Test
    fun btCodecHelpersAndFormattersBehaveDeterministically() {
        assertEquals(
            listOf("LDAC", "LHDC V5", "aptX HD", "AAC", "SBC"),
            BtCodecInfo.distinctOrderedCodecNames(
                listOf("sbc", "aac", "AAC", "lhdcv5", "LHDCV5", "INVALID CODEC", "UNKNOWN CODEC(99)", "ldac", "LDAC", "aptx hd", "aptX HD")
            )
        )
        assertEquals("990kbps", BtCodecInfo.formatLdacQuality(1000L, 48000))
        assertEquals("909kbps", BtCodecInfo.formatLdacQuality(1000L, 44100))
        assertEquals("303kbps", BtCodecInfo.formatLdacQuality(1002L, 44100))
        assertEquals("Auto", BtCodecInfo.formatLdacQuality(1003L, 48000))
        assertEquals("Mode 1099", BtCodecInfo.formatLdacQuality(1099L, 48000))

        assertEquals("44.1 kHz", formatSampleRate(44100))
        assertEquals("48 kHz", formatSampleRate(48000))
        assertEquals("Unknown", formatSampleRate(0))
        assertEquals("-6.5", formatDb(-6.5f))
        assertEquals("+1.1", formatSignedDb(1.1f))
        assertNotNull(AudioOutputStatusHub.snapshot.value)
    }
}
