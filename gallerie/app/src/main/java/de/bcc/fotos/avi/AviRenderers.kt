package de.bcc.fotos.avi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Parcel
import android.util.Log
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.DecoderOutputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.roundToInt

/** Ein Player, der auch AVI-Dateien kann. */
@UnstableApi
fun videoPlayer(c: Context, data: DataSource.Factory): ExoPlayer =
    ExoPlayer.Builder(c, AviRenderers(c)).setMediaSourceFactory(DefaultMediaSourceFactory(data, AviExtractors())).build()

/** Die Decoder des Handys, und dahinter die eigenen für alles, was es nicht (oder nicht auf jedem Gerät) kann. */
@UnstableApi
class AviRenderers(context: Context) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        eventHandler: Handler, eventListener: VideoRendererEventListener, allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
        out += AviVideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener)
    }

    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
        out += Ac3Renderer(eventHandler, eventListener, audioSink)
    }
}

@UnstableApi
internal class AviDecoderException(message: String, cause: Throwable? = null) : DecoderException(message, cause)

// ---------------------------------------------------------------------------------------------------- Ton

/** AC-3 („Dolby Digital“), der Ton vieler Filme: viele Handys haben dafür keinen Decoder. Hat es einen, geht der vor (außer bei AVI). */
@UnstableApi
private class Ac3Renderer(handler: Handler, listener: AudioRendererEventListener, sink: AudioSink) : DecoderAudioRenderer<Ac3Decoder>(handler, listener, sink) {
    override fun getName() = "BccAc3"
    override fun supportsFormatInternal(format: Format) =
        if (format.sampleMimeType == AviExtractor.MIME_AC3 || format.sampleMimeType == MimeTypes.AUDIO_AC3) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?) = Ac3Decoder(format.sampleRate)
    override fun getOutputFormat(decoder: Ac3Decoder): Format = Util.getPcmFormat(C.ENCODING_PCM_16BIT, 2, decoder.rate)
}

@UnstableApi
@Suppress("UNCHECKED_CAST")                                 // die Felder füllt SimpleDecoder selbst
private class Ac3Decoder(rate: Int) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, AviDecoderException>(
    arrayOfNulls<DecoderInputBuffer>(8) as Array<DecoderInputBuffer>, arrayOfNulls<SimpleDecoderOutputBuffer>(8) as Array<SimpleDecoderOutputBuffer>,
) {
    @Volatile var rate = if (rate > 0) rate else 48000; private set
    private val sound = Ac3Sound()
    private val head = ByteArray(8)

    init { setInitialInputBufferSize(3840) }
    override fun getName() = "BccAc3"
    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    override fun createOutputBuffer() = SimpleDecoderOutputBuffer { releaseOutputBuffer(it) }
    override fun createUnexpectedDecodeException(error: Throwable) = AviDecoderException("AC-3", error)

    private fun length(d: ByteBuffer, i: Int): Int { for (k in 0 until 8) head[k] = d.get(i + k); return Ac3.length(head, 0) }

    override fun decode(input: DecoderInputBuffer, output: SimpleDecoderOutputBuffer, reset: Boolean): AviDecoderException? {
        if (reset) sound.restart()
        val d = input.data!!; val size = d.limit()
        // bei AVI ist es immer genau ein Rahmen, in anderen Dateien manchmal mehrere
        val frames = ArrayList<Int>(1); var i = 0
        while (i + 8 <= size) { val n = length(d, i); if (n == 0 || i + n > size) break; frames += i; i += n; rate = Ac3.rateOf(head.u8(4)) }
        if (frames.isEmpty()) { output.shouldBeSkipped = true; return null }
        val out = output.init(input.timeUs, frames.size * Ac3Sound.BYTES)
        for ((k, at) in frames.withIndex()) {
            val to = k * Ac3Sound.BYTES; val end = frames.getOrElse(k + 1) { i }
            if (!sound.decode(d, at, end - at, out, to)) for (j in to until to + Ac3Sound.BYTES step 4) out.putInt(j, 0)       // kaputt: kurz still
        }
        return null
    }

    override fun release() { super.release(); sound.close() }
}

// ---------------------------------------------------------------------------------------------------- Bild

