package chromahub.rhythm.app.util

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class BluetoothLyricsAutoPlanTest {
    private fun plan(vararg lines: Pair<Long, String>, words: List<LongArray?> = emptyList(),
        digits: Int = 23, scrolls: Boolean = true) = BluetoothLyricsAutoPlan.build(
        lines.map { it.first }.toLongArray(), lines.map { it.second }, words, digits, scrolls)

    private fun fits(text: String, digits: Int = 23) =
        BluetoothLyricsAutoPlan.width(text) <= digits * BluetoothLyricsAutoPlan.width("0")

    /** Text filmed on the Citroën C3, whose ruler reads 23. */
    @Test fun widthMatchesWhatTheC3Displayed() {
        listOf("12345678901234567890123", "ABCDEFGHIJKLMNOPQRS", "one two three four five six se",
            "ill till lit fill still tilt jilt wilt").forEach { assertTrue(it, fits(it)) }
        listOf("123456789012345678901234", "one two three four five six seven", "MAMMA WOMAN WARM MM",
            "first long line that has to scroll").forEach { assertFalse(it, fits(it)) }
    }

    @Test fun lineThatFitsIsNeverSplit() {
        val cues = plan(1_000L to "seven little bits all fit here", 2_000L to "next").cues
        assertEquals(listOf("seven little bits all fit here", "next"), cues.map { it.text })
        assertEquals(1_000L, cues[0].atMs)
    }

    @Test fun longLineScrollsWholeOnlyWhenThereIsTime() {
        val line = "this line is a little wider than the panel"
        assertEquals(listOf(line), plan(0L to line, 9_000L to "").cues.map { it.text }.filter { it.isNotEmpty() })
        assertTrue(plan(0L to line, 2_500L to "").cues.count { it.text.isNotEmpty() } > 1)
        assertTrue(plan(0L to line, 9_000L to "", scrolls = false).cues.count { it.text.isNotEmpty() } > 1)
    }

    @Test fun titleNeverExceedsWhatTheCarKeeps() {
        val line = List(20) { "word$it" }.joinToString(" ")
        val cues = plan(0L to line, 60_000L to "end").cues
        assertTrue(cues.all { it.text.length <= 60 })
        assertEquals("$line end", cues.joinToString(" ") { it.text })
    }

    @Test fun splitIsEvenInsteadOfLeavingOneWordBehind() {
        val pieces = plan(0L to "alpha bravo charlie delta echo golf", 2_000L to "").cues.map { it.text }.filter { it.isNotEmpty() }
        assertEquals(2, pieces.size)
        assertTrue(pieces.toString(), pieces.all { it.split(' ').size >= 3 })
    }

    @Test fun piecesFollowTheSingerWhenWordTimesExist() {
        val text = "alpha bravo charlie delta echo golf"
        val cues = plan(10_000L to text, 14_000L to "", scrolls = false,
            words = listOf(longArrayOf(10_000, 10_200, 10_400, 12_900, 13_200, 13_500), null)).cues
        assertEquals(12_900L, cues[1].atMs)
    }

    @Test fun piecesDoNotWaitForALongInstrumentalGap() {
        val cues = plan(0L to "alpha bravo charlie delta echo golf", 40_000L to "", scrolls = false).cues
        assertTrue(cues[1].atMs in 1_000L..4_000L)
    }

    @Test fun lyricGapClearsTheLine() {
        val cues = plan(0L to "sung", 3_000L to " ", 9_000L to "again").cues
        assertEquals(listOf("sung", "", "again"), cues.map { it.text })
    }

    /** One romanized line covers two original lines; online and local files often split differently. */
    @Test fun romanizedLineStaysForEveryOriginalLineItCovers() {
        val times = longArrayOf(0, 2_700, 6_000, 9_000, 12_000, 30_000)
        val originals = listOf("一", "二", "三", "四", " ", "五")
        val cues = BluetoothLyricsAutoPlan.build(times, listOf("ichi ni", "", "san shi", "san shi", "", ""),
            originals = originals).cues
        assertEquals(listOf(0L to "ichi ni", 6_000L to "san shi", 12_000L to "", 30_000L to ""),
            cues.map { it.atMs to it.text })
        assertEquals(listOf(0, 2, 4, 5), cues.map { it.lineIndex })
    }

    @Test fun repeatedLyricAndLongUncoveredPartAreNotTreatedAsCovered() {
        val repeated = BluetoothLyricsAutoPlan.build(longArrayOf(0, 3_000), listOf("la", "la"), originals = listOf("ラ", "ラ"))
        assertEquals(2, repeated.cues.size)
        val stale = BluetoothLyricsAutoPlan.build(longArrayOf(0, 5_000, 11_000), listOf("ichi", "", ""),
            originals = listOf("一", "二", "三"))
        assertEquals(listOf("ichi", ""), stale.cues.map { it.text })
    }

    @Test fun flashingLinesAreJoinedWhenBothFit() {
        assertEquals("go now / then stop", plan(0L to "go now", 400L to "then stop", 3_000L to "later").cues[0].text)
    }

    @Test fun everyWordIsShownInOrderForAnySong() {
        val vocabulary = listOf("a", "I", "we", "run", "home", "night", "forever", "beautiful", "WOW", "somewhere", "não", "don't")
        repeat(400) { seed ->
            val random = Random(seed)
            var at = 0L
            val lines = List(60) {
                val line = at to List(random.nextInt(1, 14)) { vocabulary.random(random) }.joinToString(" ")
                at += random.nextLong(250, 6_000)
                line
            }
            val digits = random.nextInt(12, 41)
            val scrolls = random.nextBoolean()
            val cues = plan(*lines.toTypedArray(), digits = digits, scrolls = scrolls).cues
            assertEquals(lines.joinToString(" ") { it.second }, cues.joinToString(" ") { it.text }.replace(" / ", " "))
            cues.zipWithNext { a, b -> assertTrue(b.atMs - a.atMs >= BluetoothLyricsAutoPlan.MIN_GAP_MS) }
            assertTrue(cues.all { it.text.length <= 60 && (scrolls || fits(it.text, digits)) })
        }
    }

    @Test fun fastSectionStaysCloseToTheSong() {
        // 2.2 lines a second for 20 seconds, then a normal line.
        val lines = List(44) { it * 450L to "quick line $it" } + (20_500L to "slow again")
        val cues = plan(*lines.toTypedArray()).cues
        assertTrue(kotlin.math.abs(cues.last().atMs - 20_500L) <= 300L)
    }

    @Test fun playbackSpeedKeepsRealGapsAndEveryWord() {
        val lines = List(80) { it * 900L to "every quick line number $it keeps all of its words" }
        for (speed in listOf(0.5f, 0.75f, 1.25f, 1.5f, 2f, 3f)) {
            val cues = BluetoothLyricsAutoPlan.build(lines.map { it.first * 2 }.toLongArray(),
                lines.map { it.second }, speed = speed).cues
            assertEquals(lines.joinToString(" ") { it.second }, cues.joinToString(" ") { it.text }.replace(" / ", " "))
            cues.zipWithNext { a, b -> assertTrue("$speed", (b.atMs - a.atMs) / speed >= BluetoothLyricsAutoPlan.MIN_GAP_MS - 1) }
        }
    }

    @Test fun fasterPlaybackLeavesNoTimeToScroll() {
        val line = "this line is a little wider than the panel"
        fun pieces(speed: Float) = BluetoothLyricsAutoPlan.build(longArrayOf(0, 6_000), listOf(line, ""),
            speed = speed).cues.count { it.text.isNotEmpty() }
        assertEquals(1, pieces(1f))
        assertTrue(pieces(2f) > 1)
    }

    @Test fun linesStartAtTheirSongPositionAtAnySpeed() {
        for (speed in listOf(0.5f, 1f, 1.33f, 2f)) {
            val cues = BluetoothLyricsAutoPlan.build(longArrayOf(10_000, 20_000, 30_000), listOf("one", "two", "three"),
                speed = speed).cues
            cues.zip(listOf(10_000L, 20_000L, 30_000L)).forEach { (cue, at) ->
                assertTrue("$speed ${cue.atMs}", kotlin.math.abs(cue.atMs - at) <= 3)
            }
        }
    }

    /** Lyrics timed for a 200 s original, played from a 160 s Nightcore file. */
    @Test fun nightcoreFileUsesRescaledLineAndWordTimes() {
        val original = "[00:10.00]<00:10.00>alpha <00:11.00>bravo <00:12.00>charlie <00:14.00>delta <00:15.00>echo <00:16.00>golf\n" +
            "[00:18.00]<00:18.00>later"
        val adjusted = LyricsTimingPolicy.adjustToTrackDuration(
            chromahub.rhythm.app.shared.data.model.LyricsData(plainLyrics = null, syncedLyrics = original,
                sourceDurationMs = 200_000L), targetDurationMs = 160_000L, isTempoEdited = true)
        val lines = LyricsParser.parseLyrics(adjusted.syncedLyrics!!)
        val times = lines.map { it.timestamp }.toLongArray()
        val texts = lines.map { it.text }
        val words = BluetoothLyricsWordTiming.align(times, texts,
            BluetoothLyricsWordTiming.read(adjusted.syncedLyrics, adjusted.wordByWordLyrics))
        val cues = BluetoothLyricsAutoPlan.build(times, texts, words, scrolls = false).cues
        assertEquals(listOf("alpha bravo charlie", "delta echo golf", "later"), cues.map { it.text })
        assertEquals(8_000L, cues[0].atMs)
        assertEquals(11_200L, cues[1].atMs)
        assertEquals(14_400L, cues[2].atMs)
    }

    @Test fun lookupReportsCurrentAndNextCue() {
        val plan = plan(1_000L to "one", 3_000L to "two")
        assertNull(plan.cueAt(999))
        assertEquals("one", plan.cueAt(1_000)?.text)
        assertEquals(500L, plan.untilNextMs(2_500))
        assertEquals("two", plan.cueAt(99_000)?.text)
        assertNull(plan.untilNextMs(3_000))
    }

    @Test fun nextLineSkipsGapsAndEndsWithTheSong() {
        val plan = plan(1_000L to "one", 3_000L to "", 5_000L to "two", 7_000L to "two", 9_000L to "three")
        assertEquals("one", plan.nextTextAfter(0))
        assertEquals("two", plan.nextTextAfter(1_000))
        assertEquals("two", plan.nextTextAfter(5_000))
        assertEquals("three", plan.nextTextAfter(7_000))
        assertNull(plan.nextTextAfter(9_000))
    }

    @Test fun albumRowIsOnlyBorrowedWhenItCanBeRestored() {
        assertEquals("next lyric", BluetoothLyricsAutoPlan.albumRow("Real album", "next lyric"))
        assertEquals("Real album", BluetoothLyricsAutoPlan.albumRow("Real album", null))
        assertNull(BluetoothLyricsAutoPlan.albumRow("", "next lyric"))
    }

    @Test fun rulerMarksMatchTheirPosition() {
        (1..59).forEach { digits ->
            val mark = BluetoothLyricsAutoPlan.rulerMark(digits)
            assertEquals(mark.last(), BluetoothLyricsAutoPlan.RULER[digits - 1])
        }
        assertEquals("B3", BluetoothLyricsAutoPlan.rulerMark(23))
        assertEquals("B", BluetoothLyricsAutoPlan.rulerMark(20))
    }

    @Test fun wordTimesSurviveDifferentSpacing() {
        val timed = listOf(BluetoothLyricsWordTiming.TimedLine(5_000, listOf(
            BluetoothLyricsWordTiming.TimedWord("runnin'", 5_000), BluetoothLyricsWordTiming.TimedWord("my", 5_300),
            BluetoothLyricsWordTiming.TimedWord("yes", 5_600), BluetoothLyricsWordTiming.TimedWord("ter", 5_700),
            BluetoothLyricsWordTiming.TimedWord("day", 5_800))))
        val aligned = BluetoothLyricsWordTiming.align(longArrayOf(5_010), listOf("runnin'my yesterday"), timed)
        assertArrayEquals(longArrayOf(5_000, 5_600), aligned.single())
    }

    @Test fun mismatchedWordTimesAreIgnored() {
        val timed = listOf(BluetoothLyricsWordTiming.TimedLine(5_000,
            listOf(BluetoothLyricsWordTiming.TimedWord("other", 5_000))))
        assertNull(BluetoothLyricsWordTiming.align(longArrayOf(5_000), listOf("different text"), timed).single())
    }

    @Test fun profilesSavedBeforeAutoStayManual() {
        val type = object : TypeToken<Map<String, BluetoothLyricsProfile>>() {}.type
        val saved = """{"address:10:20:30:40:50:61":{"maxChunkChars":24,"metadataUpdateIntervalMs":850,
            "minChunkHoldMs":650,"offsetMs":-600,"scrollCharsPerSecond":1,"textMode":"ROMANIZATION"}}"""
        val profile = Gson().fromJson<Map<String, BluetoothLyricsProfile>>(saved, type).values.single()
        assertFalse(profile.auto)
        assertFalse(profile.showNextLine)
        assertEquals(BluetoothLyricsAutoPlan.DEFAULT_PANEL_DIGITS, profile.panelDigits)
        assertTrue(profile.panelScrolls)
        assertEquals(-600, profile.offsetMs)
        assertEquals(24, profile.maxChunkChars)
    }
}
