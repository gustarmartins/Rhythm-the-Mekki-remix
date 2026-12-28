/* SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later */

package chromahub.rhythm.app.util

import java.text.Normalizer
import kotlin.math.ceil

/**
 * Lays out a whole song for one Bluetooth display, so every lyric is shown.
 *
 * A line is sent whole when it fits, or when the display has time to scroll all of it.
 * Otherwise it is split at words, timed by the singer when word timings exist. Fast pieces are
 * queued or joined, never dropped.
 *
 * The display behavior below was measured on a Citroën C3 (AVRCP 1.3) in December 2026.
 */
class BluetoothLyricsAutoPlan private constructor(val cues: List<Cue>) {
    /** [atMs] is a song position. [text] is empty where the lyrics have a deliberate gap. */
    data class Cue(val atMs: Long, val text: String, val lineIndex: Int)

    fun cueAt(positionMs: Long): Cue? = cues.getOrNull(indexAt(positionMs))

    /** The next lyric to be sung, skipping gaps. Null after the last one. */
    fun nextTextAfter(positionMs: Long): String? {
        for (index in indexAt(positionMs) + 1 until cues.size) {
            if (cues[index].text.isNotEmpty()) return cues[index].text
        }
        return null
    }

    /** Song time until the next change, or null after the last one. */
    fun untilNextMs(positionMs: Long): Long? =
        cues.getOrNull(indexAt(positionMs) + 1)?.let { it.atMs - positionMs }

