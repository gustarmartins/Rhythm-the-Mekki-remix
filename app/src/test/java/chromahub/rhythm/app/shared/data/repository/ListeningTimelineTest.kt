/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

class ListeningTimelineTest {
    private val utc = ZoneOffset.UTC
    private val start = Instant.parse("2026-01-03T00:00:00Z").toEpochMilli()

    @Test
    fun adjacentOverlappingAndDuplicateRecordingsCountOnce() {
        val intervals = listOf(
            PlaybackSpan(7, 10), PlaybackSpan(2, 4), PlaybackSpan(10, 15),
            PlaybackSpan(5, 6), PlaybackSpan(1, 5), PlaybackSpan(5, 6),
            PlaybackSpan(22, 22), PlaybackSpan(17, 15)
        )
        assertEquals(listOf(PlaybackSpan(1, 6), PlaybackSpan(7, 15)), mergeSpans(intervals))
        val history = ListeningTimeline(intervals)
        assertEquals(0L, history.todayMs(1, utc))
        assertEquals(5L, history.todayMs(7, utc))
        assertEquals(7L, history.todayMs(9, utc))
        assertEquals(13L, history.todayMs(16, utc))
    }

    @Test
    fun progressChangesKeepTheExistingSeekPauseAndMinuteBoundaries() {
        val history = ListeningTimeline(listOf(PlaybackSpan(start, start + 30_000)))
        val now = start + 600_000
        assertEquals(1, history.todayMinutes(0.25f, 120_000, true, now, utc))
        assertEquals(0, history.todayMinutes(0.2499f, 120_000, true, now, utc))
        assertEquals(2, history.todayMinutes(0.75f, 120_000, true, now, utc))
        assertEquals(0, history.todayMinutes(0.75f, 120_000, false, now, utc))
        assertEquals(0, history.todayMinutes(0.75f, 0, true, now, utc))
    }

    @Test
    fun localMidnightTravelAndMovingClockClipTheSameRecordedTimeline() {
        val history = ListeningTimeline(listOf(PlaybackSpan(start - 100, start + 100)))
        assertEquals(0L, history.todayMs(start, utc))
        assertEquals(100L, history.todayMs(start + 250, utc))
        assertEquals(200L, history.todayMs(start + 250, ZoneId.of("America/Sao_Paulo")))
        assertEquals(15L, history.todayMs(start + 15, utc))
        assertEquals(0L, history.todayMs(start + 86_400_000, utc))
        assertEquals(0L, ListeningTimeline(emptyList()).todayMs(start, utc))
    }

    @Test
    fun springAndAutumnDaysAreMeasuredFromTheLocalMidnight() {
        val zone = ZoneId.of("America/New_York")
        for ((time, hours) in listOf("2026-03-09T03:59:59Z" to 23, "2026-11-02T04:59:59Z" to 25)) {
            val now = Instant.parse(time).toEpochMilli()
            val history = ListeningTimeline(listOf(PlaybackSpan(now - 100_000_000, now + 5_000)))
            assertEquals(hours * 3_600_000L - 1_000, history.todayMs(now, zone))
        }
    }

    @Test
    fun randomRangesMatchIndependentPerMillisecondReference() {
        val random = Random(11)
        repeat(50) {
            val spans = List(41) {
                val offset = random.nextLong(-50, 350)
                PlaybackSpan(start + offset, start + offset + random.nextLong(-3, 31))
            }
            val history = ListeningTimeline(spans)
            var duration = 0L
            for (tick in start..start + 400) {
                assertEquals(duration, history.todayMs(tick, utc))
                if (spans.any { tick >= it.startMillis && tick < it.endMillis }) duration++
            }
        }
    }
}
