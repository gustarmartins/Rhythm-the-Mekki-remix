/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import chromahub.rhythm.app.infrastructure.audio.RhythmBassBoostProcessor
import chromahub.rhythm.app.infrastructure.audio.RhythmMonoAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.RhythmSpatializationProcessor
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainAudioProcessor
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@androidx.media3.common.util.UnstableApi
class FloatPcmAudioSinkTest {

    private class RecordingAudioSink : AudioSink {
        var lastConfig: AudioSink.AudioSinkConfig? = null
        val receivedBuffers = mutableListOf<ByteArray>()
        var failNextHandleBufferCalls = 0
        var handleBufferCalls = 0
        var playToEndOfStreamCalls = 0
        var flushCalls = 0
        var resetCalls = 0
        private var playbackParams = PlaybackParameters.DEFAULT
        private var skipSilence = false

        override fun setListener(listener: AudioSink.Listener) = Unit
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET

        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            lastConfig = audioSinkConfig
        }

        override fun play() = Unit
        override fun handleDiscontinuity() = Unit

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int
        ): Boolean {
            handleBufferCalls++
            if (failNextHandleBufferCalls > 0) {
                failNextHandleBufferCalls--
                return false
            }
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            receivedBuffers.add(bytes)
            return true
        }

        override fun playToEndOfStream() {
            playToEndOfStreamCalls++
        }

        override fun isEnded(): Boolean = true
        override fun hasPendingData(): Boolean = false
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            playbackParams = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = playbackParams
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
            skipSilence = skipSilenceEnabled
        }

        override fun getSkipSilenceEnabled(): Boolean = skipSilence
        override fun setAudioAttributes(audioAttributes: AudioAttributes) = Unit
        override fun getAudioAttributes(): AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) = Unit
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit
        override fun enableTunnelingV21() = Unit
        override fun disableTunneling() = Unit
        override fun setVolume(volume: Float) = Unit
        override fun pause() = Unit
        override fun flush() {
            flushCalls++
        }

        override fun reset() {
            resetCalls++
        }

        fun receivedFloats(): FloatArray {
            val total = receivedBuffers.sumOf { it.size }
            val joined = ByteBuffer.allocate(total).order(ByteOrder.nativeOrder())
            receivedBuffers.forEach { joined.put(it) }
            joined.flip()
            val out = FloatArray(total / 4)
            joined.asFloatBuffer().get(out)
            return out
        }

        fun receivedShorts(): ShortArray {
            val total = receivedBuffers.sumOf { it.size }
            val joined = ByteBuffer.allocate(total).order(ByteOrder.nativeOrder())
            receivedBuffers.forEach { joined.put(it) }
            joined.flip()
            val out = ShortArray(total / 2)
            joined.asShortBuffer().get(out)
            return out
        }
    }

    private fun pcmFormat(encoding: Int, sampleRate: Int = 48000, channels: Int = 2): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(sampleRate)
            .setChannelCount(channels)
            .setPcmEncoding(encoding)
            .build()

    private fun floatBuffer(vararg values: Float): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
        values.forEach { buf.putFloat(it) }
        buf.flip()
        return buf
    }

    @Test
    fun twentyFourBitPcm_preservesSub16BitResolutionInFloatOutput() {
        val delegate = RecordingAudioSink()
        val bass = RhythmBassBoostProcessor()
        val spatial = RhythmSpatializationProcessor()
        val mono = RhythmMonoAudioProcessor()
        val rg = ReplayGainAudioProcessor()
        val sink = FloatPcmAudioSink(delegate, listOf(bass, spatial, mono), rg)

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcmFormat(C.ENCODING_PCM_24BIT)).build())
        assertTrue(sink.isFloatPipelineActive())
        assertEquals(C.ENCODING_PCM_FLOAT, delegate.lastConfig?.format?.pcmEncoding)

        // Two 24-bit little-endian samples:
        // Left = 0x000040 (64 / 8388608) — completely below 16-bit LSB (256 / 8388608), would become 0 if truncated to 16-bit!
        // Right = 0x400040 (4194368 / 8388608 ≈ 0.50000763)
        val raw24 = ByteBuffer.allocateDirect(6).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x40.toByte()); put(0x00.toByte()); put(0x00.toByte())
            put(0x40.toByte()); put(0x00.toByte()); put(0x40.toByte())
            flip()
        }

        assertTrue(sink.handleBuffer(raw24, 0L, 1))
        val out = delegate.receivedFloats()
        assertEquals(2, out.size)
        assertTrue("24-bit low-order bits must survive instead of truncating to 0", out[0] > 0f)
        assertEquals(64.0f / 8388608.0f, out[0], 1e-6f)
        assertEquals(4194368.0f / 8388608.0f, out[1], 1e-6f)
    }

    @Test
    fun floatInterSamplePeak_attenuatedByReplayGainWithoutClipping() {
        val delegate = RecordingAudioSink()
        val rg = ReplayGainAudioProcessor().apply {
            setMode(ReplayGainUtil.Mode.Track, doNotNotifyListener = true)
            setReduceGain(false)
            setNonRgGain(-6) // ~0.501x linear gain
        }
        val sink = FloatPcmAudioSink(
            delegate,
            listOf(RhythmBassBoostProcessor(), RhythmSpatializationProcessor(), RhythmMonoAudioProcessor()),
            rg
        )

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcmFormat(C.ENCODING_PCM_FLOAT)).build())
        assertEquals(C.ENCODING_PCM_FLOAT, delegate.lastConfig?.format?.pcmEncoding)

        // Lossy MP3/AAC/Opus inter-sample peak > 1.0f (+3.5 dBFS)
        val input = floatBuffer(1.5f, -1.5f, 0.5f, -0.5f)
        assertTrue(sink.handleBuffer(input, 0L, 1))

        val out = delegate.receivedFloats()
        val expectedGain = ReplayGainUtil.dbToAmpl(-6f)
        assertEquals(1.5f * expectedGain, out[0], 1e-4f)
        assertEquals(-1.5f * expectedGain, out[1], 1e-4f)
        assertTrue("Attenuated inter-sample peak should be strictly > 0.5f (not pre-clipped to 1.0f)", out[0] > 0.7f)
    }

    @Test
    fun backpressureRetry_doesNotDoubleApplyReplayGainOrDsp() {
        val delegate = RecordingAudioSink().apply {
            failNextHandleBufferCalls = 2
        }
        val rg = ReplayGainAudioProcessor().apply {
            setMode(ReplayGainUtil.Mode.Track, doNotNotifyListener = true)
            setReduceGain(false)
            setNonRgGain(-6)
        }
        val mono = RhythmMonoAudioProcessor().apply { setEnabled(true) }
        val sink = FloatPcmAudioSink(delegate, listOf(mono), rg)

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcmFormat(C.ENCODING_PCM_FLOAT)).build())

        val input = floatBuffer(0.8f, 0.2f)
        assertFalse(sink.handleBuffer(input, 1000L, 1))
        assertFalse(sink.handleBuffer(input, 1000L, 1))
        assertTrue(sink.handleBuffer(input, 1000L, 1))

        val out = delegate.receivedFloats()
        val expectedMono = 0.5f * ReplayGainUtil.dbToAmpl(-6f)
        assertEquals(2, out.size)
        assertEquals(expectedMono, out[0], 1e-4f)
        assertEquals(expectedMono, out[1], 1e-4f)
    }

    @Test
    fun rhythmProcessors_processNativeFloatWithoutErrors() {
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)

        val bass = RhythmBassBoostProcessor().apply {
            setEnabled(true)
            setStrength(500)
            configure(format)
            flush()
        }
        val bassOutBuf = floatBuffer(0.4f, -0.4f, 0.4f, -0.4f)
        bass.queueInput(bassOutBuf)
        val bassOut = bass.output.order(ByteOrder.nativeOrder())
        val firstBass = bassOut.float
        assertTrue("Bass boost should modify float samples cleanly", abs(firstBass) > 0.4f)

        val spatial = RhythmSpatializationProcessor().apply {
            setEnabled(true)
            setStrength(600)
            configure(format)
            flush()
        }
        spatial.queueInput(floatBuffer(0.6f, 0.2f))
        val spOut = spatial.output.order(ByteOrder.nativeOrder())
        val spL = spOut.float
        val spR = spOut.float
        assertTrue("Spatial widening should widen L-R separation in float", (spL - spR) > (0.6f - 0.2f))

        val mono = RhythmMonoAudioProcessor().apply {
            setEnabled(true)
            configure(format)
            flush()
        }
        mono.queueInput(floatBuffer(0.75f, 0.25f))
        val monoOut = mono.output.order(ByteOrder.nativeOrder())
        assertEquals(0.5f, monoOut.float, 1e-6f)
        assertEquals(0.5f, monoOut.float, 1e-6f)
    }

    @Test
    fun skipSilenceEnabled_routesInt16ToDelegateWithoutDoubleProcessing() {
        val delegate = RecordingAudioSink()
        val mono = RhythmMonoAudioProcessor().apply { setEnabled(true) }
        val sink = FloatPcmAudioSink(delegate, listOf(mono), null, initialSkipSilenceEnabled = true)

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcmFormat(C.ENCODING_PCM_FLOAT)).build())
        assertFalse(sink.isFloatPipelineActive())
        assertEquals(C.ENCODING_PCM_16BIT, delegate.lastConfig?.format?.pcmEncoding)

        // L=0.5f, R=-0.5f — because FloatPcmAudioSink delegates processing to DefaultAudioSink's
        // 16-bit chain when skip-silence is enabled, L and R must NOT be mono-mixed before delegate.
        assertTrue(sink.handleBuffer(floatBuffer(0.5f, -0.5f), 0L, 1))
        val shorts = delegate.receivedShorts()
        assertEquals(2, shorts.size)
        assertNotEquals(shorts[0], shorts[1])
        assertTrue(shorts[0] > 15000)
        assertTrue(shorts[1] < -15000)
    }

    @Test
    fun compressedOffloadFormat_passesThroughUntouched() {
        val delegate = RecordingAudioSink()
        val sink = FloatPcmAudioSink(delegate, listOf(RhythmMonoAudioProcessor()), ReplayGainAudioProcessor())

        val compressedFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_FLAC)
            .setSampleRate(48000)
            .setChannelCount(2)
            .build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(compressedFormat).build())

        assertFalse(sink.isFloatPipelineActive())
        assertEquals(MimeTypes.AUDIO_FLAC, delegate.lastConfig?.format?.sampleMimeType)

        val payload = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
        assertTrue(sink.handleBuffer(payload, 0L, 1))
        assertEquals(1, delegate.receivedBuffers.size)
        assertEquals(4, delegate.receivedBuffers[0].size)
    }

    @Test
    fun floatLevelStats_reportsPeakAndClippedSamplesWithoutMutatingOutput() {
        val delegate = RecordingAudioSink()
        var reportedPeak = Float.NaN
        var reportedClipped = -1L
        var reportedTotal = -1L
        var reports = 0
        val sink = FloatPcmAudioSink(
            delegate = delegate,
            rhythmProcessors = listOf(RhythmMonoAudioProcessor()),
            replayGainProcessor = null,
            onFloatLevelStats = { peakDbfs, clipped, total ->
                reportedPeak = peakDbfs
                reportedClipped = clipped
                reportedTotal = total
                reports++
            }
        )

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcmFormat(C.ENCODING_PCM_FLOAT, sampleRate = 48000, channels = 2)).build())

        // 48000 samples (24000 stereo frames) hits the 0.5s reporting threshold.
        val sampleCount = 48000
        val values = FloatArray(sampleCount) { idx ->
            when (idx) {
                0 -> 1.0f
                1 -> -1.0f
                2 -> 0.99995f
                else -> 0.25f
            }
        }
        val input = floatBuffer(*values)
        assertTrue(sink.handleBuffer(input, 0L, 1))

        assertEquals(1, reports)
        assertEquals(0.0f, reportedPeak, 0.05f)
        assertEquals(3L, reportedClipped)
        assertEquals(sampleCount.toLong(), reportedTotal)

        val out = delegate.receivedFloats()
        assertEquals(sampleCount, out.size)
        assertEquals(1.0f, out[0], 1e-6f)
        assertEquals(-1.0f, out[1], 1e-6f)
        assertEquals(0.99995f, out[2], 1e-6f)
        assertEquals(0.25f, out[3], 1e-6f)

        // Resetting clears accumulated peak/clip state.
        sink.resetLevelStats()
        val quiet = FloatArray(sampleCount) { 0.5f }
        assertTrue(sink.handleBuffer(floatBuffer(*quiet), 500_000L, 1))
        assertEquals(2, reports)
        assertEquals(-6.02f, reportedPeak, 0.05f)
        assertEquals(0L, reportedClipped)
        assertEquals(sampleCount.toLong(), reportedTotal)
    }
}
