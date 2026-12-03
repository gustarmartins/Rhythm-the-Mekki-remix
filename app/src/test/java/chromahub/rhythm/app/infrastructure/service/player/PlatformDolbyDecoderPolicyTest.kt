package chromahub.rhythm.app.infrastructure.service.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformDolbyDecoderPolicyTest {

    @Test
    fun dolbySpatialMimesAreRecognizedCaseInsensitively() {
        assertTrue(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_AC3))
        assertTrue(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_E_AC3))
        assertTrue(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_E_AC3_JOC))
        assertTrue(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_AC4))
        assertTrue(PlatformDolbyDecoderPolicy.isDolbySpatialMime(" AUDIO/EAC3-JOC "))

        assertFalse(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_FLAC))
        assertFalse(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_MPEG))
        assertFalse(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_AAC))
        assertFalse(PlatformDolbyDecoderPolicy.isDolbySpatialMime(MimeTypes.AUDIO_OPUS))
        assertFalse(PlatformDolbyDecoderPolicy.isDolbySpatialMime(null))
        assertFalse(PlatformDolbyDecoderPolicy.isDolbySpatialMime(""))
    }

    @Test
    fun nonDolbyFormatsKeepFfmpegPreferredEvenWhenPlatformDecoderExists() {
        val flac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_FLAC).build()
        val mp3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG).build()
        val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()

        assertFalse(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(flac) { true })
        assertFalse(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(mp3) { true })
        assertFalse(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(aac) { true })
    }

    @Test
    fun dolbyFormatsDeferOnlyWhenPlatformDecoderIsPresent() {
        val atmos = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()
        val ac4 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC4).build()

        assertTrue(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(atmos) { true })
        assertTrue(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(ac4) { true })
        assertFalse(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(atmos) { false })
        assertFalse(PlatformDolbyDecoderPolicy.shouldDeferToPlatformDecoder(ac4) { false })
    }

    @Test
    fun deferringRendererRejectsDolbyWithPlatformDecoderAndDelegatesOtherwise() {
        val fakeFfmpeg = FakeAudioRenderer(supportCode = RendererCapabilities.create(C.FORMAT_HANDLED))
        val wrapper = DolbyDeferringAudioRenderer(fakeFfmpeg) { format ->
            format.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC
        }

        val atmos = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()
        val ac3NoPlatform = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build()
        val flac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_FLAC).build()

        assertEquals(
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE),
            wrapper.capabilities.supportsFormat(atmos)
        )
        assertEquals(
            RendererCapabilities.create(C.FORMAT_HANDLED),
            wrapper.capabilities.supportsFormat(ac3NoPlatform)
        )
        assertEquals(
            RendererCapabilities.create(C.FORMAT_HANDLED),
            wrapper.capabilities.supportsFormat(flac)
        )
    }

    private class FakeAudioRenderer(private val supportCode: Int) : Renderer, RendererCapabilities {
        override fun getName(): String = "FfmpegAudioRenderer"
        override fun getTrackType(): Int = C.TRACK_TYPE_AUDIO
        override fun getCapabilities(): RendererCapabilities = this
        override fun supportsFormat(format: Format): Int = supportCode
        override fun supportsMixedMimeTypeAdaptation(): Int = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
        override fun init(index: Int, playerId: PlayerId, clock: Clock) {}
        override fun getMediaClock(): MediaClock? = null
        override fun getState(): Int = Renderer.STATE_DISABLED
        override fun enable(
            configuration: RendererConfiguration,
            formats: Array<out Format>,
            stream: SampleStream,
            positionUs: Long,
            joining: Boolean,
            mayRenderStartOfStream: Boolean,
            startPositionUs: Long,
            offsetUs: Long,
            mediaPeriodId: MediaSource.MediaPeriodId
        ) {}
        override fun start() {}
        override fun replaceStream(
            formats: Array<out Format>,
            stream: SampleStream,
            startPositionUs: Long,
            offsetUs: Long,
            mediaPeriodId: MediaSource.MediaPeriodId
        ) {}
        override fun getStream(): SampleStream? = null
        override fun hasReadStreamToEnd(): Boolean = true
        override fun getReadingPositionUs(): Long = C.TIME_END_OF_SOURCE
        override fun setCurrentStreamFinal() {}
        override fun isCurrentStreamFinal(): Boolean = false
        override fun maybeThrowStreamError() {}
        override fun resetPosition(positionUs: Long, joining: Boolean) {}
        override fun setTimeline(timeline: Timeline) {}
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {}
        override fun isReady(): Boolean = true
        override fun isEnded(): Boolean = false
        override fun stop() {}
        override fun disable() {}
        override fun reset() {}
        override fun handleMessage(messageType: Int, message: Any?) {}
    }
}
