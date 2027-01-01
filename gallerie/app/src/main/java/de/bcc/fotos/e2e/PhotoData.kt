package de.bcc.fotos.e2e

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import de.bcc.fotos.avi.AviStill
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Photo data (field "x" of the encrypted metadata): w, h, lat, lon, cam, dur (seconds), tz ("+02:00"),
 * taken (UTC seconds). The server used to read it from the files – now only the phone does.
 */
object PhotoData {
    fun image(open: () -> InputStream): JSONObject? = try { all(open().use { ExifInterface(it) }, open) } catch (e: Exception) { null }

    fun image(c: Context, uri: Uri): JSONObject? = try {
        c.contentResolver.openFileDescriptor(uri, "r")?.use { ExifInterface(it.fileDescriptor) }
            ?.let { all(it) { c.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException() } }
    } catch (e: Exception) { null }

    /** Latitude and longitude in photo data; null = not known. */
    fun place(x: JSONObject): Pair<Double, Double>? = if (x.has("lat") && x.has("lon")) x.getDouble("lat") to x.getDouble("lon") else null

    /** What the file on the phone says about itself (size, camera, place, date), without decoding the picture; null = nothing. */
    fun header(c: Context, uri: Uri, video: Boolean): JSONObject? = if (video) video(c, uri) else try {
        c.contentResolver.openFileDescriptor(uri, "r")?.use { exif(ExifInterface(it.fileDescriptor)) }
    } catch (e: Exception) { null }

    /**
     * Plus the photo colour (`col`, 0xRRGGBB) from a tiny version (≤ 64 px); if that fails it is left out. PNG, WebP and
     * GIF do not have their size in the camera data, it is in the picture itself.
     */
    private fun all(e: ExifInterface, open: () -> InputStream): JSONObject = exif(e).apply {
        try {
            if (optInt("w") <= 0 || optInt("h") <= 0) open().use { s ->
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(s, null, o)
                val turned = e.rotationDegrees % 180 != 0
                if (o.outWidth > 0 && o.outHeight > 0) put("w", if (turned) o.outHeight else o.outWidth).put("h", if (turned) o.outWidth else o.outHeight)
            }
            val side = maxOf(optInt("w"), optInt("h"))
            var sample = 1
            while (side / (sample * 2) >= 64) sample *= 2
            val bmp = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return@apply
            val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
            bmp.recycle()
            put("col", de.bcc.fotos.ui.PhotoColor.of(px))
        } catch (e: Throwable) { /* without a colour */ }
    }

