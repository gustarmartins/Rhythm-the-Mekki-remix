// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class JamesPlaybackTest {
    private val preset = JamesProfile(true, emptyList(), emptyList(), -6.0, 0.0, 80.0, emptyList())
    @Test fun carModeRequiresProjectionAndHonorsMasterOff() {
        val car = JamesSelection(JamesScope.PROJECTION, SavedJamesPreset("Car", preset))
        assertNull(car.active)
        assertSame(preset, car.copy(projected = true).active)
        assertNull(car.copy(scope = JamesScope.OFF, projected = true).active)
        assertSame(preset, car.copy(scope = JamesScope.ALL).active)
        assertNull(car.copy(scope = JamesScope.ALL, preset = SavedJamesPreset("Dry", preset.copy(enabled = false))).active)
    }

    @Test fun rendererRampsInAndOutAndReportsOnlyProcessedFrames() {
        val source = object : JamesPlaybackSource {
            override var activeProfile: JamesProfile? = null
            var counted = 0
            val built = JamesDesignCache(preset, Executor { it.run() })
            override fun designs(profile: JamesProfile) = built
            override fun rendered(profile: JamesProfile, rate: Int, channels: Int, frames: Int) {
                counted += frames
            }
        }
        val playback = JamesPlayback(source)
        fun block(): ShortArray = ShortArray(960) { 10000 }.also { playback.process(it, it.size, 48000, 2) }
        assertTrue(playback.bypassed())
        source.activeProfile = preset
        block() // Request the design. Production computes coefficients on a worker.
        val first = block()
        assertEquals(10000, first.first().toInt())
        assertTrue(first.last() in 5000..5050)
        repeat(101) { block() }
        assertTrue(source.counted >= 48000)
        assertEquals(5012, block().last().toInt())
        source.activeProfile = null
        val release = block()
        assertEquals(5012, release.first().toInt())
        assertTrue(release.last() > 9900)
        assertTrue(playback.bypassed())
        assertTrue(block().all { it == 10000.toShort() })
    }
}
