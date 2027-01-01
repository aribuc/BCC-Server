package de.bcc.fotos.editor

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** How it was measured: correction per frame, time of the frame in µs of the source, size of the small picture. */
class StabPlan(val corr: List<Correction>, val timesUs: LongArray, val w: Int, val h: Int)

private const val LUMA_W = 256

/**
 * Reads the video through `http` in pieces (Range), like media3 when editing. One piece is kept,
 * otherwise MediaExtractor goes to the network anew for every sample. Without a Range answer (206) there is an error,
 * so that a whole video never ends up in memory.
 */
internal class RangeReader(private val http: OkHttpClient, private val url: String, private val chunk: Long = 2L shl 20) {
    private var size = -1L
    private var start = 0L
    private var buf = ByteArray(0)

    private fun load(pos: Long) {
        val req = Request.Builder().url(url).header("Range", "bytes=$pos-${pos + chunk - 1}").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
            // without Range the whole video would come: do not load it into memory
            if (r.code != 206) throw java.io.IOException("kein Range")
            r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.let { size = it }
            val body = r.body.bytes()
            start = pos
            buf = body
        }
    }

    fun readAt(position: Long, buffer: ByteArray, offset: Int, n: Int): Int {
        if (size < 0) load(position)
        if (position >= size) return -1
        if (position < start || position >= start + buf.size) load(position)
        val i = (position - start).toInt()
        val k = minOf(n, buf.size - i)
        System.arraycopy(buf, i, buffer, offset, k)
        return k
    }

    fun size(): Long {
        if (size < 0) load(0)
        return size
    }
}

private class HttpSource(http: OkHttpClient, url: String) : MediaDataSource() {
    private val r = RangeReader(http, url)
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = r.readAt(position, buffer, offset, size)
    override fun getSize() = r.size()
    override fun close() {}
}

/** Scale the Y plane of a frame down to the width LUMA_W (per target pixel the mean of 3 x 3 samples). */
private fun shrink(img: android.media.Image, w: Int, h: Int): Luma {
    val p = img.planes[0]
    val b = p.buffer
    val rs = p.rowStride
    val ps = p.pixelStride
    val tw = LUMA_W
    val th = max(1, (h.toDouble() * tw / w).roundToInt())
    val out = ByteArray(tw * th)
    val row = ByteArray(rs)
    val sums = IntArray(tw)
    for (ty in 0 until th) {
        java.util.Arrays.fill(sums, 0)
        for (k in 0 until 3) {
            val sy = minOf(h - 1, ((ty + (k + 0.5) / 3) * h / th).toInt())
            val len = minOf(rs, b.capacity() - sy * rs)
            b.position(sy * rs)
            b.get(row, 0, len)
            for (tx in 0 until tw) for (j in 0 until 3) {
                val sx = minOf(w - 1, ((tx + (j + 0.5) / 3) * w / tw).toInt())
                sums[tx] += row[minOf(len - 1, sx * ps)].toInt() and 255
            }
        }
        for (tx in 0 until tw) out[ty * tw + tx] = (sums[tx] / 9).toByte()
    }
    return Luma(tw, th, out)
}

/**
 * Pass 1 of stabilising: decode the video in the trimmed range, measure the motion from frame to frame and
 * smooth it. `onProgress` 0..1. Cancelling = cancel the coroutine.
 */
suspend fun measureShake(http: OkHttpClient, srcUrl: String, r: VideoRecipe, onProgress: (Float) -> Unit): StabPlan =
    withContext(Dispatchers.IO) {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(HttpSource(http, srcUrl))
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: throw VideoEditException(VIDEO_NOPE)
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
            val dur = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else Long.MAX_VALUE
            val from = ((r.trim?.get(0) ?: 0.0) * 1e6).roundToLong()
            val to = r.trim?.let { (it[1] * 1e6).roundToLong() } ?: dur
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            ex.seekTo(from, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val info = MediaCodec.BufferInfo()
            val motions = ArrayList<Motion>()
            val times = ArrayList<Long>()
            var prev: Luma? = null
            var inDone = false
            var outDone = false
            while (!outDone) {
                coroutineContext.ensureActive()
                if (!inDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0 || ex.sampleTime > to + 100_000) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            c.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o < 0) continue
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                val t = info.presentationTimeUs
                if (info.size > 0 && t >= from - 1_000 && t <= to) {
                    val img = c.getOutputImage(o)
                    if (img != null) {
                        val l = turnLuma(shrink(img, img.width, img.height), rot)
                        img.close()
                        prev?.let { motions += estimateMotion(it, l) }
                        prev = l
                        times += t
                        if (to > from) onProgress(((t - from).toFloat() / (to - from)).coerceIn(0f, 1f))
                    }
                }
                c.releaseOutputBuffer(o, false)
                if (t > to) outDone = true
            }
            val last = prev ?: throw VideoEditException(VIDEO_NOPE)
            val fps = if (times.size > 1) (times.size - 1) * 1e6 / (times.last() - times.first()).coerceAtLeast(1) else 30.0
            StabPlan(stabilize(motions, last.w, last.h, fps), times.toLongArray(), last.w, last.h)
        } catch (e: VideoEditException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VideoEditException(VIDEO_NOPE, e)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }
