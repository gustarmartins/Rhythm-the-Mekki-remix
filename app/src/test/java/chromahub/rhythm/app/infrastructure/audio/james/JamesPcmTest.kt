// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class JamesPcmTest {
    private fun xml(gain: Double = 0.0, ceiling: Double = 0.0, extra: String = "") = """<map>
        <boolean name="dsp.masterswitch.enable" value="true"/>
        <string name="dsp.masterswitch.postgain">$gain</string>
        <string name="dsp.masterswitch.limthreshold">$ceiling</string>
        <string name="dsp.masterswitch.limrelease">80</string>$extra</map>"""

    @Test fun savedGainAndLinkedLimiterPreserveStereoImage() {
        val p = JamesPcm(JamesDesign(JamesProfile.parse(xml(-6.0, -12.0)), 48000), 2)
        val quiet = doubleArrayOf(.1, -.05)
        p.processFrame(quiet)
        assertEquals(.1 * 10.0.pow(-6.0/20), quiet[0], 1e-10)
        val peak = doubleArrayOf(1.0, -.5)
        p.processFrame(peak)
        assertEquals(10.0.pow(-12.0/20), peak[0], 1e-9)
        assertEquals(-peak[0]/2, peak[1], 1e-9)
        val after = doubleArrayOf(.1, 0.0)
        p.processFrame(after)
        assertTrue(after[0] < quiet[0])
        repeat(48000) { after[0] = .1; p.processFrame(after) }
        assertEquals(quiet[0], after[0], 1e-6)
    }
    @Test fun toneAndGraphicCurvesStackAndTrackSampleRate() {
        val settings = """<boolean name="dsp.tone.enable" value="true"/>
            <string name="dsp.tone.eq.custom">80;8000;-6;6</string>
            <boolean name="dsp.streq.enable" value="true"/>
            <string name="dsp.streq.stringp">GraphicEQ: 0 -2;</string>
            <boolean name="dsp.convolver.enable" value="true"/>"""
        val p = JamesProfile.parse(xml(extra = settings))
        assertEquals(listOf("convolver"), p.omitted)
        for (rate in listOf(44100, 48000, 96000)) {
            fun response(hz: Int): Double {
                val dsp = JamesPcm(JamesDesign(p, rate), 2)
                var power = 0.0
                val frame = DoubleArray(2)
                repeat(rate) { i ->
                    frame[0] = .01*sin(2*PI*hz*i/rate)
                    frame[1] = 0.0
                    dsp.processFrame(frame)
                    assertEquals(0.0, frame[1], 0.0)
                    if (i >= rate/2) power += frame[0]*frame[0]
                }
                return 10*log10(4*power/rate/.0001)
            }
            assertEquals(-8.0, response(40), .1)
            assertEquals(4.0, response(10000), .1)
        }
    }
    @Test fun fitsAlternatingAdjacentControlPointsAtEachSampleRate() {
        val p = JamesProfile.parse(xml(extra = """<boolean name="dsp.tone.enable" value="true"/>
            <string name="dsp.tone.eq.custom">63;100;160;250;400;630;1000;4;-3;2;-2;5;-4;1</string>"""))
        for (rate in listOf(44100, 48000, 96000)) {
            val d = JamesDesign(p, rate)
            for (point in p.tone) {
                val w = 2*PI*point.hz/rate
                val actual = 20*log10(d.scale) + d.sections.sumOf { it.responseDb(cos(w), sin(w)) }
                assertEquals("at ${point.hz} Hz / $rate", point.db, actual, .05)
            }
        }
    }
    @Test fun invalidXmlAndCurvesCannotReplaceAValidPreset() {
        val bad = listOf("<map/>", xml(Double.NaN), "<!DOCTYPE map>" + xml(),
            xml(extra = """<boolean name="dsp.tone.enable" value="true"/><string name="dsp.tone.eq.custom">200;50;1;3</string>"""))
        bad.forEach { input -> assertTrue(runCatching { JamesProfile.parse(input) }.isFailure) }
        assertFalse(JamesProfile.parse(xml().replace("value=\"true\"", "value=\"false\"")).enabled)
    }
}
