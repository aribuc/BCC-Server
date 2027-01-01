package de.bcc.fotos.e2e

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever

/**
 * The picture that stands for a video: one second after the start. Films often start black, then one from further back.
 * The website has the same rule (`video/still.ts`).
 */
object Still {
    /** Darker than this at the brightest spot: look further back. */
    const val DIM = 48
    /** This dark: there is nothing to see on it. */
    const val BLACK = 16

    /** Where to look, in seconds, one place after the other. null = length unknown. */
    fun places(seconds: Double?): List<Double> {
        if (seconds == null || seconds <= 0) return listOf(0.0)
        val first = minOf(1.0, seconds / 3)
        return listOf(first) + listOf(0.1, 0.25, 0.5).map { it * seconds }.filter { it > first + 0.5 }
    }

    /** From a video that Android can read, at most [most] pixels long. null = there is none. */
    fun picture(most: Int, source: (MediaMetadataRetriever) -> Unit): Bitmap? {
        val r = MediaMetadataRetriever()
        fun number(key: Int) = r.extractMetadata(key)?.toLongOrNull() ?: 0
        return try {
            source(r)
            val long = maxOf(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)).toInt()
            val box = if (long > 0) minOf(most, long) else most         // do not blow up small videos
            fun at(seconds: Double, how: Int) = r.getScaledFrameAtTime((seconds * 1_000_000).toLong(), how, box, box)
            var best: Bitmap? = null
            var bright = -1
            for ((i, s) in places(number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000.0).withIndex()) {
                // first the nearest whole frame (fast); if that is black, it may be the only one: then precisely
                val b = at(s, if (i == 0) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                val l = light(b)
                if (l > bright) { best = b; bright = l }
                if (l >= DIM) break
            }
            best ?: at(0.0, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: RuntimeException) { null } finally { r.release() }
    }

    /** Brightest spot of a coarse grid, 0 to 255. */
    fun light(b: Bitmap): Int {
        var most = 0
        for (y in 1..12) for (x in 1..12) b.getPixel(b.width * x / 13, b.height * y / 13).let { most = maxOf(most, (Color.red(it) * 3 + Color.green(it) * 6 + Color.blue(it)) / 10) }
        return most
    }

    /** The same for a stored preview; unreadable counts as bright (at any rate it is not black). */
    fun light(jpeg: ByteArray): Int {
        val long = size(jpeg)?.let { (w, h) -> maxOf(w, h) } ?: return 255
        val o = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit(maxOf(1, long / 100)) }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)?.let(::light) ?: 255
    }

    /**
     * A video with a preview of a single pixel has none: that is what the website used to store when the
     * browser could not show the video.
     */
    fun none(n: Node, jpeg: ByteArray) = isVideo(n) && size(jpeg) == 1 to 1

    /** Can this preview be black? Black ones are very small, all others do not have to be looked at for that. */
    fun suspect(size: Int, bytes: Long) = bytes < if (size <= 256) 4_000 else 24_000

    fun isVideo(n: Node) = AndroidThumbs.isVideo(n.name, n.mime)

    /** Width and height as they are in the header of a JPEG; null = none. */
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
