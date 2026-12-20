/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import chromahub.rhythm.app.util.BtCodecCapabilityStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootAudioDiagnosticsTest {

    private val s23FeOffDump = """
        ===RHYTHM_BT===
        mCodecConfig: {codecName:AAC,mCodecType:1,mCodecPriority:2001,mSampleRate:0x1(44100),mBitsPerSample:0x1(16),mChannelMode:0x2(STEREO),mCodecSpecific1:133,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
        mCodecsSelectableCapabilities:
          {codecName:AAC,mCodecType:1,mCodecPriority:2001,mSampleRate:0x1(44100),mBitsPerSample:0x1(16),mChannelMode:0x2(STEREO),mCodecSpecific1:133,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
          {codecName:SBC,mCodecType:0,mCodecPriority:1001,mSampleRate:0x1(44100),mBitsPerSample:0x1(16),mChannelMode:0x3(MONO|STEREO),mCodecSpecific1:0,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
        mCodecsLocalCapabilities:
          {codecName:LDAC,mCodecType:4,mCodecPriority:5001,mSampleRate:0xf(44100|48000|88200|96000),mBitsPerSample:0x7(16|24|32),mChannelMode:0x2(STEREO),mCodecSpecific1:0,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
        ===RHYTHM_POLICY===
        BtOffloadEnabled: 0
        5. Port ID: 24; I/O handle: 53; IOProfile name:a2dp output; Latency: 20; 0x0000 (AUDIO_OUTPUT_FLAG_NONE)
          AUDIO_FORMAT_PCM_16_BIT; 44100; Channel mask: 0x3
          Devices: {AUDIO_DEVICE_OUT_BLUETOOTH_A2DP, @:84:AC:60:D8:16:B5}
          Global active count: 1
        ===RHYTHM_FLINGER===
        mDsEnable=0
        mDsProfile=5
        mBtTypeHeadset=1
        mSupportAbsVol=0
        - name: JamesDSP v4.01
        ===RHYTHM_JDSP_BT===
        <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
        <map>
            <string name="dsp.masterswitch.postgain">0.0</string>
            <string name="dsp.masterswitch.limthreshold">-0.1</string>
            <string name="dsp.masterswitch.limrelease">60.0</string>
            <boolean name="dsp.streq.enable" value="false" />
            <boolean name="dsp.tone.enable" value="false" />
        </map>
        ===RHYTHM_JDSP_HS===
        ===RHYTHM_JDSP_SPK===
        ===RHYTHM_SA===
        <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
        <map>
            <boolean name="5086" value="false" />
            <boolean name="5087" value="false" />
            <int name="5121" value="5" />
            <boolean name="5082" value="false" />
            <int name="5084" value="2" />
        </map>
        ===RHYTHM_SYS===
        k2hd=0
    """.trimIndent()

    @Test
    fun parsesRealS23FeOneUiDumpCorrectly() {
        val snap = RootAudioDiagnostics.parseRootAudioDump(
            dump = s23FeOffDump,
            activeJamesProfile = "bluetooth",
            deviceName = "QCY H3",
            collectedAtMs = 1234L
        )

        assertTrue(snap.attempted)
        assertTrue(snap.available)
        assertNull(snap.error)
        assertEquals(1234L, snap.collectedAtMs)

        val bt = snap.btCodec
        assertNotNull(bt)
        assertEquals("AAC", bt?.codec)
        assertEquals(44100, bt?.sampleRateHz)
        assertEquals(16, bt?.bitsPerSample)
        assertEquals(12, bt?.channelConfig)
        assertEquals(listOf("AAC", "SBC"), bt?.selectableCodecs)
        assertEquals(BtCodecCapabilityStatus.AVAILABLE, bt?.capabilityStatus)
        assertEquals("QCY H3", bt?.deviceName)

        assertEquals(false, snap.policy.btOffloadEnabled)
        assertEquals("a2dp output", snap.policy.activeProfileName)
        assertEquals("16-bit PCM", snap.policy.mixerFormat)
        assertEquals(44100, snap.policy.mixerSampleRateHz)
        assertEquals("AUDIO_OUTPUT_FLAG_NONE", snap.policy.mixerFlags)

        assertEquals(false, snap.dolbyEnabled)
        assertEquals(5, snap.dolbyProfile)
        assertEquals(false, snap.absVolSupported)

        assertTrue(snap.jamesDsp.installed)
        assertEquals("bluetooth", snap.jamesDsp.profileKey)
        assertEquals(false, snap.jamesDsp.enabled)
        assertEquals(0.0, snap.jamesDsp.postGainDb!!, 0.001)
        assertEquals(-0.1, snap.jamesDsp.limiterThresholdDb!!, 0.001)
        assertEquals(60.0, snap.jamesDsp.limiterReleaseMs!!, 0.001)
        assertTrue(snap.jamesDsp.engineLoadedInFlinger)

        assertTrue(snap.soundAlive.present)
        assertEquals(false, snap.soundAlive.k2hdEnabled)
        assertEquals("false", snap.soundAlive.rawFlags["5086"])
        assertEquals("5", snap.soundAlive.rawFlags["5121"])
    }

    @Test
    fun parsesLdacAndActiveJamesDspAndDolbyMusic() {
        val dump = """
            ===RHYTHM_BT===
            mCodecConfig: {codecName:LDAC,mCodecType:4,mCodecPriority:5001,mSampleRate:0x8(96000),mBitsPerSample:0x2(24),mChannelMode:0x2(STEREO),mCodecSpecific1:1000,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
            mCodecsSelectableCapabilities:
              {codecName:LDAC,mCodecType:4,mCodecPriority:5001,mSampleRate:0xf(44100|48000|88200|96000),mBitsPerSample:0x7(16|24|32),mChannelMode:0x2(STEREO),mCodecSpecific1:1000,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
              {codecName:AAC,mCodecType:1,mCodecPriority:2001,mSampleRate:0x1(44100),mBitsPerSample:0x1(16),mChannelMode:0x2(STEREO),mCodecSpecific1:0,mCodecSpecific2:0,mCodecSpecific3:0,mCodecSpecific4:0}
            ===RHYTHM_POLICY===
            BtOffloadEnabled: 1
            ===RHYTHM_FLINGER===
            mDsEnable=1
            mDsProfile=2
            ===RHYTHM_JDSP_BT===
            <map>
                <boolean name="dsp.masterswitch.enable" value="true" />
                <string name="dsp.masterswitch.postgain">-6.5</string>
                <string name="dsp.masterswitch.limthreshold">-1.5</string>
                <boolean name="dsp.streq.enable" value="true" />
                <boolean name="dsp.convolver.enable" value="true" />
                <string name="dsp.convolver.files">/storage/emulated/0/JamesDSP/Convolver/test.irs</string>
            </map>
            ===RHYTHM_SYS===
            k2hd=1
        """.trimIndent()

        val snap = RootAudioDiagnostics.parseRootAudioDump(dump, deviceName = "XM4")
        assertEquals("LDAC", snap.btCodec?.codec)
        assertEquals(96000, snap.btCodec?.sampleRateHz)
        assertEquals(24, snap.btCodec?.bitsPerSample)
        assertEquals("990kbps", snap.btCodec?.quality)
        assertEquals(listOf("LDAC", "AAC"), snap.btCodec?.selectableCodecs)
        assertEquals(true, snap.policy.btOffloadEnabled)
        assertEquals(true, snap.dolbyEnabled)
        assertEquals("Music", RootAudioDiagnostics.formatDolbyProfile(snap.dolbyProfile))
        assertEquals(true, snap.jamesDsp.enabled)
        assertEquals(-6.5, snap.jamesDsp.postGainDb!!, 0.001)
        assertEquals(-1.5, snap.jamesDsp.limiterThresholdDb!!, 0.001)
        assertTrue(snap.jamesDsp.graphicEqActive)
        assertTrue(snap.jamesDsp.convolverActive)
        assertFalse(snap.jamesDsp.ddcActive)
        assertEquals(true, snap.soundAlive.k2hdEnabled)
    }

    @Test
    fun formatDiagnosticReportIncludesRootReadbackAndWarnings() {
        val root = RootAudioDiagnostics.parseRootAudioDump(s23FeOffDump, deviceName = "QCY H3")
        val snap = AudioOutputStatusSnapshot(
            route = AudioOutputRouteSnapshot(typeLabel = "Bluetooth A2DP", deviceName = "QCY H3", isBluetoothA2dp = true),
            track = AudioTrackSnapshot(formatMime = "audio/flac", sampleRateHz = 44100, channelCount = 2, outputEncodingLabel = "32-bit Float"),
            dsp = DspStatusSnapshot(installedDspApps = listOf(InstalledDspApp("james.dsp", "JamesDSP", true))),
            rootStatus = root
        )
        val verdict = evaluateAudioOutputStatus(snap)
        val report = RootAudioDiagnostics.formatDiagnosticReport(snap, verdict)

        assertTrue(report.contains("AAC · 44.1 kHz (supports AAC, SBC)"))
        assertTrue(report.contains("Root Policy: BtOffload=false"))
        assertTrue(report.contains("Root Dolby: enabled=false"))
        assertTrue(report.contains("Root JamesDSP (bluetooth): enabled=false"))
        assertTrue(report.contains("Root SoundAlive: k2hd=false"))
    }
}
