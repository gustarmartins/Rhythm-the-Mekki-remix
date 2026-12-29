package chromahub.rhythm.app.util

import chromahub.rhythm.app.network.RhythmLyricsLine
import chromahub.rhythm.app.shared.data.model.LyricsData
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Rejects "synced" provider/cache payloads whose timestamps cannot drive playback,
 * and rescales lyrics fetched from normal-speed catalog tracks to match tempo-edited
 * (e.g. Nightcore / sped-up / slowed) local audio durations.
 */
object LyricsTimingPolicy {
    private val gson = Gson()
    private val tempoEditRegex = Regex(
        "(?i)(?:\\b(?:nightcore|nightstep|daycore|zcore|bakaricore|s3rl|nc)\\b|spe(?:e)?d\\s*up|slowed)"
    )
    private val lrcLengthHeaderRegex = Regex(
        "(?i)\\[length\\s*:\\s*(\\d+)\\s*[:.]\\s*(\\d+(?:[.:]\\d+)?)\\s*]"
    )
    private val lrcSpeedHeaderRegex = Regex(
        "(?i)\\[\\s*(?:x-speed-factor|x-nightcore-speed|x-tempo-ratio)\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*x?\\s*]"
    )
    private val lrcLineTimestampRegex = Regex(
        "\\[(\\d+)[.:](\\d+)([.:]\\d+)?(?:-(\\d+)[.:](\\d+)([.:]\\d+)?)?]"
    )
    private val lrcWordTimestampRegex = Regex(
        "<(\\d+)[.:](\\d+)([.:]\\d+)?>"
    )

    fun hasUsableTimeline(timestamps: List<Long>): Boolean {
        if (timestamps.isEmpty()) return false
        if (timestamps.size == 1) return timestamps.single() >= 0L

        val normalized = timestamps.map { it.coerceAtLeast(0L) }
        return normalized.distinct().size > 1 && normalized.maxOrNull()!! > 0L
    }

    fun isTempoEditedTrack(title: String?, album: String?, pathOrUri: String? = null): Boolean {
        return listOfNotNull(title, album, pathOrUri).any { tempoEditRegex.containsMatchIn(it) }
    }

    fun extractLrcLengthHeaderMs(lrc: String?): Long? {
        if (lrc.isNullOrBlank()) return null
        val match = lrcLengthHeaderRegex.find(lrc) ?: return null
        val minutes = match.groupValues[1].toLongOrNull() ?: return null
        val seconds = match.groupValues[2].replace(':', '.').toDoubleOrNull() ?: return null
        return (minutes * 60_000L + (seconds * 1000.0).roundToLong()).takeIf { it > 0L }
    }

    /**
     * Reads an explicit tempo ratio header (e.g. `[x-speed-factor:1.25]` = audio is 25% faster
     * than the timeline in this file). Returns null for absent or implausible values.
     */
    fun extractLrcSpeedFactorHeader(lrc: String?): Double? {
        if (lrc.isNullOrBlank()) return null
        val factor = lrcSpeedHeaderRegex.find(lrc)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        return factor.takeIf { it.isFinite() && it in MIN_EXPLICIT_RATIO..MAX_EXPLICIT_RATIO }
    }

    /** Percentage speed-up/slow-down helper: ratio 1.25 -> +25.0. */
    fun ratioToPercent(ratio: Double): Double = (ratio - 1.0) * 100.0

    private const val MIN_EXPLICIT_RATIO = 0.5
    private const val MAX_EXPLICIT_RATIO = 2.5

    private data class TimelineStats(
        val maxTimelineMs: Long,
        val trailingEmptyMarkerMs: Long?
    )

    private fun parseTimePartsMs(minStr: String, secStr: String, fracStr: String): Long {
        val minutes = minStr.toLongOrNull() ?: 0L
        val seconds = (secStr + fracStr.replace(':', '.')).toDoubleOrNull() ?: 0.0
        return minutes * 60_000L + (seconds * 1000.0).roundToLong()
    }

    private fun formatTimeMs(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val minutes = clamped / 60_000L
        val remMs = clamped % 60_000L
        val wholeSeconds = remMs / 1000L
        val centiseconds = ((remMs % 1000L) + 5L) / 10L
        val adjustedMinutes: Long
        val adjustedSeconds: Long
        val adjustedCentis: Long
        if (centiseconds >= 100L) {
            val totalSec = wholeSeconds + 1L
            adjustedMinutes = minutes + (totalSec / 60L)
            adjustedSeconds = totalSec % 60L
            adjustedCentis = 0L
        } else {
            adjustedMinutes = minutes
            adjustedSeconds = wholeSeconds
            adjustedCentis = centiseconds
        }
        return String.format(Locale.US, "%02d:%02d.%02d", adjustedMinutes, adjustedSeconds, adjustedCentis)
    }

