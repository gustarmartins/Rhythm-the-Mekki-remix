// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import kotlin.math.roundToInt

internal interface JamesPlaybackSource {
    val activeProfile: JamesProfile?
    fun designs(profile: JamesProfile): JamesDesignCache
    fun rendered(profile: JamesProfile, rate: Int, channels: Int, frames: Int)
}

/** A/B decks have independent filter and limiter history. Nothing reads storage on the audio thread. */
internal class JamesPlayback(private val library: JamesPlaybackSource) {
    private var countedFrames = 0
    private var target: JamesProfile? = null
    private var requested: JamesProfile? = null
    private var designs: JamesDesignCache? = null
    private var renderer: JamesPcm? = null
    private var previous: JamesPcm? = null
    private var rate = 0
    private var frame = DoubleArray(0)
    private var oldFrame = DoubleArray(0)
    private var fade = 0
    private var fadeLength = 1

    fun bypassed() = library.activeProfile == null && renderer == null && fade == 0
    fun reset() {
        countedFrames = 0
        requested = null
        designs = null
        target = null
        renderer = null
        previous = null
        fade = 0
        rate = 0
    }
    private fun prepareRenderer(sampleRate: Int, channels: Int): JamesProfile? {
        val profile = library.activeProfile
        if (rate != sampleRate || frame.size != channels) {
            reset()
            rate = sampleRate
            frame = DoubleArray(channels)
            oldFrame = DoubleArray(channels)
            fadeLength = (rate / 100).coerceAtLeast(1)
        }
        if (requested !== profile) {
            requested = profile
            designs = profile?.let { library.designs(it) }
        }
        val design = designs?.forRate(rate)
        val ready = profile.takeIf { design != null }
        if (ready !== target) {
            countedFrames = 0
            previous = renderer
            target = ready
            renderer = design?.let { JamesPcm(it, channels) }
            fade = fadeLength
        }
        return ready
    }

    fun process(samples: ShortArray, count: Int, sampleRate: Int, channels: Int) {
        val ready = prepareRenderer(sampleRate, channels)
        if (renderer == null && fade == 0) return
        var i = 0
        while (i + channels <= count) {
            for (ch in frame.indices) frame[ch] = samples[i+ch].toDouble()/32768
            if (fade > 0) {
                frame.copyInto(oldFrame)
                previous?.processFrame(oldFrame)
            }
            renderer?.processFrame(frame)
            val oldWeight = fade.toDouble()/fadeLength
            for (ch in frame.indices) {
                val x = if (fade == 0) frame[ch] else oldFrame[ch]*oldWeight + frame[ch]*(1-oldWeight)
                samples[i+ch] = (x*32768).roundToInt().coerceIn(-32768,32767).toShort()
            }
            if (fade > 0 && --fade == 0) previous = null
            i += channels
        }
        if (ready != null) {
            countedFrames += count / channels
            if (countedFrames >= rate) {
                library.rendered(ready, rate, channels, countedFrames)
                countedFrames = 0
            }
        }
    }

    fun processFloat(samples: FloatArray, count: Int, sampleRate: Int, channels: Int) {
        val ready = prepareRenderer(sampleRate, channels)
        if (renderer == null && fade == 0) return
        var i = 0
        while (i + channels <= count) {
            for (ch in frame.indices) frame[ch] = samples[i + ch].toDouble()
            if (fade > 0) {
                frame.copyInto(oldFrame)
                previous?.processFrame(oldFrame)
            }
            renderer?.processFrame(frame)
            val oldWeight = fade.toDouble() / fadeLength
            for (ch in frame.indices) {
                val x = if (fade == 0) frame[ch] else oldFrame[ch] * oldWeight + frame[ch] * (1 - oldWeight)
                samples[i + ch] = x.toFloat()
            }
            if (fade > 0 && --fade == 0) previous = null
            i += channels
        }
        if (ready != null) {
            countedFrames += count / channels
            if (countedFrames >= rate) {
                library.rendered(ready, rate, channels, countedFrames)
                countedFrames = 0
            }
        }
    }
}
