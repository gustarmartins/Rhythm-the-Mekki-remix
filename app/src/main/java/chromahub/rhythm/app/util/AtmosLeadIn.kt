/* SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later */

package chromahub.rhythm.app.util

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater

/**
 * Some Dolby Atmos releases start about a second later than the stereo release that online lyrics
 * are timed to. The extra time is digital silence, which is visible in the compressed audio: a
 * silent Dolby Digital Plus frame is mostly padding. Nothing is decoded, because a second surround
 * decoder can disturb playback.
 *
 * Measured on 46 Atmos files in December 2026: releases in step with stereo began within 0.42 s,
 * late ones after 0.77 s or more.
 */
object AtmosLeadIn {
    private const val TAG = "AtmosLeadIn"
    private const val SILENT_RATIO = 0.35
    private const val MIN_LATE_START_MS = 700L
    /** Usual silence before a stereo release, as seen from the first frame that carries sound. */
    private const val STEREO_START_MS = 100L
    private const val MAX_SCAN_MS = 4_000L
    private val mimes = setOf("audio/eac3", "audio/eac3-joc")
    private val known = ConcurrentHashMap<String, Long>()

    fun isSilentFrame(frame: ByteArray, size: Int = frame.size): Boolean {
        if (size <= 0) return false
        val deflater = Deflater(Deflater.BEST_SPEED)
        return try {
            deflater.setInput(frame, 0, size)
            deflater.finish()
            val limit = (size * SILENT_RATIO).toInt()
            deflater.deflate(ByteArray(limit + 1)) <= limit
        } finally {
            deflater.end()
        }
    }

    /** How far to move stereo-timed lyrics, or 0 when the start looks normal or never has sound. */
    fun shiftForSoundStart(soundStartMs: Long?): Long =
        if (soundStartMs == null || soundStartMs < MIN_LATE_START_MS) 0L else soundStartMs - STEREO_START_MS

    /** Reads a few seconds of a local file. Call it off the main thread. */
    fun shiftMs(context: Context, uri: Uri?): Long {
        if (uri == null || (uri.scheme != "content" && uri.scheme != "file")) return 0L
        known[uri.toString()]?.let { return it }
        val extractor = MediaExtractor()
        val shift = try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) in mimes
            }
            if (track == null) 0L else {
                extractor.selectTrack(track)
                shiftForSoundStart(findSoundStart(extractor))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the start of this track: ${e.message}")
            return 0L
        } finally {
            extractor.release()
        }
        if (shift > 0L) Log.i(TAG, "Late Atmos start: online lyrics move by $shift ms")
        known[uri.toString()] = shift
        return shift
    }

    private fun findSoundStart(extractor: MediaExtractor): Long? {
        val buffer = ByteBuffer.allocate(64 * 1024)
        val frame = ByteArray(buffer.capacity())
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            val at = extractor.sampleTime / 1_000L
            if (size <= 0 || at > MAX_SCAN_MS) return null
            buffer.position(0)
            buffer.get(frame, 0, size)
            if (!isSilentFrame(frame, size)) return at
            extractor.advance()
        }
    }
}
