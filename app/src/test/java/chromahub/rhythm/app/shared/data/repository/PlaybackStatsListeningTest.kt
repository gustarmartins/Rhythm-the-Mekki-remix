/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.shared.data.repository

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class PlaybackStatsListeningTest {
    @Test
    fun guardUsesRecordedTimeWithoutReplacingTheStatsScreenAndInvalidatesEveryWriter() {
        val context = RuntimeEnvironment.getApplication()
        val repo = PlaybackStatsRepository.getInstance(context)
        val start = LocalDate.of(2026, 1, 3).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val now = start + 600_000L
        fun record(id: String, millis: Long, end: Long) {
            repo.recordSimplePlayback(id, id, "artist", null, null, millis, start + end)
        }
        repo.clearHistory()
        try {
            runBlocking {
                record("one", 90_000, 30_000)
                record("two", 60_000, 75_000)
                record("three", 65_000, 625_000)
                val expected = repo.loadSummary(StatsTimeRange.TODAY, nowMillis = now)
                assertEquals(115_000L, expected.totalDurationMs)
                val weekly = repo.loadSummary(StatsTimeRange.WEEK, nowMillis = now)
                val history = repo.listeningHistory.first()
                assertEquals(expected.totalDurationMs, history.todayMs(now))
                repeat(60) { assertSame(history, repo.listeningHistory.first()) }
                assertSame(weekly, repo.statsSummary.value)
                record("four", 15_000, 300_000)
                val updated = repo.listeningHistory.first()
                assertNotSame(history, updated)
                assertEquals(130_000L, updated.todayMs(now))
                repo.restorePlaybackHistory("""[null,{"songId":"restored","timestamp":$now,"durationMs":7000}]""")
                assertEquals(7_000L, repo.listeningHistory.first().todayMs(now))
                repo.clearHistory()
                assertEquals(0L, repo.listeningHistory.first().todayMs(now))
            }
        } finally {
            repo.clearHistory()
        }
    }
}
