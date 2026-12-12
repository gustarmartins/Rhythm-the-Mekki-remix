/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.repository

import java.time.Instant
import java.time.ZoneId

internal data class PlaybackSpan(val startMillis: Long, val endMillis: Long) {
    val durationMs: Long get() = (endMillis - startMillis).coerceAtLeast(0L)
}

internal fun mergeSpans(spans: List<PlaybackSpan>): List<PlaybackSpan> {
    val sorted = spans.filter { it.endMillis > it.startMillis }.sortedBy { it.startMillis }
    if (sorted.isEmpty()) return emptyList()
    val merged = mutableListOf<PlaybackSpan>()
    var start = sorted.first().startMillis
    var end = sorted.first().endMillis
    for (i in 1 until sorted.size) {
        val next = sorted[i]
        if (next.startMillis <= end) {
            end = maxOf(end, next.endMillis)
        } else {
            merged.add(PlaybackSpan(start, end))
            start = next.startMillis
            end = next.endMillis
        }
    }
    merged.add(PlaybackSpan(start, end))
    return merged
}

/** Only time ranges survive a history read. The media library and song rankings stay out of progress updates. */
internal class ListeningTimeline(events: List<PlaybackSpan>) {
    private val spans = mergeSpans(events)
    private val prefixMs = LongArray(spans.size + 1).also { sums ->
        spans.forEachIndexed { i, span -> sums[i + 1] = sums[i] + span.durationMs }
    }

    private fun playedBefore(time: Long): Long {
        val index = spans.binarySearchBy(time) { it.startMillis }
        if (index >= 0) return prefixMs[index]
        val previous = -index - 2
        if (previous < 0) return 0
        val span = spans[previous]
        return prefixMs[previous] + (minOf(time, span.endMillis) - span.startMillis)
    }

    fun todayMs(
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Long {
        val midnight = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone)
        return playedBefore(nowMs) - playedBefore(midnight.toInstant().toEpochMilli())
    }

    fun todayMinutes(
        progress: Float,
        durationMs: Long,
        playing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Int {
        val activeMs = if (playing && durationMs > 0) (progress * durationMs).toLong() else 0L
        return ((todayMs(nowMs, zone) + activeMs) / 60_000L).toInt().coerceAtLeast(0)
    }
}