    private fun exif(e: ExifInterface): JSONObject {
        val x = JSONObject()
        var w = e.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0).takeIf { it > 0 } ?: e.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
        var h = e.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0).takeIf { it > 0 } ?: e.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
        if (e.rotationDegrees == 90 || e.rotationDegrees == 270) { val t = w; w = h; h = t }
        if (w > 0 && h > 0) x.put("w", w).put("h", h)
        e.latLong?.let { if (it[0] != 0.0 || it[1] != 0.0) x.put("lat", it[0]).put("lon", it[1]) }
        val make = e.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
        val model = e.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
        val cam = if (model.startsWith(make, ignoreCase = true)) model else "$make $model".trim()
        if (cam.isNotEmpty()) x.put("cam", cam)
        (e.dateTimeOriginal ?: e.dateTimeDigitized)?.let { ms -> if (ms > 0) x.put("taken", ms / 1000) }
        (e.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL) ?: e.getAttribute(ExifInterface.TAG_OFFSET_TIME))
            ?.trim()?.takeIf { Regex("[+-]\\d{2}:\\d{2}").matches(it) }?.let { x.put("tz", it) }
        return x
    }

    fun video(c: Context, uri: Uri): JSONObject? = retrieve { it.setDataSource(c, uri) }.orAvi { AviStill.facts(c.contentResolver, uri) }

    fun video(fs: StoreFs, n: Node): JSONObject? = retrieve { it.setDataSource(NodeDataSource(fs, n)) }.orAvi { AviStill.facts(n.size, parts(fs, n)) }

    /** Android does not read AVI files: look up size and length ourselves. */
    private fun JSONObject?.orAvi(facts: () -> AviStill.Facts?): JSONObject? {
        if (this != null && optInt("w") > 0) return this
        val f = try { facts() } catch (e: Exception) { null } ?: return this
        return (this ?: JSONObject()).put("w", f.width).put("h", f.height).apply { f.seconds?.let { put("dur", it) } }
    }

    /** An encrypted entry, piece by piece (for AVI files). */
    fun parts(fs: StoreFs, n: Node) = AviStill.Source { from, to ->
        ByteArrayOutputStream((to - from).toInt()).also { out -> fs.read(n, from, to - 1) { b, o, l -> out.write(b, o, l) } }.toByteArray()
    }

    private fun retrieve(source: (MediaMetadataRetriever) -> Unit): JSONObject? {
        val r = MediaMetadataRetriever()
        return try {
            source(r)
            val x = JSONObject()
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            if (w > 0 && h > 0) x.put("w", w).put("h", h)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { if (it > 0) x.put("dur", it / 1000.0) }
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)?.let { loc ->
                Regex("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)").find(loc)?.destructured?.let { (la, lo) ->
                    val lat = la.toDouble(); val lon = lo.toDouble()
                    if (lat != 0.0 || lon != 0.0) x.put("lat", lat).put("lon", lon)
                }
            }
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let { videoDate(it) }?.let { x.put("taken", it) }
            x
        } catch (e: Exception) { null } finally { r.release() }
    }

    /** "20240512T101015.000Z" (UTC) -> seconds; 1904/1970 (cameras whose clock was never set) -> null. */
    fun videoDate(s: String): Long? = try {
        val t = LocalDateTime.parse(s.substringBefore('.').removeSuffix("Z"), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
        if (t.year < 1990) null else t.toEpochSecond(ZoneOffset.UTC)
    } catch (e: Exception) { null }

    /** A frame of the video at `tUs` (source time), as shown (rotation from the container already in it); null = not possible. */
    fun videoFrame(fs: StoreFs, n: Node, tUs: Long): android.graphics.Bitmap? =
        frame(tUs) { it.setDataSource(NodeDataSource(fs, n)) } ?: AviStill.frame(n.size, parts(fs, n), tUs / 1e6)

    /** The picture that stands for this video. null = there is none; IOException = the NAS cannot be reached at the moment. */
    fun still(fs: StoreFs, n: Node, most: Int): android.graphics.Bitmap? {
        val source = NodeDataSource(fs, n)
        val b = Still.picture(most) { it.setDataSource(source) }
        // a dark one can also mean that the next places could no longer be read
        if (b == null || Still.light(b) < Still.DIM) source.failed?.let { throw it }
        return b
    }

    private fun frame(tUs: Long, source: (MediaMetadataRetriever) -> Unit): android.graphics.Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            source(r)
            r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: r.getFrameAtTime(0)
        } catch (e: Exception) { null } finally { r.release() }
    }

    /** Reads an encrypted entry piece by piece (for MediaMetadataRetriever). */
    private class NodeDataSource(private val fs: StoreFs, private val n: Node) : MediaDataSource() {
        /** Reading happens in a thread of Android's: otherwise it would not know that nobody is looking any more. */
        private val cancel = Cancel.now()
        /** No network: MediaMetadataRetriever swallows that and only sees a broken file. */
        @Volatile var failed: IOException? = null; private set

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= n.size || size <= 0 || failed != null) return -1
            val to = minOf(n.size - 1, position + size - 1)
            var o = offset
            val read = { fs.read(n, position, to) { b, off, l -> System.arraycopy(b, off, buffer, o, l); o += l } }
            try { if (cancel != null) cancel.run(read) else read() } catch (e: IOException) { failed = e; throw e }
            return o - offset
        }
        override fun getSize() = n.size
        override fun close() {}
    }
}
