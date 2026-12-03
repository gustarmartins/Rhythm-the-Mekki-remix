/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * Keeps Dolby spatial audio streams (AC-3, E-AC-3, E-AC-3 JOC, AC-4) on platform
 * `MediaCodec` decoders when available instead of letting `FfmpegAudioRenderer`
 * intercept them under `EXTENSION_RENDERER_MODE_PREFER`.
 *
 * Platform Dolby decoders (such as `c2.dolby.eac3.decoder.eac3-joc` and
 * `c2.dolby.ac4.decoder`) preserve 7.1.4 object/bed channel output (`max-output-channel-count`)
 * and notify vendor audio frameworks (e.g. Samsung CodecSolution / SoundAlive) to
 * switch system Dolby/spatial processing automatically, while FFmpeg remains preferred
 * for FLAC/ALAC/MP3/AAC/Opus and acts as a fallback if no platform Dolby decoder exists.
 */
@OptIn(UnstableApi::class)
internal object PlatformDolbyDecoderPolicy {
    private val dolbySpatialMimes = setOf(
        MimeTypes.AUDIO_AC3,
        MimeTypes.AUDIO_E_AC3,
        MimeTypes.AUDIO_E_AC3_JOC,
        MimeTypes.AUDIO_AC4
    )

    fun isDolbySpatialMime(mimeType: String?): Boolean {
        if (mimeType.isNullOrBlank()) return false
        return mimeType.trim().lowercase() in dolbySpatialMimes
    }

    fun shouldDeferToPlatformDecoder(
        format: Format,
        hasPlatformDecoder: (Format) -> Boolean
    ): Boolean {
        if (!isDolbySpatialMime(format.sampleMimeType)) return false
        return hasPlatformDecoder(format)
    }

    fun hasPlatformDecoder(
        format: Format,
        mediaCodecSelector: MediaCodecSelector
    ): Boolean {
        val mime = format.sampleMimeType ?: return false
        if (!isDolbySpatialMime(mime)) return false
        return try {
            mediaCodecSelector
                .getDecoderInfos(
                    mime,
                    /* requiresSecureDecoder = */ false,
                    /* requiresTunnelingDecoder = */ false
                )
                .isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Wraps the FFmpeg extension renderer so Dolby spatial formats defer to the
 * platform `MediaCodecAudioRenderer` when a platform decoder exists.
 */
@OptIn(UnstableApi::class)
internal class DolbyDeferringAudioRenderer(
    private val delegate: Renderer,
    private val hasPlatformDecoder: (Format) -> Boolean
) : Renderer by delegate, RendererCapabilities {
    private val delegateCapabilities: RendererCapabilities = delegate.capabilities

    override fun getName(): String = delegate.name

    override fun getTrackType(): Int = delegate.trackType

    override fun getCapabilities(): RendererCapabilities = this

    override fun supportsFormat(format: Format): Int {
        if (PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(format, hasPlatformDecoder)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        return delegateCapabilities.supportsFormat(format)
    }

    override fun supportsMixedMimeTypeAdaptation(): Int =
        delegateCapabilities.supportsMixedMimeTypeAdaptation()

    override fun setListener(listener: RendererCapabilities.Listener) {
        delegateCapabilities.setListener(listener)
    }

    override fun clearListener() {
        delegateCapabilities.clearListener()
    }
}

/**
 * Keeps vendor Dolby `MediaCodec` decoders on standard 16-bit PCM output rather than
 * forcing `KEY_PCM_ENCODING = ENCODING_PCM_FLOAT` while retaining Media3's
 * `KEY_MAX_OUTPUT_CHANNEL_COUNT = 99` for full multichannel/Atmos output.
 */
@OptIn(UnstableApi::class)
internal class DolbySafeMediaCodecAudioRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: AudioRendererEventListener,
    audioSink: AudioSink
) : MediaCodecAudioRenderer(
    context,
    codecAdapterFactory,
    mediaCodecSelector,
    enableDecoderFallback,
    eventHandler,
    eventListener,
    audioSink
) {
    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxInputSize: Int,
        codecOperatingRate: Float
    ): MediaFormat {
        val mediaFormat = super.getMediaFormat(format, codecMimeType, codecMaxInputSize, codecOperatingRate)
        if (PlatformDolbyDecoderPolicy.isDolbySpatialMime(format.sampleMimeType) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            mediaFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
        ) {
            mediaFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
        return mediaFormat
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
        isInitialization: Boolean
    ): DecoderReuseEvaluation {
        if (PlatformDolbyDecoderPolicy.isDolbySpatialMime(oldFormat.sampleMimeType) !=
            PlatformDolbyDecoderPolicy.isDolbySpatialMime(newFormat.sampleMimeType)
        ) {
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE
            )
        }
        return super.canReuseCodec(codecInfo, oldFormat, newFormat, isInitialization)
    }
}