/** Zeigt die Bilder der eigenen Decoder. Gemalt wird mit der Grafikkarte, das schafft jedes Handy nebenbei. */
@UnstableApi
private class AviVideoRenderer(joining: Long, handler: Handler, listener: VideoRendererEventListener) : DecoderVideoRenderer(joining, handler, listener, 50) {
    private var decoder: AviVideoDecoder? = null
    /** Eigener Zugang zur Fläche: nur so lässt sie sich wieder freigeben, wenn danach ein Decoder des Handys darauf malen soll. */
    private var mine: Surface? = null
    private var shared: Surface? = null
    private var misses = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun getName() = "BccAviVideo"
    override fun supportsFormat(format: Format) =
        RendererCapabilities.create(if (format.sampleMimeType in AviExtractor.MIME.values && format.customData is VideoTrack) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?) = AviVideoDecoder(format.customData as VideoTrack).also { decoder = it }
    override fun setDecoderOutputMode(outputMode: Int) {}

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) { decoder?.nowUs = positionUs; super.render(positionUs, elapsedRealtimeUs) }
    override fun releaseDecoder() { super.releaseDecoder(); decoder = null }
    override fun onDisabled() { letGo(); super.onDisabled() }
    override fun onReset() { letGo(); super.onReset() }
    /**
     * Eine andere Fläche, oder gar keine mehr (Handy gedreht, App verlassen). Bis das hier fertig ist, wartet die Oberfläche mit dem
     * Abbau der alten. [Surface] kann danach dasselbe Objekt sein und trotzdem eine neue Fläche meinen.
     */
    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == Renderer.MSG_SET_VIDEO_OUTPUT) letGo()
        super.handleMessage(messageType, message)
    }

    /** Wartet auch, bis das letzte Bild gemalt ist: das macht ein eigener Thread von Android, und ohne Fläche stürzt er ab. */
    private fun letGo() { mine?.release(); mine = null; shared = null }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        try { (outputBuffer as Picture).bitmap?.let { draw(surface, it) } } finally { outputBuffer.release() }
    }

    private fun draw(surface: Surface, b: Bitmap) {
        if (!surface.isValid) return
        if (shared !== surface) { letGo(); mine = copyOf(surface); shared = surface }
        val to = mine ?: return
        val c: Canvas = try { if (misses > 2) to.lockCanvas(null) else to.lockHardwareCanvas() } catch (e: RuntimeException) {
            // die Fläche ist gerade weg; geht es immer wieder nicht, malt ab jetzt nicht mehr die Grafikkarte
            Log.w("BccVideo", "Malen", e)
            letGo(); misses++
            return
        }
        if (misses <= 2) misses = 0
        try { c.drawBitmap(b, null, Rect(0, 0, c.width, c.height), paint) } finally { to.unlockCanvasAndPost(c) }
    }

    private fun copyOf(s: Surface): Surface? {
        val p = Parcel.obtain()
        return try { s.writeToParcel(p, 0); p.setDataPosition(0); Surface.CREATOR.createFromParcel(p).takeIf { it.isValid } } catch (e: RuntimeException) { null } finally { p.recycle() }
    }
}

/** Ein fertiges Bild auf dem Weg zum Bildschirm. Sein Speicher wird immer wieder benutzt. */
@UnstableApi
private class Picture(owner: Owner<VideoDecoderOutputBuffer>) : VideoDecoderOutputBuffer(owner) { var bitmap: Bitmap? = null }

/**
 * Decodiert neben der Wiedergabe her ein paar Bilder voraus. Ein Paket der Datei kann kein, ein oder zwei Bilder enthalten; welches
 * Bild wann drankommt, sagt sein Platz in der Datei.
 */
@UnstableApi
private class AviVideoDecoder(private val v: VideoTrack) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, AviDecoderException> {
    /** Die Stelle, an der das Video gerade ist: was schon vorbei ist, braucht keine Mühe mehr. */
    @Volatile var nowUs = C.TIME_UNSET
    @Volatile private var fromUs = C.TIME_UNSET

    private val lock = ReentrantLock(); private val change = lock.newCondition()
    private val empty = ArrayDeque<DecoderInputBuffer>(); private val full = ArrayDeque<DecoderInputBuffer>()
    private var lent: DecoderInputBuffer? = null
    private val free = ArrayDeque<Picture>(); private val ready = ArrayDeque<Picture>()
    private var run = 0; private var closed = false; private var failed: AviDecoderException? = null

