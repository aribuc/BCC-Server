package de.bcc.fotos.avi

import android.content.ContentResolver
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.ContentMetadata
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toAndroidUri
import de.bcc.fotos.e2e.Still
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.runInterruptible
import okio.ByteString.Companion.encodeUtf8

/** Vorschaubilder und Angaben von AVI-Dateien; Android selbst liest sie nicht. */
object AviStill {
    /** Bytes `from` bis `to` (ohne dieses) der Datei; am Ende der Datei weniger. */
    fun interface Source { fun read(from: Long, to: Long): ByteArray }
    class Facts(val width: Int, val height: Int, val seconds: Double?)

    fun picture(c: ContentResolver, uri: Uri, most: Int): Bitmap? = phone(c, uri) { size, s -> picture(size, s, most) }
    fun facts(c: ContentResolver, uri: Uri): Facts? = phone(c, uri, ::facts)

    /** Das erste Bild, das etwas zeigt, höchstens `most` Punkte lang. null = keine AVI-Datei, oder sie enthält keins, das hier geht. */
    fun picture(size: Long, s: Source, most: Int): Bitmap? = quiet {
        val v = open(size, s)?.video ?: return@quiet null
        if (v.kind == null) return@quiet null
        val keys = (0 until v.count).filter { v.key[it] && v.len[it] > 0 }.ifEmpty { (0 until v.count).filter { v.len[it] > 0 }.take(1) }
        // Filme fangen oft schwarz an: dann eins der nächsten
        val tries = if (keys.size <= TRIES) keys else List(TRIES) { keys[it * (keys.size - 1) / (TRIES - 1)] }
        val look = Look(v)
        try {
            var best: Bitmap? = null; var most_ = -1
            for (n in tries) {
                val b = look.at(listOf(n), n) { s.read(v.at[it], v.at[it] + v.len[it]) } ?: continue
                val light = Still.light(b)
                if (light > most_) { best = b; most_ = light }
                if (light >= Still.DIM) break
            }
            best?.let { fit(it, look.shape, most) }
        } finally { look.close() }
    }

    /** Das Bild, das `seconds` nach dem Anfang zu sehen ist, in voller Größe. */
    fun frame(size: Long, s: Source, seconds: Double): Bitmap? = quiet {
        if (size < 12 || !AviFormat.startsAsAvi(s.read(0, 12))) return@quiet null
        val r = AviReader(size)
        for (n in r.steps()) r.give(n.from, s.read(n.from, n.to))
        val v = r.avi!!.video
        if (v.kind == null) return@quiet null
        val at = v.placeAt(seconds); val look = Look(v)
        try {
            var before = at; var b: Bitmap?
            while (true) {
                for (n in r.stepsForKey(v, before)) r.give(n.from, s.read(n.from, n.to))
                // ein Bild kann noch auf ein paar spätere warten
                b = look.at((r.key..min(v.count - 1, at + 17)).filter { v.len[it] > 0 }, at) { s.read(v.at[it], v.at[it] + v.len[it]) }
                // Ein ganzes Bild kann in der Datei vor den zwei, drei Bildern stehen, die vor ihm zu sehen sind: die brauchen das davor
                if (r.key == 0 || at - r.key > 4 || b != null && look.place <= at) break
                before = r.key - 1
            }
            b?.let { fit(it, look.shape, Int.MAX_VALUE) }
        } finally { look.close() }
    }

    /** Größe und Länge, wie sie im Kopf der Datei stehen. */
    fun facts(size: Long, s: Source): Facts? = quiet {
        val v = open(size, s)?.video ?: return@quiet null
        Facts(v.width, v.height, if (v.told in 1..100_000_000) v.told * v.tick else null)
    }

    private fun open(size: Long, s: Source): Avi? {
        if (size < 12 || !AviFormat.startsAsAvi(s.read(0, 12))) return null
        val r = AviReader(size)
        for (n in r.stepsForStill()) r.give(n.from, s.read(n.from, n.to))
        return r.avi
    }
    /** Eine kaputte Datei hat eben kein Bild. Andere Fehler (Netz) gehen weiter: später noch einmal. */
    private fun <T> quiet(block: () -> T?): T? =
        try { block() } catch (e: BrokenFile) { null } catch (e: UnknownFormat) { null } catch (e: RuntimeException) { null } catch (e: OutOfMemoryError) { null }

    private fun <T> phone(c: ContentResolver, uri: Uri, use: (Long, Source) -> T?): T? = c.openFileDescriptor(uri, "r")?.use { fd ->
        val file = FileInputStream(fd.fileDescriptor).channel
        use(if (fd.statSize > 0) fd.statSize else file.size()) { from, to ->
            val b = ByteBuffer.allocate((to - from).toInt())
            while (b.hasRemaining() && file.read(b, from + b.position()) >= 0) { /* weiter */ }
            if (b.hasRemaining()) b.array().copyOf(b.position()) else b.array()
        }
    }

    private fun fit(b: Bitmap, shape: Double, most: Int): Bitmap {
        var w = b.width.toDouble(); var h = b.height.toDouble()
        if (shape > 0) { if (shape * h >= w) w = shape * h else h = w / shape }     // nie kleiner machen als nötig
        val f = min(1.0, most / max(w, h))
        val to = max(1, (w * f).roundToInt()); val high = max(1, (h * f).roundToInt())
        return if (to == b.width && high == b.height) b else Bitmap.createScaledBitmap(b, to, high, true)
    }

    /** Decodiert einzelne Bilder. */
    private class Look(private val v: VideoTrack) {
        private val film = if (v.kind == VideoKind.MPEG4) FilmOrder(v) else null
        /** Breite : Höhe, wie es aussehen soll; 0 = wie die Punkte */
        var shape = 0.0; private set
        /** Der Platz des Bildes, das [at] gefunden hat. */
        var place = 0; private set