    private fun inspectTimeline(lyrics: LyricsData): TimelineStats? {
        var maxMs = 0L
        var trailingMarkerMs: Long? = null

        val synced = lyrics.syncedLyrics
        if (!synced.isNullOrBlank()) {
            var lastLineTimeMs: Long? = null
            var lastLineWasEmpty = false
            for (rawLine in synced.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue
                val matches = lrcLineTimestampRegex.findAll(trimmed).toList()
                if (matches.isEmpty()) continue
                var lineMaxMs = 0L
                for (m in matches) {
                    val startMs = parseTimePartsMs(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                    val endMs = if (m.groupValues[4].isNotEmpty()) {
                        parseTimePartsMs(m.groupValues[4], m.groupValues[5], m.groupValues[6])
                    } else 0L
                    lineMaxMs = maxOf(lineMaxMs, startMs, endMs)
                }
                for (wm in lrcWordTimestampRegex.findAll(trimmed)) {
                    val wordMs = parseTimePartsMs(wm.groupValues[1], wm.groupValues[2], wm.groupValues[3])
                    lineMaxMs = maxOf(lineMaxMs, wordMs)
                }
                maxMs = maxOf(maxMs, lineMaxMs)
                val textAfterTags = trimmed
                    .replace(lrcLineTimestampRegex, "")
                    .replace(lrcWordTimestampRegex, "")
                    .trim()
                lastLineTimeMs = lineMaxMs
                lastLineWasEmpty = textAfterTags.isEmpty()
            }
            if (lastLineWasEmpty && lastLineTimeMs != null && lastLineTimeMs > 0L) {
                trailingMarkerMs = lastLineTimeMs
            }
        }

        val wordJson = lyrics.wordByWordLyrics
        if (!wordJson.isNullOrBlank()) {
            val parsedWords = RhythmLyricsParser.parseWordByWordLyrics(wordJson)
            for (line in parsedWords) {
                maxMs = maxOf(maxMs, line.lineTimestamp, line.lineEndtime)
                for (w in line.words) {
                    maxMs = maxOf(maxMs, w.timestamp, w.endtime)
                }
            }
        }

        return if (maxMs > 0L) TimelineStats(maxMs, trailingMarkerMs) else null
    }

    fun resolveSourceDurationMs(
        lyrics: LyricsData,
        catalogDurationsMs: List<Long> = emptyList()
    ): Long? {
        val stats = inspectTimeline(lyrics) ?: return lyrics.sourceDurationMs
        val maxTimelineMs = stats.maxTimelineMs

        lyrics.sourceDurationMs?.takeIf { it >= maxTimelineMs }?.let { return it }
        extractLrcLengthHeaderMs(lyrics.syncedLyrics)?.takeIf { it >= maxTimelineMs }?.let { return it }

        val validCatalog = catalogDurationsMs
            .filter { it >= maxTimelineMs && maxTimelineMs.toDouble() / it.toDouble() >= 0.65 }
            .sorted()
        if (validCatalog.isNotEmpty()) {
            return validCatalog.first()
        }

        return stats.trailingEmptyMarkerMs?.let { it + 2_000L } ?: (maxTimelineMs + 3_500L)
    }

    fun scaleLrcTimestamps(lrcContent: String, scale: Double): String {
        if (lrcContent.isBlank() || !scale.isFinite() || scale <= 0.0) return lrcContent
        return mapLrcTimestamps(lrcContent) { (it * scale).roundToLong() }
    }

    /**
     * Moves lyrics timed to the stereo release to where this track's audio starts. [shiftMs] is the
     * total for the track, so lyrics already moved for it, or for another edition, end up right.
     */
    fun shiftToAudioStart(lyrics: LyricsData, shiftMs: Long): LyricsData {
        val delta = shiftMs - (lyrics.audioStartShiftMs ?: 0L)
        if (delta == 0L || !lyrics.hasSyncedLyrics()) return lyrics
        return lyrics.copy(
            syncedLyrics = lyrics.syncedLyrics?.let { lrc -> mapLrcTimestamps(lrc) { it + delta } },
            wordByWordLyrics = lyrics.wordByWordLyrics?.let { json -> mapWordByWordTimes(json) { it + delta } },
            audioStartShiftMs = shiftMs
        )
    }

    private fun mapLrcTimestamps(lrcContent: String, map: (Long) -> Long): String {
        val withScaledLines = lrcLineTimestampRegex.replace(lrcContent) { m ->
            val startMs = map(parseTimePartsMs(m.groupValues[1], m.groupValues[2], m.groupValues[3]))
            val startFormatted = formatTimeMs(startMs)
            if (m.groupValues[4].isNotEmpty()) {
                val endMs = map(parseTimePartsMs(m.groupValues[4], m.groupValues[5], m.groupValues[6]))
                "[$startFormatted-${formatTimeMs(endMs)}]"
            } else {
                "[$startFormatted]"
            }
        }
        return lrcWordTimestampRegex.replace(withScaledLines) { wm ->
            val wordMs = map(parseTimePartsMs(wm.groupValues[1], wm.groupValues[2], wm.groupValues[3]))
            "<${formatTimeMs(wordMs)}>"
        }
    }

    fun scaleWordByWordJson(wordByWordJson: String, scale: Double): String {
        if (wordByWordJson.isBlank() || !scale.isFinite() || scale <= 0.0) return wordByWordJson
        return mapWordByWordTimes(wordByWordJson) { (it * scale).roundToLong() }
    }

    private fun mapWordByWordTimes(wordByWordJson: String, map: (Long) -> Long): String {
        return try {
            val listType = object : TypeToken<List<RhythmLyricsLine>>() {}.type
            val lines: List<RhythmLyricsLine> = gson.fromJson(wordByWordJson, listType) ?: return wordByWordJson
            val scaled = lines.map { line ->
                val scaledStart = line.timestamp?.let { map(it).coerceAtLeast(0L) }
                val scaledEnd = line.endtime?.let { rawEnd ->
                    if (rawEnd > 86_400_000L) rawEnd else map(rawEnd).coerceAtLeast(scaledStart ?: 0L)
                }
                val scaledWords = line.text?.map { word ->
                    val wStart = map(word.timestamp).coerceAtLeast(0L)
                    val wEnd = maxOf(wStart, map(word.endtime))
                    word.copy(timestamp = wStart, endtime = wEnd)
                }
                line.copy(
                    timestamp = scaledStart,
                    endtime = scaledEnd,
                    text = scaledWords
                )
            }
            gson.toJson(scaled)
        } catch (_: Exception) {
            wordByWordJson
        }
    }

    fun adjustToTrackDuration(
        lyrics: LyricsData,
        targetDurationMs: Long?,
        isTempoEdited: Boolean = false,
        catalogDurationsMs: List<Long> = emptyList()
    ): LyricsData {
        if (!lyrics.hasSyncedLyrics()) return lyrics

        // An explicit tempo ratio (header or provider-supplied) is authoritative: the audio plays
        // `ratio` times faster than the lyric timeline, so every timestamp is divided by it. No
        // duration guess is needed, and it is applied exactly once.
        val explicitRatio = lyrics.sourceTempoRatio?.takeIf {
            it.isFinite() && it in MIN_EXPLICIT_RATIO..MAX_EXPLICIT_RATIO
        }
        if (explicitRatio != null) {
            if (abs(explicitRatio - 1.0) < 0.001) return lyrics.copy(sourceTempoRatio = null)
            val scale = 1.0 / explicitRatio
            return lyrics.copy(
                syncedLyrics = lyrics.syncedLyrics?.let { scaleLrcTimestamps(it, scale) },
                wordByWordLyrics = lyrics.wordByWordLyrics?.let { scaleWordByWordJson(it, scale) },
                sourceDurationMs = targetDurationMs?.takeIf { it > 0L }
                    ?: lyrics.sourceDurationMs?.let { (it * scale).roundToLong() },
                sourceTempoRatio = null
            )
        }

        if (targetDurationMs == null || targetDurationMs < 15_000L) {
            return lyrics
        }
        val stats = inspectTimeline(lyrics) ?: return lyrics
        val maxTimelineMs = stats.maxTimelineMs
        val sourceDurationMs = resolveSourceDurationMs(lyrics, catalogDurationsMs) ?: return lyrics

        val timelineOverflowsTrack = maxTimelineMs > targetDurationMs + 1_500L
        val tempoEditedMismatch = isTempoEdited && abs(targetDurationMs - sourceDurationMs) >= 4_000L
        if (!timelineOverflowsTrack && !tempoEditedMismatch) {
            return lyrics
        }

        val scale = targetDurationMs.toDouble() / sourceDurationMs.toDouble()
        if (!scale.isFinite() || scale !in 0.50..1.65 || abs(1.0 - scale) < 0.03) {
            return lyrics
        }

        val scaledSynced = lyrics.syncedLyrics?.let { scaleLrcTimestamps(it, scale) }
        val scaledWordByWord = lyrics.wordByWordLyrics?.let { scaleWordByWordJson(it, scale) }
        return lyrics.copy(
            syncedLyrics = scaledSynced,
            wordByWordLyrics = scaledWordByWord,
            sourceDurationMs = targetDurationMs
        )
    }
}

fun LyricsData.hasUsableSyncedTimeline(): Boolean {
    val parsed = syncedLyrics?.let(LyricsParser::parseLyrics).orEmpty()
        .filter { line -> line.text.any(Character::isLetterOrDigit) }
    return LyricsTimingPolicy.hasUsableTimeline(parsed.map { it.timestamp })
}
