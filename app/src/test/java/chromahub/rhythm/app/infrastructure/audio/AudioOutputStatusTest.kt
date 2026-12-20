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
        assertEquals("OK", verdict.healthLabel)
        assertEquals("Speaker · Offload Off", verdict.summaryHeader)
        assertEquals("Off · Software PCM", verdict.offloadTitle)
        assertEquals("Rhythm effects: Off", verdict.rhythmDspSummary)
        assertNull(verdict.btCodecLine)
        assertNull(verdict.actionHint)
        assertTrue(verdict.clippingLine?.contains("Clean headroom") == true)
        assertTrue(verdict.warnings.isEmpty())
    }

    @Test
    fun bluetoothA2dpShowsCodecCapabilitiesAndPcmOnlyStatus() {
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

        assertEquals("QCY H3 · PCM Only", verdict.summaryHeader)
        assertEquals("AAC · 44.1 kHz (supports AAC, SBC)", verdict.summaryDetail)
        assertEquals("QCY H3 · Bluetooth A2DP", verdict.routeSummary)
        assertEquals("AAC · 44.1 kHz · 16-bit · Stereo", verdict.btCodecLine)
        assertEquals("Supports: AAC, SBC", verdict.btCapabilitiesLine)
        assertEquals("On · Route uses PCM mixer", verdict.offloadTitle)
        assertEquals(AudioHealthLevel.CAUTION, verdict.healthLevel)
        assertEquals("PCM only", verdict.healthLabel)
        assertTrue(verdict.actionHint?.contains("Speaker/USB") == true)
        assertTrue(verdict.warnings.any { it.contains("Bluetooth A2DP") })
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

        assertEquals("Codec hidden by Android", verdict.btCodecLine)
        assertEquals("Bluetooth · Codec hidden by Android", verdict.summaryDetail)
        assertNull(verdict.btCapabilitiesLine)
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
    fun loudMasterStaysOkWhileRealOverloadAndSustainedBoostClippingWarn() {
        val loudMasterCleanPath = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(
                    peakDbfs = 0.0f,
                    clippedSampleCount = 5000L,
                    totalScannedSamples = 44100L
                )
            )
        )
        assertEquals(AudioHealthLevel.GOOD, loudMasterCleanPath.healthLevel)
        assertEquals("OK", loudMasterCleanPath.healthLabel)
        assertNull(loudMasterCleanPath.actionHint)
        assertTrue(loudMasterCleanPath.clippingLine?.contains("Loud master") == true)

        val boostClip = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(
                    peakDbfs = 0.0f,
                    clippedSampleCount = 200L,
                    totalScannedSamples = 44100L
                ),
                dsp = DspStatusSnapshot(equalizerEnabled = true)
            )
        )
        assertEquals(AudioHealthLevel.CAUTION, boostClip.healthLevel)
        assertEquals("Check boost", boostClip.healthLabel)
        assertTrue(boostClip.actionHint?.contains("EQ/boost") == true)

        val overloaded = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(
                    peakDbfs = 1.4f,
                    clippedSampleCount = 200L,
                    totalScannedSamples = 44100L
                ),
                dsp = DspStatusSnapshot(equalizerEnabled = true)
            )
        )
        assertEquals(AudioHealthLevel.WARNING, overloaded.healthLevel)
        assertEquals("Overloaded", overloaded.healthLabel)
        assertTrue(overloaded.clippingLine?.contains("Overloaded in Rhythm") == true)
        assertTrue(overloaded.actionHint?.contains("overload") == true)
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
        assertEquals("Stacked EQ", verdict.healthLabel)
        assertTrue(verdict.rhythmDspSummary.contains("EQ"))
        assertTrue(verdict.rhythmDspSummary.contains("ReplayGain (untagged +0.0 dB)"))
        assertEquals("External DSP apps: JamesDSP", verdict.externalDspSummary)
        assertTrue(verdict.warnings.any { it.contains("no RG tags") })
        assertTrue(verdict.warnings.any { it.contains("Android Auto only") })
        assertTrue(verdict.warnings.any { it.contains("turn Rhythm EQ off") })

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
    fun rootStatusOverridesPrivilegedDenialAndFlagsDspConflicts() {
        val rootBt = BtCodecInfo(
            codec = "AAC",
            sampleRateHz = 44100,
            channelConfig = 12,
            bitsPerSample = 16,
            quality = null,
            selectableCodecs = listOf("AAC", "SBC"),
            codecSpecific1 = 133L,
            capabilityStatus = BtCodecCapabilityStatus.AVAILABLE,
            deviceName = "QCY H3"
        )
        val cleanWithRootOff = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                route = AudioOutputRouteSnapshot(typeLabel = "Bluetooth A2DP", deviceName = "QCY H3", isBluetoothA2dp = true),
                btCodec = BtCodecInfo.unavailable(BtCodecCapabilityStatus.PRIVILEGED_DENIED, "QCY H3"),
                track = AudioTrackSnapshot(peakDbfs = 0.0f, clippedSampleCount = 5000L, totalScannedSamples = 44100L),
                offload = OffloadProbeSnapshot(requested = true, eligible = true, routeSupportsOffload = null),
                dsp = DspStatusSnapshot(
                    platformEqualizerAttached = true,
                    installedDspApps = listOf(InstalledDspApp("james.dsp", "JamesDSP", true))
                ),
                rootStatus = RootAudioSnapshot(
                    attempted = true,
                    available = true,
                    btCodec = rootBt,
                    policy = RootAudioPolicySnapshot(btOffloadEnabled = false),
                    dolbyEnabled = false,
                    dolbyProfile = 5,
                    jamesDsp = RootJamesDspSnapshot(installed = true, enabled = false)
                )
            )
        )
        assertEquals("AAC · 44.1 kHz (supports AAC, SBC)", cleanWithRootOff.summaryDetail)
        assertEquals("JamesDSP: OFF · Dolby: OFF", cleanWithRootOff.externalDspSummary)
        assertEquals("Live root readback active", cleanWithRootOff.visibilityNote)
        assertEquals("PCM only", cleanWithRootOff.healthLabel)
        assertFalse(cleanWithRootOff.warnings.any { it.contains("turn Rhythm EQ off") })
        assertFalse(cleanWithRootOff.warnings.any { it.contains("check external EQ/Dolby/SoundAlive") })

        val conflict = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                dsp = DspStatusSnapshot(installedDspApps = listOf(InstalledDspApp("james.dsp", "JamesDSP", true))),
                rootStatus = RootAudioSnapshot(
                    attempted = true,
                    available = true,
                    dolbyEnabled = true,
                    dolbyProfile = 2,
                    jamesDsp = RootJamesDspSnapshot(installed = true, enabled = true, postGainDb = -6.5, limiterThresholdDb = -1.5)
                )
            )
        )
        assertEquals(AudioHealthLevel.CAUTION, conflict.healthLevel)
        assertEquals("DSP conflict", conflict.healthLabel)
        assertEquals("JamesDSP: ON (-6.5 dB, lim -1.5 dB) · Dolby: ON (Music)", conflict.externalDspSummary)
        assertTrue(conflict.warnings.any { it.contains("both ON") })

        val dolbyLoud = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(peakDbfs = 0.0f, clippedSampleCount = 100L, totalScannedSamples = 44100L),
                rootStatus = RootAudioSnapshot(
                    attempted = true,
                    available = true,
                    dolbyEnabled = true,
                    dolbyProfile = 2,
                    jamesDsp = RootJamesDspSnapshot(installed = true, enabled = false)
                )
            )
        )
        assertEquals("Dolby + loud track", dolbyLoud.healthLabel)

        val noHeadroom = evaluateAudioOutputStatus(
            AudioOutputStatusSnapshot(
                track = AudioTrackSnapshot(peakDbfs = 0.0f, clippedSampleCount = 100L, totalScannedSamples = 44100L),
                rootStatus = RootAudioSnapshot(
                    attempted = true,
                    available = true,
                    dolbyEnabled = false,
                    jamesDsp = RootJamesDspSnapshot(installed = true, enabled = true, postGainDb = 0.0, limiterThresholdDb = -0.1)
                )
            )
        )
        assertEquals("No headroom", noHeadroom.healthLabel)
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
