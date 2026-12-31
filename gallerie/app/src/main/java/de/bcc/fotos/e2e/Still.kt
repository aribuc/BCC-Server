package de.bcc.fotos.e2e

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever

/**
 * Das Bild, das für ein Video steht: eine Sekunde nach dem Anfang. Filme fangen oft schwarz an, dann eins von weiter hinten.
 * Dieselbe Regel hat die Website (`video/still.ts`).
 */
object Still {
    /** An der hellsten Stelle dunkler als das: weiter hinten nachsehen. */
    const val DIM = 48
    /** So dunkel: darauf ist nichts zu sehen. */
    const val BLACK = 16

    /** Wo nachgesehen wird, in Sekunden, eine Stelle nach der anderen. null = Länge unbekannt. */
    fun places(seconds: Double?): List<Double> {
        if (seconds == null || seconds <= 0) return listOf(0.0)
        val first = minOf(1.0, seconds / 3)
        return listOf(first) + listOf(0.1, 0.25, 0.5).map { it * seconds }.filter { it > first + 0.5 }
    }

    /** Aus einem Video, das Android lesen kann, höchstens [most] Punkte lang. null = es geht keins. */
    fun picture(most: Int, source: (MediaMetadataRetriever) -> Unit): Bitmap? {
        val r = MediaMetadataRetriever()
        fun number(key: Int) = r.extractMetadata(key)?.toLongOrNull() ?: 0
        return try {
            source(r)
            val long = maxOf(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)).toInt()
            val box = if (long > 0) minOf(most, long) else most         // kleine Videos nicht aufblasen
            fun at(seconds: Double, how: Int) = r.getScaledFrameAtTime((seconds * 1_000_000).toLong(), how, box, box)
            var best: Bitmap? = null
            var bright = -1
            for ((i, s) in places(number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000.0).withIndex()) {
                // zuerst das nächste ganze Bild (schnell); ist das schwarz, kann es das einzige sein: dann genau
                val b = at(s, if (i == 0) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                val l = light(b)
                if (l > bright) { best = b; bright = l }
                if (l >= DIM) break
            }
            best ?: at(0.0, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: RuntimeException) { null } finally { r.release() }
    }

    /** Hellste Stelle eines groben Rasters, 0 bis 255. */
    fun light(b: Bitmap): Int {
        var most = 0
        for (y in 1..12) for (x in 1..12) b.getPixel(b.width * x / 13, b.height * y / 13).let { most = maxOf(most, (Color.red(it) * 3 + Color.green(it) * 6 + Color.blue(it)) / 10) }
        return most
    }

    /** Dasselbe für ein gespeichertes Vorschaubild; unlesbar zählt als hell (es ist jedenfalls nicht schwarz). */
    fun light(jpeg: ByteArray): Int {
        val long = size(jpeg)?.let { (w, h) -> maxOf(w, h) } ?: return 255
        val o = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit(maxOf(1, long / 100)) }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)?.let(::light) ?: 255
    }

    /**
     * Ein Video mit einem Vorschaubild aus einem einzigen Punkt hat keins: das hat die Website früher gespeichert, wenn der
     * Browser das Video nicht zeigen konnte.
     */
    fun none(n: Node, jpeg: ByteArray) = isVideo(n) && size(jpeg) == 1 to 1

    /** Kann dieses Vorschaubild schwarz sein? Schwarze sind sehr klein, alle anderen muss man dafür nicht ansehen. */
    fun suspect(size: Int, bytes: Long) = bytes < if (size <= 256) 4_000 else 24_000

    fun isVideo(n: Node) = AndroidThumbs.isVideo(n.name, n.mime)

    /** Breite und Höhe, wie sie im Kopf eines JPEG stehen; null = keins. */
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