    init {
        repeat(6) { empty += DecoderInputBuffer(if (v.kind == VideoKind.MPEG4) DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT else DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL) }
        repeat((48_000_000L / max(1L, 4L * v.width * v.height)).coerceIn(3, 8).toInt()) { free += Picture { giveBack(it as Picture) } }
    }
    private val worker = Thread(::work, "BccAvi").apply { start() }

    override fun getName() = "BccAvi"
    override fun setOutputStartTimeUs(outputStartTimeUs: Long) { fromUs = outputStartTimeUs }

    override fun dequeueInputBuffer(): DecoderInputBuffer? = lock.withLock {
        failed?.let { throw it }
        if (lent == null) lent = empty.removeFirstOrNull()
        lent
    }
    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) = lock.withLock {
        failed?.let { throw it }
        lent = null; full += inputBuffer
        change.signalAll()
    }
    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? = lock.withLock { failed?.let { throw it }; ready.removeFirstOrNull() }
    private fun giveBack(p: Picture) = lock.withLock { p.clear(); free += p; change.signalAll() }

    override fun flush() = lock.withLock {
        run++; nowUs = C.TIME_UNSET
        lent?.let { it.clear(); empty += it }; lent = null
        while (full.isNotEmpty()) empty += full.removeFirst().apply { clear() }
        while (ready.isNotEmpty()) giveBack(ready.removeFirst())
        change.signalAll()
    }
    override fun release() {
        lock.withLock { closed = true; change.signalAll() }
        try { worker.join() } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
    }

    // -------------------------------------------------------------------------------- im eigenen Thread
    private var mine = -1
    /** So viel liegt die Zeit des Players neben der des Videos. */
    private var offset = C.TIME_UNSET
    /** Das Bild, das an der gewünschten Stelle zu sehen ist; die davor werden nur gebraucht, um dorthin zu kommen. */
    private var wanted = 0
    private var made = 0; private var lost = 0

    private fun work() {
        var maker: Maker? = null
        try {
            maker = makerOf(v)
            while (true) {
                val b = lock.withLock {
                    while (full.isEmpty() && !closed) change.await()
                    if (closed) return
                    val r = run
                    if (r != mine) { mine = r; offset = C.TIME_UNSET }
                    full.removeFirst()
                }
                if (offset == C.TIME_UNSET) maker.restart()
                if (b.isEndOfStream) { maker.end(::give); last() } else packet(maker, b)
                lock.withLock { b.clear(); empty += b }
            }
        } catch (e: Throwable) {
            lock.withLock { failed = e as? AviDecoderException ?: AviDecoderException("AVI-Decoder", e) }
        } finally { maker?.close() }
    }

    private fun packet(maker: Maker, b: DecoderInputBuffer) {
        val d = b.data ?: return; val size = d.limit() - 4
        if (size < 0) return
        var place = 0
        for (i in 3 downTo 0) place = place shl 8 or (d.get(size + i).toInt() and 255)
        if (offset == C.TIME_UNSET) {
            offset = b.timeUs - v.timeUs(place)
            val from = fromUs
            wanted = if (from == C.TIME_UNSET) 0 else v.placeAt((from - offset) / 1e6)
        }
        val now = nowUs                                     // zu spät dran: auch die Bilder kurz davor sieht keiner mehr
        maker.put(d, size, place, if (now == C.TIME_UNSET) wanted else max(wanted, v.placeAt((now - LATE - offset) / 1e6)), ::give)
    }

    /** Das Bild für den Platz `place` ist so weit; gemalt wird es nur, wenn es jemand sehen will. */
    private fun give(place: Int, paint: (Bitmap?) -> Bitmap?, shape: () -> Double) {
        if (place < wanted) return
        val p = take() ?: return
        val b = paint(p.bitmap)
        if (b == null) {                                    // ausgelassen oder kaputt: das Bild davor bleibt stehen
            giveBack(p)
            if (made == 0 && ++lost > 24) throw AviDecoderException("Videoformat ${AviFormat.codecName(v.codec)}")
            return
        }
        made++
        val s = shape(); val high = if (v.kind == VideoKind.JPEG && v.height > 0) v.height else b.height
        p.bitmap = b; p.mode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV
        p.width = if (s > 0) (high * s).roundToInt() else b.width; p.height = high
        p.timeUs = offset + v.timeUs(place)
        if (place == wanted && fromUs != C.TIME_UNSET) p.timeUs = max(p.timeUs, fromUs)
        hand(p)
    }
    private fun last() { hand((take() ?: return).apply { addFlag(C.BUFFER_FLAG_END_OF_STREAM) }) }

    /** Wartet auf einen freien Platz; null = inzwischen will es keiner mehr. */
    private fun take(): Picture? = lock.withLock {
        while (free.isEmpty() && !closed && run == mine) change.await()
        if (closed || run != mine) null else free.removeFirst()
    }
    private fun hand(p: Picture) = lock.withLock { if (closed || run != mine) giveBack(p) else ready += p }

    private companion object { const val LATE = 150_000L }
}

