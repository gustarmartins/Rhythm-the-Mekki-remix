// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.service.player

import kotlin.math.*

internal object SmartOverlap {
    const val BIN_MS = 100
    /** Prefer an overlap where the two recordings are not simultaneously at full level. */
    fun duration(outro: DoubleArray, intro: DoubleArray, maximum: Int, speed: Float): Int {
        if (maximum < 500 || !speed.isFinite() || speed <= 0) return maximum
        val count = minOf(outro.size, intro.size, (maximum * speed / BIN_MS).toInt())
        if (count < 3) return maximum
        val outPeak = outro.takeLast(count).max()
        val inPeak = intro.take(count).max()
        if (minOf(outPeak, inPeak) < .0001) return maximum
        val reference = maxOf(outPeak, inPeak)
        // Measure the combined boundary envelope. Dense endings get a shorter overlap;
        // space at either edge allows a longer introduction.
        var collision = 0.0
        for (i in 0 until count) {
            collision += min(outro[outro.size-count+i]/reference, intro[i]/reference)
        }
        return (maximum * (1.0 - .65 * collision/count)).roundToInt().coerceIn(500, maximum)
    }
}
