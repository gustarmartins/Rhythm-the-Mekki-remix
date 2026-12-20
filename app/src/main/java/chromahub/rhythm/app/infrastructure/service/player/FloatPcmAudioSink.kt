/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.ToFloatPcmAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.RhythmAudioProcessor
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10

/**
 * Preserves an end-to-end 32-bit float (`C.ENCODING_PCM_FLOAT`) signal path through Rhythm's
 * custom DSP and ReplayGain processors into [androidx.media3.exoplayer.audio.DefaultAudioSink].
 *
 * Media3's `DefaultAudioSink` skips its `AudioProcessorChain` whenever `enableFloatOutput` is
 * enabled for high-resolution/float PCM, and forces `ToInt16PcmAudioProcessor` ahead of the chain
 * otherwise. Running Rhythm's float-native 1:1 processors here before `DefaultAudioSink` keeps
 * 24-bit FLAC and lossy inter-sample headroom intact in 32-bit float straight into AudioFlinger
 * (and system effects such as JamesDSP) while keeping `DefaultAudioSink`'s gapless trimming,
 * channel mapping, and AudioTrack playback-parameter handling intact.
 *
 * When skip-silence is enabled (Media3's `SilenceSkippingAudioProcessor` only supports 16-bit PCM),
 * this sink hands `PCM_16BIT` to `DefaultAudioSink` without running the custom processors itself so
 * `DefaultAudioSink` runs its full 16-bit chain once with accurate skipped-frame accounting.
 */