        /**
         * Das Bild am Platz `wanted` (ist es kaputt, das letzte davor; kommt das erste erst danach dran, dieses). `places` fängt mit
         * einem Schlüsselbild an; [packet] holt die Daten.
         */
        fun at(places: List<Int>, wanted: Int, packet: (Int) -> ByteArray): Bitmap? = when (v.kind.also { place = wanted }) {
            VideoKind.MPEG4 -> mpeg4(film!!, places, wanted, packet)
            VideoKind.JPEG -> { if (v.height > 0) shape = v.width.toDouble() / v.height; packet(wanted).let { jpegPicture(it, it.size, null) } }
            VideoKind.H264 -> avc(places, wanted, packet)
            else -> RawPicture.of(v)?.let { r ->
                val px = IntArray(v.width * v.height); val b = packet(wanted)
                if (r.read(b, b.size, px)) Bitmap.createBitmap(px, v.width, v.height, Bitmap.Config.ARGB_8888) else null
            }
        }

        private fun mpeg4(f: FilmOrder, places: List<Int>, wanted: Int, packet: (Int) -> ByteArray): Bitmap? {
            f.restart()
            val paint = FilmPainter(f.film); var best: Bitmap? = null; var over = false
            val see = { i: Int, p: Int -> if (p <= wanted || best == null) paint.paint(i, best)?.let { best = it; place = p }; if (p >= wanted) over = true }
            for (n in places) { val b = packet(n); f.put(ByteBuffer.allocateDirect(b.size).put(b), b.size, n, on = see); if (over) break }
            if (!over) f.end(see)
            shape = f.film.shape
            return best
        }

        /** Das kann nur der Decoder des Handys. */
        private fun avc(places: List<Int>, wanted: Int, packet: (Int) -> ByteArray): Bitmap? {
            val first = packet(places.first()); val a = Avc(v, first); val i = a.info
            val send = ArrayDeque<Pair<ByteArray, Int>>(); var next = 0; var best: Bitmap? = null
            fun more() {                                    // mit dem Platz, zu dem jedes zu sehen ist
                val on = { b: ByteArray, place: Int, _: Boolean -> send += b to place; Unit }
                while (send.isEmpty() && next <= places.size) { if (next == places.size) a.end(on) else places[next].let { a.put(if (next == 0) first else packet(it), it, next == 0, on) }; next++ }
            }
            if (i.width > 0 && i.height > 0) shape = if (v.shape > 0) v.shape else i.width * i.pixelWidthHeightRatio.toDouble() / i.height
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, i.width, i.height)
            f.setByteBuffer("csd-0", ByteBuffer.wrap(Avc.CODE + a.sps)); a.pps?.let { f.setByteBuffer("csd-1", ByteBuffer.wrap(Avc.CODE + it)) }
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, places.maxOf { v.len[it] } + 64)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                c.configure(f, null, null, 0); c.start()
                val info = MediaCodec.BufferInfo(); val until = SystemClock.elapsedRealtime() + 3000; var sent = false
                while (SystemClock.elapsedRealtime() < until) {
                    val k = if (sent) -1 else c.dequeueInputBuffer(5_000)
                    if (k >= 0) {
                        more()
                        val p = send.removeFirstOrNull()
                        if (p == null) { c.queueInputBuffer(k, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); sent = true }
                        else { c.getInputBuffer(k)!!.put(p.first); c.queueInputBuffer(k, 0, p.first.size, p.second * 1000L, 0) }
                    }
                    val o = c.dequeueOutputBuffer(info, if (sent) 10_000 else 0)
                    if (o < 0) continue
                    val place = (info.presentationTimeUs / 1000).toInt()
                    if (info.size > 0 && (place == wanted || best == null)) c.getOutputImage(o)?.use { best = bitmap(it) }
                    c.releaseOutputBuffer(o, false)
                    if (place >= wanted && info.size > 0 || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                return best
            } catch (e: IllegalStateException) { return best } finally { c.release() }
        }

        private fun bitmap(m: Image): Bitmap {
            val r = m.cropRect; val w = r.width(); val h = r.height(); val (y, u, z) = m.planes
            val px = IntArray(w * h)
            for (j in 0 until h) for (i in 0 until w) {
                val a = r.left + i; val b = r.top + j
                fun half(p: Image.Plane) = p.buffer.get((b shr 1) * p.rowStride + (a shr 1) * p.pixelStride).toInt() and 255
                px[j * w + i] = RawPicture.yuv(y.buffer.get(b * y.rowStride + a * y.pixelStride).toInt() and 255, half(u), half(z))
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }

        fun close() { film?.close() }
    }

    private const val TRIES = 6
}

/** Coil: das Bild einer AVI-Datei auf dem Handy (große Ansicht, bevor das Video läuft). */
class AviStillDecoder private constructor(private val resolver: ContentResolver, private val uri: Uri) : Decoder {
    override suspend fun decode(): DecodeResult = runInterruptible {
        val b = AviStill.picture(resolver, uri, 1600) ?: throw IOException("Kein Bild in der AVI-Datei.")
        DecodeResult(b.asImage(), true)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val from = (result.source.metadata as? ContentMetadata)?.uri ?: return null
            val s = result.source.source()
            return if (s.rangeEquals(0, RIFF) && s.rangeEquals(8, AVI)) AviStillDecoder(options.context.contentResolver, from.toAndroidUri()) else null
        }
    }
    private companion object { val RIFF = "RIFF".encodeUtf8(); val AVI = "AVI".encodeUtf8() }
}