    private fun indexAt(positionMs: Long): Int {
        var low = 0
        var high = cues.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (cues[middle].atMs <= positionMs) low = middle + 1 else high = middle
        }
        return low - 1
    }

    companion object {
        /** Consecutive titles this far apart were all drawn; the car needs about 200 ms each. */
        const val MIN_GAP_MS = 300L
        /**
         * Manual mode polls every 350 ms, so its lines arrive this late on average. Auto sends them
         * on time and adds the same delay, which keeps a saved Line timing value correct in both.
         */
        const val MANUAL_TIMING_MS = 175
        const val DEFAULT_PANEL_DIGITS = 23
        const val MIN_PANEL_DIGITS = 10
        const val MAX_PANEL_DIGITS = 60

        /** Letters mark the tens, so the last visible mark can be read without counting. */
        const val RULER = "123456789A123456789B123456789C123456789D123456789E123456789"

        private const val MAX_TITLE_CHARS = 60
        private const val SCROLL_START_MS = 2_400L
        private const val SCROLL_UNITS_PER_SECOND = 2_100L
        private const val SCROLL_READ_MS = 300L
        private const val COMFORTABLE_MS = 700L
        private const val MAX_EARLY_MS = 250L
        private const val LAST_LINE_MS = 3_000L
        private const val SLOW_SINGING_CHARS_PER_SECOND = 8L
        private const val MAX_COVER_MS = 10_000L
        private const val JOINER = " / "
        private val whitespace = Regex("\\s+")
        private val marks = Regex("\\p{Mn}+")

        fun coercePanelDigits(value: Int): Int = value.coerceIn(MIN_PANEL_DIGITS, MAX_PANEL_DIGITS)

        /** The ruler mark a reader sees last, for example 23 is "B3". */
        fun rulerMark(digits: Int): String = when {
            digits < 10 -> digits.toString()
            digits % 10 == 0 -> ('A' + digits / 10 - 1).toString()
            else -> "${'A' + digits / 10 - 1}${digits % 10}"
        }

        /**
         * Text for the album row. Null leaves it alone: without a real album name to restore
         * later, a lyric there could end up saved as the album.
         */
        fun albumRow(album: String, nextLine: String?): String? =
            if (album.isBlank()) null else nextLine ?: album

        fun build(
            timestamps: LongArray,
            texts: List<String>,
            wordStarts: List<LongArray?> = emptyList(),
            panelDigits: Int = DEFAULT_PANEL_DIGITS,
            scrolls: Boolean = true,
            speed: Float = 1f,
            originals: List<String> = texts
        ): BluetoothLyricsAutoPlan {
            // The display and the reader work in real time, so plan there and convert back.
            if (speed > 0f && speed != 1f) {
                fun LongArray.toRealTime() = LongArray(size) { (this[it] / speed).toLong() }
                val real = build(timestamps.toRealTime(), texts, wordStarts.map { it?.toRealTime() },
                    panelDigits, scrolls, originals = originals)
                return BluetoothLyricsAutoPlan(
                    real.cues.map { it.copy(atMs = ceil(it.atMs * speed.toDouble()).toLong()) })
            }
            val capacity = coercePanelDigits(panelDigits) * width('0')
            val ideal = mutableListOf<Cue>()
            val lines = displayLines(timestamps, texts, originals)
            lines.forEachIndexed { position, line ->
                val index = line.lineIndex
                val start = line.atMs
                val duration = ((lines.getOrNull(position + 1)?.atMs ?: (start + LAST_LINE_MS)) - start)
                    .coerceAtLeast(1L)
                val text = line.text
                if (text.isEmpty()) {
                    ideal += Cue(start, "", index)
                    return@forEachIndexed
                }
                ideal += pieces(text, start, duration, wordStarts.getOrNull(index), capacity, scrolls)
                    .map { (at, piece) -> Cue(at, piece, index) }
            }
            return BluetoothLyricsAutoPlan(space(joinFast(ideal, capacity)))
        }

        /**
         * Romaji or a translation often covers several original lines with one. Keep it up for the
         * lines it covers, instead of clearing or repeating it. A real gap still clears.
         */
        private fun displayLines(timestamps: LongArray, texts: List<String>, originals: List<String>): List<Cue> {
            val lines = mutableListOf<Cue>()
            for (index in 0 until minOf(timestamps.size, texts.size)) {
                val text = texts[index].trim().replace(whitespace, " ")
                val last = lines.lastOrNull()
                if (last != null && last.text.isNotEmpty() && timestamps[index] - last.atMs <= MAX_COVER_MS) {
                    val original = originals.getOrNull(index).orEmpty().trim()
                    val covered = original.isNotEmpty() &&
                        original != originals.getOrNull(last.lineIndex).orEmpty().trim()
                    if (covered && (text.isEmpty() || text == last.text)) continue
                }
                lines += Cue(timestamps[index], text, index)
            }
            return lines
        }

        private fun pieces(
            text: String,
            start: Long,
            duration: Long,
            wordStarts: LongArray?,
            capacity: Int,
            scrolls: Boolean
        ): List<Pair<Long, String>> {
            val overflow = width(text) - capacity
            if (overflow <= 0 && text.length <= MAX_TITLE_CHARS) return listOf(start to text)
            val scrollMs = SCROLL_START_MS + overflow * 1_000L / SCROLL_UNITS_PER_SECOND + SCROLL_READ_MS
            if (scrolls && text.length <= MAX_TITLE_CHARS && duration >= scrollMs) return listOf(start to text)

            val words = text.split(' ')
            val timed = wordStarts?.takeIf { it.size == words.size }
            // Without word timings, assume the words end before a long instrumental gap.
            val sung = minOf(duration, text.length * 1_000L / SLOW_SINGING_CHARS_PER_SECOND)
            val total = width(text).coerceAtLeast(1)
            var before = 0
            var word = 0
            return split(words, capacity).map { piece ->
                val at = timed?.get(word)?.coerceIn(start, start + duration - 1)
                    ?: (start + sung * before / total)
                val joined = piece.joinToString(" ")
                before += width(joined) + width(' ')
                word += piece.size
                at to joined
            }.flatMap { (at, piece) -> hardSplit(piece, capacity).map { at to it } }
        }

        /** Fewest pieces first, then the most even ones, so a lone word is not left behind. */
        private fun split(words: List<String>, capacity: Int): List<List<String>> {
            val cost = LongArray(words.size + 1) { Long.MAX_VALUE }
            val from = IntArray(words.size + 1)
            cost[0] = 0
            for (end in 1..words.size) {
                var used = 0
                for (first in end - 1 downTo 0) {
                    used += width(words[first]) + if (first == end - 1) 0 else width(' ')
                    if (used > capacity && first != end - 1) break
                    val free = (capacity - used).coerceAtLeast(0).toLong()
                    val candidate = cost[first] + PIECE_COST + free * free
                    if (candidate < cost[end]) {
                        cost[end] = candidate
                        from[end] = first
                    }
                }
            }
            val result = ArrayDeque<List<String>>()
            var end = words.size
            while (end > 0) {
                result.addFirst(words.subList(from[end], end))
                end = from[end]
            }
            return result
        }

        private const val PIECE_COST = 1_000_000_000_000L

        private fun hardSplit(piece: String, capacity: Int): List<String> {
            if (width(piece) <= capacity) return listOf(piece)
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var used = 0
            var index = 0
            while (index < piece.length) {
                val next = index + Character.charCount(piece.codePointAt(index))
                val symbol = piece.substring(index, next)
                if (used + width(symbol) > capacity && current.isNotEmpty()) {
                    result += current.toString()
                    current.clear()
                    used = 0
                }
                current.append(symbol)
                used += width(symbol)
                index = next
            }
            if (current.isNotEmpty()) result += current.toString()
            return result
        }

        /** Two pieces that would only flash by are shown together when both fit. */
        private fun joinFast(cues: List<Cue>, capacity: Int): List<Cue> {
            val result = mutableListOf<Cue>()
            cues.forEach { cue ->
                val last = result.lastOrNull()
                if (last != null && last.text.isNotEmpty() && cue.text.isNotEmpty() &&
                    cue.atMs - last.atMs < COMFORTABLE_MS
                ) {
                    val joined = last.text + (if (last.lineIndex == cue.lineIndex) " " else JOINER) + cue.text
                    if (width(joined) <= capacity && joined.length <= MAX_TITLE_CHARS) {
                        result[result.lastIndex] = last.copy(text = joined)
                        return@forEach
                    }
                }
                result += cue
            }
            return result
        }

        private fun space(cues: List<Cue>): List<Cue> {
            val at = LongArray(cues.size) { cues[it].atMs }
            // Give a short piece a little more time when the one before it can spare it.
            for (i in at.size - 2 downTo 1) {
                val earlier = maxOf(at[i + 1] - COMFORTABLE_MS, at[i] - MAX_EARLY_MS,
                    at[i - 1] + COMFORTABLE_MS)
                if (earlier < at[i]) at[i] = earlier
            }
            for (i in 1 until at.size) at[i] = maxOf(at[i], at[i - 1] + MIN_GAP_MS)
            return cues.mapIndexed { i, cue -> cue.copy(atMs = at[i]) }
        }

        /** Relative width in thousandths of the font size. Car fonts differ, but proportions hold. */
        internal fun width(text: String): Int {
            val plain = if (text.all { it.code < 128 }) text
                else Normalizer.normalize(text, Normalizer.Form.NFD).replace(marks, "")
            var total = 0
            plain.codePoints().forEach { total += width(it) }
            return total
        }

        private fun width(symbol: Char): Int = width(symbol.code)

        private fun width(codePoint: Int): Int = when {
            codePoint in 32..126 -> ASCII_WIDTHS[codePoint - 32]
            codePoint in 0x2018..0x201B -> 200
            codePoint >= 0x1100 && !Character.isWhitespace(codePoint) && codePoint !in 0x2000..0x206F -> 1_000
            else -> 600
        }

        private val ASCII_WIDTHS = intArrayOf(
            248, 258, 320, 616, 562, 732, 622, 175, 342, 348, 431, 567, 197, 276, 264, 413,
            562, 562, 562, 562, 562, 562, 562, 562, 562, 562, 242, 211, 508, 549, 523, 473,
            898, 652, 623, 651, 656, 568, 553, 681, 713, 272, 552, 627, 539, 873, 713, 688,
            631, 688, 616, 594, 597, 648, 637, 887, 627, 601, 599, 265, 411, 265, 418, 451,
            309, 544, 562, 523, 564, 530, 348, 562, 551, 243, 239, 507, 243, 877, 552, 570,
            562, 568, 339, 516, 327, 551, 484, 751, 496, 473, 496, 338, 244, 338, 680
        )
    }
}

