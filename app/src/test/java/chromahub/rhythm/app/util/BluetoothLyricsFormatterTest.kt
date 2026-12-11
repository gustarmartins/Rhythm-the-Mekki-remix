package chromahub.rhythm.app.util

import chromahub.rhythm.app.shared.data.model.BluetoothLyricsTextMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothLyricsFormatterTest {

    @Test
    fun playbackReadsOnlyTheActiveRowEvenWhenTranslationFallsBackToRomanization() {
        val reads = mutableListOf<Int>()
        fun rows(text: String) = object : AbstractList<String>() {
            override val size = 300
            override fun get(index: Int): String {
                reads.add(index)
                return text
            }
        }
        val line = BluetoothLyricsFormatter.resolveLine(
            positionMs = 217_400L,
            timestamps = LongArray(300) { it * 1000L },
            texts = rows("空"),
            mode = BluetoothLyricsTextMode.TRANSLATION,
            translations = rows(""),
            romanizations = rows("Sora")
        )
        assertEquals("Sora", line?.text)
        assertEquals(listOf(217, 217, 217), reads)
    }

    @Test
    fun selectingTheTimedRowMatchesWholeSongSelectionAcrossSeeksAndChunkBoundaries() {
        val times = longArrayOf(100L, 100L, 1500L, 4500L, 4700L, 9000L)
        val original = listOf("first", "空", "風吹く", "", "A   long\tline   split over multiple pieces")
        val translations = listOf("", "Sky", "")
        val romanizations = listOf("", "", "Kaze fuku")
        val tuning = BluetoothLyricsFormatter.Tuning(maxChunkChars = 16, scrollCharsPerSecond = 0)
        val positions = listOf(-1L, 99L, 100L, 1499L, 1500L, 4499L, 4500L, 4700L,
            6200L, 8200L, 8999L, 9000L, 1500L, 100L)
        for (mode in BluetoothLyricsTextMode.entries) {
            val selected = BluetoothLyricsFormatter.selectTexts(mode, original, translations, romanizations)
            for (position in positions) {
                assertEquals(
                    "mode=$mode position=$position",
                    BluetoothLyricsFormatter.resolveLine(position, times, selected, tuning),
                    BluetoothLyricsFormatter.resolveLine(
                        position, times, original, tuning, mode, translations, romanizations
                    )
                )
            }
        }
    }

    @Test
    fun carTextMode_selectsOneSupplementalLineAndFallsBackPerLine() {
        val original = listOf("光", "君を待つ")
        val translations = listOf("Light", "")
        val romanizations = listOf("Hikari", "Kimi wo matsu")

        assertEquals(
            original,
            BluetoothLyricsFormatter.selectTexts(
                BluetoothLyricsTextMode.ORIGINAL,
                original,
                translations,
                romanizations
            )
        )
        assertEquals(
            listOf("Light", "Kimi wo matsu"),
            BluetoothLyricsFormatter.selectTexts(
                BluetoothLyricsTextMode.TRANSLATION,
                original,
                translations,
                romanizations
            )
        )
        assertEquals(
            listOf("Hikari", "Kimi wo matsu"),
            BluetoothLyricsFormatter.selectTexts(
                BluetoothLyricsTextMode.ROMANIZATION,
                original,
                translations,
                romanizations
            )
        )
    }

    @Test
    fun translationMode_neverFallsBackToUnreadableCjk() {
        assertEquals(
            listOf("", "Already Latin"),
            BluetoothLyricsFormatter.selectTexts(
                BluetoothLyricsTextMode.TRANSLATION,
                original = listOf("光", "Already Latin"),
                translations = emptyList(),
                romanizations = emptyList()
            )
        )
    }

    @Test
    fun romanizationMode_neverFallsBackToCjkButAcceptsPlainRomaji() {
        assertEquals(
            listOf("", "Kimi wo matsu"),
            BluetoothLyricsFormatter.selectTexts(
                BluetoothLyricsTextMode.ROMANIZATION,
                original = listOf("光", "Kimi wo matsu"),
                translations = emptyList(),
                romanizations = emptyList()
            )
        )
    }

    @Test
    fun telephoneLengthLine_splitsInsideItsOwnTimestampWindow() {
        val text = "alpha beta gamma delta epsilon zeta eta theta"
        assertEquals(45, text.length)

        val chunks = BluetoothLyricsFormatter.chunksForLine(text, durationMs = 3700L)

        assertEquals(listOf("alpha beta gamma delta epsilon", "zeta eta theta"), chunks)

        val timestamps = longArrayOf(51_470L, 55_170L)
        val texts = listOf(text, "next phrase")
        val start = BluetoothLyricsFormatter.resolveLine(51_470L, timestamps, texts)
        val later = BluetoothLyricsFormatter.resolveLine(53_500L, timestamps, texts)

        assertEquals("alpha beta gamma delta epsilon", start?.text)
        assertEquals("zeta eta theta", later?.text)
        assertEquals(0, start?.sourceLineIndex)
        assertEquals(2, start?.chunkCount)
    }

    @Test
    fun monsterLengthOpeningLine_splitsBeforeSlowScrollWouldMissTheEnd() {
        val text = "alpha beta gamma delta epsilon zeta eta theta iota kappaa"
        assertEquals(57, text.length)

        val chunks = BluetoothLyricsFormatter.chunksForLine(text, durationMs = 3670L)

        assertEquals(2, chunks.size)
        assertTrue(chunks.all { it.length <= BluetoothLyricsFormatter.DEFAULT_MAX_CHUNK_CHARS })
        assertEquals(text, chunks.joinToString(" "))
    }

    @Test
    fun shortLine_doesNotGetGluedToTheFollowingLine() {
        val timestamps = longArrayOf(63_200L, 64_470L, 65_760L)
        val texts = listOf(
            "brief hook",
            "alpha beta gamma delta epsilon zeta eta theta",
            "next phrase"
        )

        val shortLine = BluetoothLyricsFormatter.resolveLine(63_500L, timestamps, texts)
        val nextLine = BluetoothLyricsFormatter.resolveLine(64_700L, timestamps, texts)

        assertEquals("brief hook", shortLine?.text)
        assertFalse(shortLine?.text.orEmpty().contains("alpha"))
        assertEquals(1, nextLine?.sourceLineIndex)
    }

    @Test
    fun longLine_staysWholeWhenDurationGivesEnoughScrollTime() {
        val text = "alpha beta gamma delta epsilon zeta eta theta"

        val chunks = BluetoothLyricsFormatter.chunksForLine(text, durationMs = 8000L)

        assertEquals(listOf(text), chunks)
    }

    @Test
    fun compressedVeryLongLine_keepsAllTextAcrossChunks() {
        val text = (1..24).joinToString(" ") { "aaaa" }

        val chunks = BluetoothLyricsFormatter.chunksForLine(text, durationMs = 3000L)

        assertTrue(chunks.size > 1)
        assertEquals(text, chunks.joinToString(" "))
    }

    @Test
    fun fastSingingPreset_splitsMrQStyleLineIntoCarSizedChunks() {
        val fastSinging = BluetoothLyricsFormatter.Tuning(
            maxChunkChars = 19,
            scrollCharsPerSecond = 0,
            minChunkHoldMs = 350
        )

        val chunks = BluetoothLyricsFormatter.chunksForLine(
            text = "Make your dreams come true",
            durationMs = 1600L,
            tuning = fastSinging
        )

        assertEquals(listOf("Make your dreams", "come true"), chunks)
        assertTrue(chunks.all { it.length <= 19 })
    }

    @Test
    fun fastSingingPreset_resolvesBothChunksBeforeNextLine() {
        val fastSinging = BluetoothLyricsFormatter.Tuning(
            maxChunkChars = 19,
            scrollCharsPerSecond = 0,
            minChunkHoldMs = 350
        )
        val timestamps = longArrayOf(10_000L, 11_600L)
        val texts = listOf("Make your dreams come true", "next line")

        assertEquals(
            "Make your dreams",
            BluetoothLyricsFormatter.resolveLine(10_100L, timestamps, texts, fastSinging)?.text
        )
        assertEquals(
            "come true",
            BluetoothLyricsFormatter.resolveLine(10_900L, timestamps, texts, fastSinging)?.text
        )
    }

    @Test
    fun fastSingingPreset_neverMergesPastCarWidthWhenWindowIsShort() {
        val fastSinging = BluetoothLyricsFormatter.Tuning(
            maxChunkChars = 19,
            scrollCharsPerSecond = 0,
            minChunkHoldMs = 350
        )

        val chunks = BluetoothLyricsFormatter.chunksForLine(
            text = "Make your dreams come true",
            durationMs = 600L,
            tuning = fastSinging
        )

        assertEquals(listOf("Make your dreams", "come true"), chunks)
        assertTrue(chunks.all { it.length <= 19 })
    }
}
