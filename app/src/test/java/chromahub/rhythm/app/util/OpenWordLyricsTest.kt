package chromahub.rhythm.app.util

import org.junit.Assert.*
import org.junit.Test

class OpenWordLyricsTest {
    /** Several words sharing one timestamp leave more than one word open. This used to throw. */
    @Test fun wordsSharingATimestampDoNotLoseTheWholeFile() {
        val lrc = """
            [01:50.90]v1:<01:50.90>one <01:51.00><01:51.06>two <01:51.14><01:51.14>three <01:51.22><01:51.22>four <01:51.22>five <01:51.22>
            [01:51.22]v1:<01:51.22>six <01:51.22>seven <01:51.22>eight <01:51.28><01:51.28>nine <01:51.34><01:51.34>ten, <01:51.34><01:51.44>eleven <01:51.92>
            [01:54.76]v1:<01:54.76>twelve, <01:55.44><01:55.74>thirteen <01:56.48>
        """.trimIndent()
        val lines = LyricsParser.parseLyrics(lrc)
        assertEquals(3, lines.size)
        assertEquals("one two three four five", lines[0].text)
        val words = LyricsParser.parseEnhancedLRC(lrc).flatMap { it.words }
        assertTrue(words.all { it.endtime >= it.timestamp })
    }
}