/** Finds when each displayed word is sung, even if the timed copy spaces its words differently. */
object BluetoothLyricsWordTiming {
    data class TimedWord(val text: String, val startMs: Long)
    data class TimedLine(val startMs: Long, val words: List<TimedWord>)

    private const val SAME_LINE_MS = 150L
    private val whitespace = Regex("\\s+")

    /** [syncedLyrics] may be Enhanced LRC; otherwise [wordByWordJson] supplies the timings. */
    fun read(syncedLyrics: String?, wordByWordJson: String?): List<TimedLine> = when {
        !syncedLyrics.isNullOrBlank() && LyricsParser.hasWordTimestamps(syncedLyrics) ->
            LyricsParser.parseEnhancedLRC(syncedLyrics).map { line ->
                TimedLine(line.lineTimestamp, line.words.map { TimedWord(it.text, it.timestamp) })
            }
        !wordByWordJson.isNullOrBlank() ->
            RhythmLyricsParser.parseWordByWordLyrics(wordByWordJson).filterNot { it.background }.map { line ->
                TimedLine(line.lineTimestamp, line.words.map { TimedWord(it.text, it.timestamp) })
            }
        else -> emptyList()
    }

    fun align(timestamps: LongArray, texts: List<String>, timed: List<TimedLine>): List<LongArray?> {
        if (timed.isEmpty()) return emptyList()
        return texts.mapIndexed { index, text ->
            val start = timestamps.getOrNull(index) ?: return@mapIndexed null
            timed.filter { kotlin.math.abs(it.startMs - start) <= SAME_LINE_MS }
                .firstNotNullOfOrNull { wordStarts(text, it.words) }
        }
    }

    private fun wordStarts(text: String, words: List<TimedWord>): LongArray? {
        val shown = text.trim().split(whitespace).filter { it.isNotEmpty() }
        val sung = words.map { it.copy(text = it.text.replace(whitespace, "")) }.filter { it.text.isNotEmpty() }
        if (shown.isEmpty() || shown.joinToString("") != sung.joinToString("") { it.text }) return null
        val starts = LongArray(shown.size)
        var position = 0
        var word = 0
        var wordEnd = sung[0].text.length
        shown.forEachIndexed { index, value ->
            while (position >= wordEnd) wordEnd += sung[++word].text.length
            starts[index] = sung[word].startMs
            position += value.length
        }
        return starts.takeIf { all -> (1 until all.size).all { all[it] >= all[it - 1] } }
    }
}
