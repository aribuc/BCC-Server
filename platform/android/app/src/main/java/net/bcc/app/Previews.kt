package net.bcc.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import coil.intercept.Interceptor
import coil.request.CachePolicy
import coil.request.ImageResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The picture that stands for a video: one second after the start. Films often begin black, then it is one from further on.
 * The website (`web/apps/nas/src/video/still.ts`) and the Gallerie (`e2e/Still.kt`) have the same rule.
 */
object Still {
    /** Darker than this at its brightest spot: look further on. */
    const val DIM = 48
    /** This dark: nobody sees anything on it. */
    const val BLACK = 16

    /** Where to look, in seconds, one place after the other. null = length unknown. */
    fun places(seconds: Double?): List<Double> {
        if (seconds == null || seconds <= 0) return listOf(0.0)
        val first = minOf(1.0, seconds / 3)
        return listOf(first) + listOf(0.1, 0.25, 0.5).map { it * seconds }.filter { it > first + 0.5 }
    }

    /** From a video Android can read, at most [most] pixels long. null = there is none. */
    fun picture(most: Int, source: (MediaMetadataRetriever) -> Unit): Bitmap? {
        val r = MediaMetadataRetriever()
        fun number(key: Int) = r.extractMetadata(key)?.toLongOrNull() ?: 0
        return try {
            source(r)
            val long = maxOf(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)).toInt()
            val box = if (long > 0) minOf(most, long) else most         // small videos are not blown up
            fun at(seconds: Double, how: Int) = r.getScaledFrameAtTime((seconds * 1_000_000).toLong(), how, box, box)
            var best: Bitmap? = null
            var bright = -1
            for ((i, s) in places(number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000.0).withIndex()) {
                // first the nearest whole picture (fast); when that is black it may be the only one: then exactly this place
                val b = at(s, if (i == 0) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                val l = light(b)
                if (l > bright) { best = b; bright = l }
                if (l >= DIM) break
            }
            best ?: at(0.0, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: Exception) { null } finally { r.release() }
    }

    /** Brightest spot of a coarse grid, 0 to 255. */
    fun light(b: Bitmap): Int {
        var most = 0
        for (y in 1..12) for (x in 1..12) b.getPixel(b.width * x / 13, b.height * y / 13).let { most = maxOf(most, (Color.red(it) * 3 + Color.green(it) * 6 + Color.blue(it)) / 10) }
        return most
    }

    /** The same for a stored preview; an unreadable one counts as bright (it is not a black one in any case). */
    fun light(jpeg: ByteArray): Int {
        val long = size(jpeg)?.let { (w, h) -> maxOf(w, h) } ?: return 255
        val o = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit(maxOf(1, long / 100)) }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)?.let(::light) ?: 255
    }

    /** One single pixel: until December 2026 the website stored that for videos the browser could not show. There is no preview. */
    fun onePixel(jpeg: ByteArray) = size(jpeg) == 1 to 1

    /** Can this preview be black? Those are very small files, all others need no look. */
    fun suspect(size: Int, bytes: Long) = bytes < if (size <= 256) 4_000 else 24_000

    /** Width and height from the head of a JPEG; null = it is none. */
    fun size(jpeg: ByteArray): Pair<Int, Int>? {
        fun two(i: Int) = (jpeg[i].toInt() and 255 shl 8) or (jpeg[i + 1].toInt() and 255)
        var i = 2
        while (i + 8 < jpeg.size && jpeg[i] == 0xFF.toByte()) {
            val mark = jpeg[i + 1].toInt() and 255
            if (mark in 0xC0..0xCF && mark != 0xC4 && mark != 0xC8 && mark != 0xCC) return two(i + 7) to two(i + 5)
            i += 2 + two(i + 2)
        }
        return null
    }
}

/**
 * Every preview that was loaded once is kept on the phone. For a black one of a video that is wrong: the Gallerie and the website
 * put a better one on the NAS as soon as they see it. So such a copy is thrown away when it is to be shown, and the NAS is asked again.
 */
@OptIn(ExperimentalCoilApi::class)
class FreshPreviews(
    private val isVideo: (String) -> Boolean, private val kept: () -> DiskCache?,
    private val black: (ByteArray) -> Boolean = { Still.light(it) <= Still.BLACK },
) : Interceptor {
    /** not a video, or looked at and fine: from then on straight from the memory */
    private val fine = ConcurrentHashMap.newKeySet<String>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val req = chain.request
        val url = req.data as? String
        if (url == null || !url.startsWith(StoreWeb.THUMBS) || url in fine || !withContext(Dispatchers.IO) { dropped(url) }) return chain.proceed(req)
        return chain.proceed(req.newBuilder().memoryCachePolicy(CachePolicy.WRITE_ONLY).build())      // the black one is in there, too
    }

    /** true = the copy on this phone was only black, and is gone now */
    fun dropped(url: String): Boolean = try {
        val copy = if (isVideo(url)) kept()?.openSnapshot(url)?.use { s ->
            s.data.toFile().let { if (Still.suspect(StoreWeb.thumbSize(url), it.length())) it.readBytes() else ByteArray(0) }
        } else ByteArray(0)
        when {
            copy == null -> false                                       // not loaded yet: looked at next time
            copy.isNotEmpty() && black(copy) -> { kept()?.remove(url); true }
            else -> { fine += url; false }
        }
    } catch (e: Exception) { false }
}