private typealias Give = (place: Int, paint: (Bitmap?) -> Bitmap?, shape: () -> Double) -> Unit

/** Macht aus den Paketen einer Datei Bilder, in der Reihenfolge, in der sie zu sehen sind. */
private interface Maker {
    /** Das Paket am Platz `place`. Vor dem Platz `from` sieht es keiner: was kein anderes Bild braucht, darf dort fehlen. */
    fun put(d: ByteBuffer, size: Int, place: Int, from: Int, give: Give)
    fun end(give: Give) {}
    /** Das nächste Paket ist ein ganzes Bild von irgendwo. */
    fun restart() {}
    fun close() {}
}

private fun makerOf(v: VideoTrack): Maker = when (v.kind) {
    VideoKind.MPEG4 -> Mpeg4Maker(v)
    VideoKind.JPEG -> JpegMaker(v)
    else -> RawMaker(v, RawPicture.of(v)!!)
}

private class Mpeg4Maker(v: VideoTrack) : Maker {
    private val order = FilmOrder(v); private val film = order.film
    private val painter = FilmPainter(film)

    override fun put(d: ByteBuffer, size: Int, place: Int, from: Int, give: Give) = order.put(d, size, place, from) { i, p -> out(i, p, give) }
    override fun end(give: Give) = order.end { i, p -> out(i, p, give) }
    private fun out(i: Int, place: Int, give: Give) = give(place, { painter.paint(i, it) }, { film.shape })
    override fun restart() = order.restart()
    override fun close() = order.close()
}

/** Bringt die Bilder des DivX-Decoders in ein [Bitmap]. */
internal class FilmPainter(private val film: Film) {
    private var rgba = ByteBuffer.allocateDirect(0)
    fun paint(i: Int, old: Bitmap?): Bitmap? {
        val w = film.width; val h = film.height
        if (w <= 0 || h <= 0) return null
        if (rgba.capacity() != w * h * 4) rgba = ByteBuffer.allocateDirect(w * h * 4)
        if (!film.picture(i, rgba)) return null
        rgba.rewind()
        return reuse(old, w, h).apply { copyPixelsFromBuffer(rgba) }
    }
}
private fun reuse(old: Bitmap?, w: Int, h: Int) = old?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }

private class JpegMaker(private val v: VideoTrack) : Maker {
    override fun put(d: ByteBuffer, size: Int, place: Int, from: Int, give: Give) {
        if (place < from) return
        val shape = if (v.width > 0 && v.height > 0) v.width.toDouble() / v.height else 0.0
        give(place, { old -> jpegPicture(d.array(), size, old) }, { shape })
    }
}

internal fun jpegPicture(b: ByteArray, size: Int, old: Bitmap?): Bitmap? {
    val j = Jpeg.whole(b, size) ?: return null
    fun decode(into: Bitmap?) = BitmapFactory.decodeByteArray(j.data, j.from, j.size, BitmapFactory.Options().apply { inMutable = true; inBitmap = into; inSampleSize = 1 })
    return (if (old == null) null else try { decode(old) } catch (e: IllegalArgumentException) { null }) ?: decode(null)
}

private class RawMaker(private val v: VideoTrack, private val raw: RawPicture) : Maker {
    private val px = IntArray(v.width * v.height)
    override fun put(d: ByteBuffer, size: Int, place: Int, from: Int, give: Give) {
        if (place < from) return
        give(place, { old -> if (raw.read(d.array(), size, px)) reuse(old, v.width, v.height).apply { setPixels(px, 0, v.width, 0, 0, v.width, v.height) } else null }, { 0.0 })
    }
}
