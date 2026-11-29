// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.LruCache
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.sqrt

/** Reads only seekable local files. All I/O, codec work and envelope building run on the IO dispatcher. */
internal class TrackEdgeAnalyzer(private val context: Context) {
    private companion object {
        val LOCAL_PROVIDERS = setOf("media", "com.android.externalstorage.documents", "com.android.providers.media.documents")
    }
    private val cache = LruCache<String, DoubleArray>(64)
    suspend fun edge(uri: Uri?, end: Boolean): DoubleArray? {
        if (uri == null || !(uri.scheme == "file" || uri.scheme == "content" && uri.authority in LOCAL_PROVIDERS)) return null
        val coroutine = currentCoroutineContext()
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
                val stat = Os.fstat(asset.fileDescriptor)
                if (!OsConstants.S_ISREG(stat.st_mode) || asset.length <= 0) return null
                val key = "$uri/${stat.st_size}/${stat.st_mtime}/$end"
                cache.get(key)?.let { return it }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(asset.fileDescriptor, asset.startOffset, asset.length)
                    val index = (0 until extractor.trackCount).firstOrNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: return null
                    extractor.selectTrack(index)
                    val format = extractor.getTrackFormat(index)
                    // Keep immersive tracks on the playback decoder alone. A second 5.1 AAC
                    // decode during projection repeatedly terminated the analyzer on the FE.
                    if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) !in 1..2) return null
                    val duration = format.getLong(MediaFormat.KEY_DURATION)
                    if (duration < 300_000) return null
                    val width = minOf(12_000_000L, duration)
                    val start = if (end) duration-width else 0L
                    if (end) extractor.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
                    try {
                        codec.configure(format, null, null, 0)
                        codec.start()
                        val sums = DoubleArray(((width+99_999)/100_000).toInt())
                        val counts = IntArray(sums.size)
                        val info = MediaCodec.BufferInfo()
                        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        var encoding = AudioFormat.ENCODING_PCM_16BIT
                        var sentEnd = false
                        val deadline = SystemClock.elapsedRealtime()+3500
                        while (SystemClock.elapsedRealtime()<deadline) {
                            coroutine.ensureActive()
                            val input = if (sentEnd) -1 else codec.dequeueInputBuffer(2000)
                            if (input >= 0) {
                                val ts = extractor.sampleTime
                                val n = if (ts < 0 || ts >= start+width+100_000) -1 else
                                    extractor.readSampleData(requireNotNull(codec.getInputBuffer(input)), 0)
                                sentEnd = n < 0
                                codec.queueInputBuffer(input, 0, n.coerceAtLeast(0), ts.coerceAtLeast(0),
                                    if (sentEnd) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                                if (!sentEnd) extractor.advance()
                            }
                            val output = codec.dequeueOutputBuffer(info, 2000)
                            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                val fmt = codec.outputFormat
                                rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                            if (output < 0) continue
                            if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) return null
                            val bytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                            val buffer = codec.getOutputBuffer(output)?.order(ByteOrder.nativeOrder())
                            val frames = info.size / (channels*bytes)
                            if (buffer != null) for (frame in 0 until frames step 8) {
                                val us = info.presentationTimeUs + frame*1_000_000L/rate - start
                                if (us !in 0 until width) continue
                                val bin = (us/100_000).toInt()
                                for (ch in 0 until channels) {
                                    val pos = info.offset+(frame*channels+ch)*bytes
                                    val v = if (bytes==4) buffer.getFloat(pos).toDouble() else buffer.getShort(pos)/32768.0
                                    sums[bin] += v*v
                                    counts[bin]++
                                }
                            }
                            codec.releaseOutputBuffer(output, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || info.presentationTimeUs >= start+width) break
                        }
                        if (counts.any { it==0 }) return null
                        return DoubleArray(sums.size) { sqrt(sums[it]/counts[it]) }.takeIf { it.all(Double::isFinite) }
                            ?.also { cache.put(key,it) }
                    } finally { codec.release() }
                } finally { extractor.release() }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return null }
        return null
    }
}
