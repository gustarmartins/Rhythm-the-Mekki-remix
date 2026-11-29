// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import kotlin.math.*

/** Log-spaced shelf transitions reproduce the authored curve in Rhythm's causal EQ. */
internal class JamesPcm(profile: JamesProfile, rate: Int, channels: Int) {
    private class Shelf(low: EqPoint, high: EqPoint, rate: Int, channels: Int) {
        val z1 = DoubleArray(channels)
        val z2 = DoubleArray(channels)
        val b0: Double; val b1: Double; val b2: Double; val a1: Double; val a2: Double
        init {
            val midpoint = if (low.hz == 0.0) high.hz/2 else sqrt(low.hz * high.hz)
            val angle = 2 * PI * midpoint / rate
            val a = 10.0.pow((high.db-low.db)/40)
            val c = cos(angle)
            val beta = sqrt(2*a) * sin(angle)
            val d = a+1 - (a-1)*c + beta
            b0 = a*(a+1 + (a-1)*c + beta)/d
            b1 = -2*a*(a-1 + (a+1)*c)/d
            b2 = a*(a+1 + (a-1)*c - beta)/d
            a1 = 2*(a-1 - (a+1)*c)/d
            a2 = (a+1 - (a-1)*c - beta)/d
        }
        fun process(x: Double, ch: Int): Double {
            val y = b0*x + z1[ch]
            z1[ch] = b1*x - a1*y + z2[ch]
            z2[ch] = b2*x - a2*y
            return y
        }
    }
    private val curves = listOf(profile.tone, profile.graphic)
    private val scale = 10.0.pow((profile.gainDb + curves.sumOf { it.firstOrNull()?.db ?: 0.0 })/20)
    private val sections = curves.flatMap { curve -> curve.zipWithNext().mapNotNull { (low, high) ->
        val mid = if (low.hz == 0.0) high.hz/2 else sqrt(low.hz*high.hz)
        if (mid >= rate*0.5 || low.db == high.db) null else Shelf(low, high, rate, channels)
    } }.toTypedArray()
    private val ceiling = 10.0.pow(profile.ceilingDb/20)
    private val release = -expm1(-1000/(rate*profile.releaseMs))
    private var limiter = 1.0

    fun processFrame(frame: DoubleArray) {
        var peak = 0.0
        for (ch in frame.indices) {
            var x = frame[ch]*scale
            for (s in sections) x = s.process(x, ch)
            frame[ch] = x
            peak = max(peak, abs(x))
        }
        val target = if (peak > ceiling) ceiling/peak else 1.0
        limiter = min(target, limiter + (1-limiter)*release)
        for (ch in frame.indices) frame[ch] *= limiter
    }
}
