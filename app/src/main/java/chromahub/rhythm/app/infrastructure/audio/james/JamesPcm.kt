// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import kotlin.math.*

/** Normalized biquad; coefficients are shared, while each deck owns its delay lines. */
internal class JamesBiquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    fun responseDb(cosine: Double, sine: Double): Double {
        val c2 = 2*cosine*cosine - 1
        val s2 = 2*sine*cosine
        val nr = b0 + b1*cosine + b2*c2
        val ni = b1*sine + b2*s2
        val dr = 1 + a1*cosine + a2*c2
        val di = a1*sine + a2*s2
        return 10 * log10((nr*nr + ni*ni) / (dr*dr + di*di))
    }
}

internal class JamesDesign(profile: JamesProfile, rate: Int) {
    private val curves = listOf(profile.tone, profile.graphic)
    val scale = 10.0.pow((profile.gainDb + curves.sumOf { it.firstOrNull()?.db ?: 0.0 })/20)
    val sections = curves.flatMap { fit(it, rate) }.toTypedArray()
    val ceiling = 10.0.pow(profile.ceilingDb/20)
    val release = -expm1(-1000/(rate*profile.releaseMs))

    private fun fit(curve: List<EqPoint>, rate: Int): List<JamesBiquad> {
        if (curve.size < 2) return emptyList()
        val shelves = curve.zipWithNext().mapNotNull { (low, high) ->
            val mid = if (low.hz == 0.0) high.hz/2 else sqrt(low.hz*high.hz)
            if (mid >= rate*.5 || low.db == high.db) return@mapNotNull null
            val a = 10.0.pow((high.db-low.db)/40)
            val angle = 2*PI*mid/rate
            val c = cos(angle)
            val beta = sqrt(2*a)*sin(angle)
            val d = a+1 - (a-1)*c + beta
            JamesBiquad(a*(a+1 + (a-1)*c + beta)/d, -2*a*(a-1 + (a+1)*c)/d,
                a*(a+1 + (a-1)*c - beta)/d, 2*(a-1 - (a+1)*c)/d, (a+1 - (a-1)*c-beta)/d)
        }
        // Shelf transitions overlap. Fit the residual at each authored frequency with a
        // peaking section whose bandwidth follows the local log-frequency spacing.
        val points = curve.filter { it.hz > 0 && it.hz < rate*.5 }
        if (points.isEmpty()) return shelves
        val n = points.size
        val cosines = DoubleArray(n) { cos(2*PI*points[it].hz/rate) }
        val sines = DoubleArray(n) { sin(2*PI*points[it].hz/rate) }
        val alphas = DoubleArray(n) { i ->
            val octave = ln(2.0)
            val left = if (i > 0) ln(points[i].hz/points[i-1].hz) else null
            val right = if (i+1 < n) ln(points[i+1].hz/points[i].hz) else null
            val width = minOf(left ?: right ?: octave, right ?: left ?: octave)
            sines[i] * sinh(width.coerceAtMost(octave)/2)
        }
        val residual = DoubleArray(n) { i -> points[i].db - curve.first().db -
            shelves.sumOf { it.responseDb(cosines[i], sines[i]) } }
        val gains = residual.copyOf()
        var best: List<JamesBiquad> = emptyList()
        var bestError = residual.maxOf { abs(it) }
        if (bestError <= .025) return shelves
        repeat(10) {
            val peaks = gains.indices.map { i ->
                val a = 10.0.pow(gains[i]/40)
                val d = 1 + alphas[i]/a
                val b1 = -2*cosines[i]/d
                JamesBiquad((1 + alphas[i]*a)/d, b1, (1-alphas[i]*a)/d, b1, (1-alphas[i]/a)/d)
            }
            val errors = DoubleArray(n) { i -> residual[i] - peaks.sumOf { it.responseDb(cosines[i], sines[i]) } }
            val worst = errors.maxOf { abs(it) }
            if (!worst.isFinite()) return shelves + best
            if (worst < bestError) { best = peaks; bestError = worst }
            if (worst <= .025) return shelves + peaks
            for (i in gains.indices) gains[i] += .65*errors[i]
        }
        return shelves + best
    }
}

internal class JamesPcm(private val design: JamesDesign, channels: Int) {
    private val z1 = Array(channels) { DoubleArray(design.sections.size) }
    private val z2 = Array(channels) { DoubleArray(design.sections.size) }
    private var limiter = 1.0

    fun processFrame(frame: DoubleArray) {
        var peak = 0.0
        for (ch in frame.indices) {
            var x = frame[ch]*design.scale
            val s1 = z1[ch]
            val s2 = z2[ch]
            for (i in design.sections.indices) {
                val s = design.sections[i]
                val y = s.b0*x + s1[i]
                s1[i] = s.b1*x - s.a1*y + s2[i]
                s2[i] = s.b2*x - s.a2*y
                x = y
            }
            frame[ch] = x
            peak = max(peak, abs(x))
        }
        val target = if (peak > design.ceiling) design.ceiling/peak else 1.0
        limiter = min(target, limiter + (1-limiter)*design.release)
        for (ch in frame.indices) frame[ch] *= limiter
    }
}