@OptIn(UnstableApi::class)
internal class FloatPcmAudioSink(
    delegate: AudioSink,
    private val rhythmProcessors: List<RhythmAudioProcessor>,
    private val replayGainProcessor: ReplayGainAudioProcessor?,
    initialSkipSilenceEnabled: Boolean = false,
    private val onFloatLevelStats: ((peakDbfs: Float, clippedSamples: Long, totalSamples: Long) -> Unit)? = null
) : ForwardingAudioSink(delegate) {

    private val toFloatProcessor = ToFloatPcmAudioProcessor()
    private val toInt16Processor = ToInt16PcmAudioProcessor()

    @Volatile
    private var skipSilenceEnabled: Boolean = initialSkipSilenceEnabled

    private var interceptingFloat: Boolean = false
    private var convertingToInt16ForSkipSilence: Boolean = false
    private var currentStreamMetadata: AudioProcessor.StreamMetadata = AudioProcessor.StreamMetadata.DEFAULT

    private var pendingOutputBuffer: ByteBuffer? = null
    private var pendingPresentationTimeUs: Long = C.TIME_UNSET
    private var pendingEncodedAccessUnitCount: Int = 1

    private var peakAbs: Float = 0f
    private var clippedSamples: Long = 0L
    private var totalScannedSamples: Long = 0L
    private var samplesSinceReport: Long = 0L
    private var currentSampleRateHz: Int = 44100
    private var currentChannelCount: Int = 2

    internal fun isFloatPipelineActive(): Boolean = interceptingFloat

    internal fun resetLevelStats() {
        peakAbs = 0f
        clippedSamples = 0L
        totalScannedSamples = 0L
        samplesSinceReport = 0L
    }

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        this.skipSilenceEnabled = skipSilenceEnabled
        super.setSkipSilenceEnabled(skipSilenceEnabled)
    }

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        clearPendingOutput()
        resetLevelStats()
        val inputFormat = audioSinkConfig.format
        currentSampleRateHz = if (inputFormat.sampleRate > 0) inputFormat.sampleRate else 44100
        currentChannelCount = if (inputFormat.channelCount > 0) inputFormat.channelCount else 2
        replayGainProcessor?.setRootFormat(inputFormat)

        val isLinearPcm = MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType &&
            Util.isEncodingLinearPcm(inputFormat.pcmEncoding)

        if (!isLinearPcm) {
            interceptingFloat = false
            convertingToInt16ForSkipSilence = false
            super.configure(audioSinkConfig)
            return
        }

        currentStreamMetadata = buildStreamMetadata(audioSinkConfig)

        if (skipSilenceEnabled) {
            interceptingFloat = false
            val needsToInt16 = inputFormat.pcmEncoding != C.ENCODING_PCM_16BIT
            convertingToInt16ForSkipSilence = needsToInt16
            if (needsToInt16) {
                toInt16Processor.configure(AudioProcessor.AudioFormat(inputFormat))
                toInt16Processor.flush(currentStreamMetadata)
                val int16Format = inputFormat.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_16BIT)
                    .build()
                super.configure(rebuildConfig(audioSinkConfig, int16Format))
            } else {
                toInt16Processor.reset()
                super.configure(audioSinkConfig)
            }
            return
        }

        convertingToInt16ForSkipSilence = false
        toInt16Processor.reset()

        val inputAudioFormat = AudioProcessor.AudioFormat(inputFormat)
        val floatFormat = if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
            toFloatProcessor.reset()
            inputAudioFormat
        } else {
            toFloatProcessor.configure(inputAudioFormat)
            toFloatProcessor.flush(currentStreamMetadata)
            AudioProcessor.AudioFormat(
                inputAudioFormat.sampleRate,
                inputAudioFormat.channelCount,
                C.ENCODING_PCM_FLOAT
            )
        }

        for (processor in rhythmProcessors) {
            processor.configure(floatFormat)
            processor.flush()
        }
        replayGainProcessor?.let { rg ->
            rg.configure(floatFormat)
            rg.flush(currentStreamMetadata)
        }

        interceptingFloat = true

        val outputFormat = if (inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT) {
            inputFormat
        } else {
            inputFormat.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                .build()
        }
        super.configure(rebuildConfig(audioSinkConfig, outputFormat))
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (!interceptingFloat && !convertingToInt16ForSkipSilence) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }

        pendingOutputBuffer?.let { pending ->
            if (pending.hasRemaining()) {
                val handled = super.handleBuffer(
                    pending,
                    pendingPresentationTimeUs,
                    pendingEncodedAccessUnitCount
                )
                if (!handled) return false
            }
            clearPendingOutput()
            buffer.position(buffer.limit())
            return true
        }

        if (!buffer.hasRemaining()) {
            return true
        }

        val processed = if (convertingToInt16ForSkipSilence) {
            toInt16Processor.queueInput(buffer)
            toInt16Processor.output
        } else {
            processFloatPipeline(buffer).also { scanFloatBufferLevels(it) }
        }

        if (!processed.hasRemaining()) {
            return true
        }

        val handled = super.handleBuffer(processed, presentationTimeUs, encodedAccessUnitCount)
        if (handled) {
            return true
        }

        pendingOutputBuffer = processed
        pendingPresentationTimeUs = presentationTimeUs
        pendingEncodedAccessUnitCount = encodedAccessUnitCount
        return false
    }

    override fun playToEndOfStream() {
        pendingOutputBuffer?.let { pending ->
            if (pending.hasRemaining()) {
                if (!super.handleBuffer(pending, pendingPresentationTimeUs, pendingEncodedAccessUnitCount)) {
                    return
                }
            }
            clearPendingOutput()
        }
        super.playToEndOfStream()
    }

    override fun flush() {
        clearPendingOutput()
        if (interceptingFloat) {
            if (toFloatProcessor.isActive) {
                toFloatProcessor.flush(currentStreamMetadata)
            }
            for (processor in rhythmProcessors) {
                processor.flush()
            }
            replayGainProcessor?.flush(currentStreamMetadata)
        } else if (convertingToInt16ForSkipSilence) {
            toInt16Processor.flush(currentStreamMetadata)
        }
        super.flush()
    }

    override fun reset() {
        clearPendingOutput()
        resetLevelStats()
        interceptingFloat = false
        convertingToInt16ForSkipSilence = false
        toFloatProcessor.reset()
        toInt16Processor.reset()
        for (processor in rhythmProcessors) {
            processor.reset()
        }
        replayGainProcessor?.reset()
        super.reset()
    }

    private fun scanFloatBufferLevels(buffer: ByteBuffer) {
        val callback = onFloatLevelStats ?: return
        var pos = buffer.position()
        val end = buffer.limit()
        var localPeak = peakAbs
        var localClipped = 0L
        var localCount = 0L
        while (pos + 3 < end) {
            val sample = abs(buffer.getFloat(pos))
            if (sample.isFinite()) {
                if (sample > localPeak) localPeak = sample
                if (sample >= 0.9999f) localClipped++
                localCount++
            }
            pos += 4
        }
        if (localCount == 0L) return
        peakAbs = localPeak
        clippedSamples += localClipped
        totalScannedSamples += localCount
        samplesSinceReport += localCount
        val reportIntervalSamples = (currentSampleRateHz * currentChannelCount / 2).toLong().coerceAtLeast(8192L)
        if (samplesSinceReport >= reportIntervalSamples) {
            samplesSinceReport = 0L
            val peakDbfs = if (localPeak > 0.000001f) (20.0 * log10(localPeak.toDouble())).toFloat() else -120f
            callback(peakDbfs, clippedSamples, totalScannedSamples)
        }
    }

    private fun processFloatPipeline(inputBuffer: ByteBuffer): ByteBuffer {
        var current = inputBuffer
        if (toFloatProcessor.isActive) {
            toFloatProcessor.queueInput(current)
            current = toFloatProcessor.output
        }
        for (processor in rhythmProcessors) {
            if (!processor.isBypassed()) {
                processor.queueInput(current)
                current = processor.output
            }
        }
        val rg = replayGainProcessor
        if (rg != null && rg.isActive) {
            rg.queueInput(current)
            current = rg.output
        }
        return current
    }

    private fun clearPendingOutput() {
        pendingOutputBuffer = null
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingEncodedAccessUnitCount = 1
    }

    private fun buildStreamMetadata(config: AudioSink.AudioSinkConfig): AudioProcessor.StreamMetadata {
        return AudioProcessor.StreamMetadata.DEFAULT.buildUpon()
            .setTimeline(config.timeline)
            .setPeriodUid(config.mediaPeriodId?.periodUid)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun rebuildConfig(
        original: AudioSink.AudioSinkConfig,
        format: Format
    ): AudioSink.AudioSinkConfig {
        return AudioSink.AudioSinkConfig.Builder(format)
            .setPreferredBufferSizeOverride(original.preferredBufferSizeOverride)
            .setOutputChannelMapping(original.outputChannelMapping)
            .setTimeline(original.timeline)
            .setMediaPeriodId(original.mediaPeriodId)
            .build()
    }
}
