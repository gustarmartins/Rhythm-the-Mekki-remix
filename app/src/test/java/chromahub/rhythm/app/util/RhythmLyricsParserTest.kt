package chromahub.rhythm.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class RhythmLyricsParserTest {

    @Test
    fun longRadioTimelinePreservesEveryLineBeyondOneHour() {
        val lrc = (0 until 1_000).joinToString("\n") { index ->
            val seconds = index * 4
            "[%02d:%02d.00]Radio line %d".format(java.util.Locale.ROOT,
                seconds / 60, seconds % 60, index)
        }
        val parsed = LyricsParser.parseLyrics(lrc)
        assertEquals(1_000, parsed.size)
        assertEquals(3_996_000L, parsed.last().timestamp)
        assertEquals("Radio line 999", parsed.last().text)
    }

    @Test
    fun longEnhancedRadioTimelineKeepsWordTimingAndLineOnlyFallbacks() {
        fun timestamp(milliseconds: Int): String = "%02d:%02d.%02d".format(
            java.util.Locale.ROOT, milliseconds / 60_000,
            milliseconds / 1_000 % 60, milliseconds % 1_000 / 10)
        val lrc = (0 until 1_000).joinToString("\n") { index ->
            val start = index * 4_000
            if (index % 10 == 0) "[${timestamp(start)}]Radio line $index"
            else "[${timestamp(start)}]<${timestamp(start)}>Radio <${timestamp(start + 500)}>line $index<${timestamp(start + 1_000)}>"
        }
        val parsed = LyricsParser.parseEnhancedLRC(lrc)
        assertEquals(1_000, parsed.size)
        assertEquals(3_996_000L, parsed.last().lineTimestamp)
        assertEquals(listOf("Radio", "line 999"), parsed.last().words.map { it.text })
        assertEquals("Radio line 990", parsed[990].words.single().text)
    }

    @Test
    fun neteasePartFlags_doNotRemoveSpacesBetweenFullLatinWords() {
        val line = WordByWordLyricLine(
            words = listOf(
                WordByWordWord("All", false, 12_220L, 12_400L),
                WordByWordWord("the", true, 12_400L, 12_560L),
                WordByWordWord("things", true, 12_560L, 12_800L),
                WordByWordWord("she", true, 12_800L, 13_000L),
                WordByWordWord("said", true, 13_000L, 13_250L),
                WordByWordWord(",", true, 13_250L, 13_300L)
            ),
            lineTimestamp = 12_220L,
            lineEndtime = 13_300L
        )

        assertEquals("All the things she said,", RhythmLyricsParser.toPlainText(listOf(line)))
        assertEquals(
            "[00:12.22]All the things she said,",
            RhythmLyricsParser.toLRCFormat(listOf(line))
        )
    }

    @Test
    fun explicitSyllableBoundaries_stillJoinPartsWithinLatinWords() {
        val line = WordByWordLyricLine(
            words = listOf(
                WordByWordWord("Some", false, 1_000L, 1_200L),
                WordByWordWord("thing", true, 1_200L, 1_400L),
                WordByWordWord("new", false, 1_400L, 1_700L)
            ),
            lineTimestamp = 1_000L,
            lineEndtime = 1_700L
        )

        assertEquals("Something new", RhythmLyricsParser.toPlainText(listOf(line)))
    }

    @Test
    fun lrcCompatibilityOutput_preservesRomanizationAtTheSameTimestamp() {
        val lines = listOf(
            WordByWordLyricLine(
                words = listOf(
                    WordByWordWord("君", false, 1_000L, 1_200L),
                    WordByWordWord("が", true, 1_200L, 1_400L),
                    WordByWordWord("好き", true, 1_400L, 1_800L)
                ),
                lineTimestamp = 1_000L,
                lineEndtime = 1_800L,
                romanization = "kimi ga suki"
            )
        )

        assertEquals(
            "[00:01.00]君が好き\n[00:01.00][kimi ga suki]",
            RhythmLyricsParser.toLRCFormat(lines)
        )
    }

    @Test
    fun lrcCompatibilityOutput_isReadBackWithRomanization() {
        val parsed = LyricsParser.parseLyrics(
            "[00:01.00]君が好き\n[00:01.00][kimi ga suki]"
        )

        assertEquals("君が好き", parsed.single().text)
        assertEquals("kimi ga suki", parsed.single().romanization)
    }

    @Test
    fun timedRomanizationTrack_staysAttachedToItsJapaneseLine() {
        val parsed = LyricsParser.parseLyrics(
            "[00:00.93]どんな時だって\n" +
                "[00:06.14]運命忘れて\n" +
                "[00:00.93][do n na to ki da tte]\n" +
                "[00:06.14][u n me i wa su re te]"
        )

        assertEquals(2, parsed.size)
        assertEquals("どんな時だって", parsed[0].text)
        assertEquals("do n na to ki da tte", parsed[0].romanization)
        assertEquals("運命忘れて", parsed[1].text)
        assertEquals("u n me i wa su re te", parsed[1].romanization)
    }

    @Test
    fun duplicateSelfClosedWordTags_preserveAllWordsAndReadableSpacing() {
        val lrc = """
            [ti:expectations]
            [ar:Olivia Rodrigo, Chappell Roan]
            [by:Mornye via Paxsenix API (source: Apple Music)]
            [bg:<02:04.360>he <02:04.588>will <02:04.813>be <02:05.053>evolved<02:06.835>]

            [00:30.12]<00:30.12>i<00:30.12><00:30.55>met<00:30.55><00:31.00>him<00:31.00><00:31.48>at<00:31.48><00:31.90>a<00:31.90><00:32.16>par<00:32.16><00:32.63>ty<00:32.63>
            [01:20.16]<01:20.16>gave<01:20.16><01:20.81>my<01:20.81><01:21.10>heart<01:21.10><01:21.72>with<01:21.72><01:21.100>zero<01:21.100><01:22.37>stipu<01:22.37><01:22.90>lations<01:22.90>
            [03:33.74]<03:33.74>these<03:33.74><03:34.13>days<03:34.13><03:34.56>i've<03:34.56><03:35.03>got<03:35.03><03:35.47>ex<03:35.47><03:35.91>pec<03:35.91><03:36.37>ta<03:36.37><03:36.83>tion<03:36.83><03:37.61>s<03:37.61>
        """.trimIndent()

        for (trim in listOf(false, true)) {
            for (autoWordSync in listOf(false, true)) {
                val semantic = LrcUtils.parseLyrics(
                    lyrics = lrc,
                    audioMimeType = null,
                    parserOptions = LrcUtils.LrcParserOptions(
                        trim = trim,
                        multiLine = true,
                        errorText = null,
                        autoWordSync = autoWordSync
                    ),
                    format = LrcUtils.LyricFormat.LRC
                ) as SemanticLyrics.SyncedLyrics

                assertEquals(4, semantic.text.size)
                assertEquals("i met him at a par ty", semantic.text[0].text)
                assertEquals(7, semantic.text[0].words?.size)
                assertEquals("gave my heart with zero stipu lations", semantic.text[1].text)
                assertEquals(7, semantic.text[1].words?.size)
                assertEquals("he will be evolved", semantic.text[2].text)
                assertEquals("these days i've got ex pec ta tion s", semantic.text[3].text)
                assertEquals(9, semantic.text[3].words?.size)
            }
        }

        val enhanced = LyricsParser.parseEnhancedLRC(lrc)
        assertEquals(4, enhanced.size)
        assertEquals(listOf("i", "met", "him", "at", "a", "par", "ty"), enhanced[0].words.map { it.text })
        assertEquals(listOf("gave", "my", "heart", "with", "zero", "stipu", "lations"), enhanced[1].words.map { it.text })
        assertEquals(listOf("these", "days", "i've", "got", "ex", "pec", "ta", "tion", "s"), enhanced[3].words.map { it.text })
    }

    @Test
    fun duplicateSelfClosedWordTags_keepHyphensAndCjkContiguous() {
        val lrc = """
            [00:09.92]<00:09.92>We're<00:09.92><00:10.43>c-<00:10.43><00:10.68>coming<00:10.68><00:11.25>out<00:11.25>
            [00:15.00]<00:15.00>私<00:15.00><00:15.50>は<00:15.50><00:16.00>行く<00:16.00>
        """.trimIndent()

        val parsed = LyricsParser.parseEnhancedLRC(lrc)
        assertEquals(2, parsed.size)
        assertEquals("We're c-coming out", parsed[0].words.joinToString("") { w ->
            if (w.isPart) w.text else " ${w.text}"
        }.trim())
        assertEquals("私は行く", parsed[1].words.joinToString("") { w ->
            if (w.isPart) w.text else " ${w.text}"
        }.trim())
    }

    @Test
    fun standardEnhancedLrc_keepsOriginalSyllableJoining() {
        val lrc = "[00:30.115]v1: <00:30.115>i <00:30.552>met <00:31.004>him <00:31.484>at <00:31.904>a <00:32.158>par<00:32.634>ty<00:33.376>"
        val parsed = LyricsParser.parseEnhancedLRC(lrc)
        assertEquals(1, parsed.size)
        val joined = parsed[0].words.joinToString("") { w ->
            if (w.isPart) w.text else " ${w.text}"
        }.trim()
        assertEquals("i met him at a party", joined)
        assertEquals(7, parsed[0].words.size)
    }

    @Test
    fun duplicateSelfClosedWordTags_withMixedSpacesStillRetainEveryWord() {
        val lrc = "[00:10.00]<00:10.00>hello <00:10.00><00:10.50>world<00:10.50><00:11.00>now<00:11.00>"
        val semantic = parseLrc(lrc, trimEnabled = true, multiLineEnabled = true) as SemanticLyrics.SyncedLyrics
        assertEquals(1, semantic.text.size)
        assertEquals(3, semantic.text[0].words?.size)
        assertEquals(
            listOf("hello", "world", "now"),
            semantic.text[0].words!!.map { semantic.text[0].text.substring(it.charRange).trim() }
        )
    }
}
