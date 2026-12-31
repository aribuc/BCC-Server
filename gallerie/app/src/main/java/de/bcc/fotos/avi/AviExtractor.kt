package de.bcc.fotos.avi

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.CodecSpecificDataUtil
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.AacUtil
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import java.io.EOFException
import kotlin.math.max
import kotlin.math.min

/** Dieses Videoformat kann das Handy nicht zeigen; [format] ist sein Name („DivX 3“). */
@UnstableApi
class AviFormatException(val format: String) : ParserException("Videoformat $format", null, false, C.DATA_TYPE_MEDIA)

/**
 * AVI-Dateien für den Player. Android und Media3 kennen davon nur einen Teil: Videos älterer Digitalkameras blieben schwarz, viele
 * DivX- und Xvid-Filme stumm. Bilder, die das Handy nicht sicher kann, gehen an die eigenen Decoder ([AviRenderers]).
 */
@UnstableApi
class AviExtractor : Extractor {
    private lateinit var out: ExtractorOutput
    private lateinit var reader: AviReader
    private lateinit var pictures: Feed
    private var sound: Feed? = null
    private var avi: Avi? = null
    private var cutter: SoundCutter? = null
    private var avc: Avc? = null

    /** Was der Leser gerade wissen will, und wie es danach weitergeht. */
    private var steps: Iterator<Need>? = null
    private var need: Need? = null
    private var then: () -> Unit = {}

    private var nextPicture = 0; private var nextSound = 0
    /** Aus der Reihe gesprungen, weil diese Spur in der Datei weit hinter der anderen liegt. */
    private var fetching: Feed? = null

    override fun sniff(input: ExtractorInput): Boolean {
        val b = ByteArray(12)
        return input.peekFully(b, 0, b.size, true) && AviFormat.startsAsAvi(b)
    }

    override fun init(output: ExtractorOutput) { out = output }

    override fun release() {}

    override fun seek(position: Long, timeUs: Long) {
        val v = avi?.video ?: return            // noch beim Öffnen: das geht einfach weiter
        begin(reader.stepsForKey(v, v.placeAt(timeUs / 1e6))) { play(reader.key, timeUs) }
    }

    private fun begin(s: Iterator<Need>, after: () -> Unit) { steps = s; need = null; then = after }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = try {
        if (avi == null && steps == null) {
            reader = AviReader(if (input.length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE / 4 else input.length)
            begin(reader.stepsForPlayer()) { opened(reader.avi!!) }
        }
        if (steps != null) step(input, seekPosition) else piece(input, seekPosition)
    } catch (e: UnknownFormat) { throw AviFormatException(e.format) } catch (e: BrokenFile) { throw ParserException.createForMalformedContainer(e.message, e) } catch (e: EOFException) {
        // Zu Ende, obwohl noch etwas kommen müsste. Als Netzfehler würde es der Player immer wieder versuchen
        throw ParserException.createForMalformedContainer("AVI: zu kurz", e)
    }

    private fun step(input: ExtractorInput, p: PositionHolder): Int {
        val n = need ?: steps!!.let { if (it.hasNext()) it.next() else null }.also { need = it }
        if (n == null) { steps = null; then(); return Extractor.RESULT_CONTINUE }
        if (!move(input, n.from, p)) return Extractor.RESULT_SEEK
        val b = ByteArray((n.to - n.from).toInt()); var got = 0
        while (got < b.size) { val k = input.read(b, got, b.size - got); if (k < 0) break; got += k }
        reader.give(n.from, if (got == b.size) b else b.copyOf(got))
        need = null
        return Extractor.RESULT_CONTINUE
    }

    /** Dorthin in der Datei; false = zu weit weg, der Player muss dort neu anfangen zu laden. */
    private fun move(input: ExtractorInput, to: Long, p: PositionHolder): Boolean {
        val d = to - input.position
        if (d in 0..NEAR) { if (d > 0) input.skipFully(d.toInt()); return true }
        p.position = to
        return false
    }

    // ------------------------------------------------------------------------------------------------ Spuren
    private fun opened(a: Avi) {
        val v = a.video
        if (v.kind == null || v.kind == VideoKind.RAW && RawPicture.of(v) == null) throw UnknownFormat(AviFormat.codecName(v.codec))
        val f = Format.Builder().setId(0).setContainerMimeType(MimeTypes.VIDEO_AVI).setFrameRate((1 / v.tick).toFloat()).setWidth(v.width).setHeight(v.height)
        var most = 0
        for (i in 0 until v.count) most = max(most, v.len[i])
        f.setMaxInputSize(min(most, 32 shl 20) + 64)
        if (v.kind == VideoKind.H264) {
            val x = Avc(v, reader.first); val i = x.info; avc = x
            f.setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(i.width).setHeight(i.height)
                .setCodecs(CodecSpecificDataUtil.buildAvcCodecString(i.profileIdc, i.constraintsFlagsAndReservedZero2Bits, i.levelIdc))
                .setPixelWidthHeightRatio(if (v.shape > 0 && i.width > 0) (v.shape * i.height / i.width).toFloat() else i.pixelWidthHeightRatio)
                .setInitializationData(listOfNotNull(x.sps, x.pps).map { Avc.CODE + it })
        } else f.setSampleMimeType(MIME.getValue(v.kind)).setCustomData(v)
        pictures = Feed(out.track(0, C.TRACK_TYPE_VIDEO)).also { it.out.format(f.build()) }

        a.sound?.let { s ->
            cutter = reader.cutter
            sound = Feed(out.track(1, C.TRACK_TYPE_AUDIO)).also { it.out.format(soundFormat(s, cutter)) }
        }
        out.endTracks()
        out.seekMap(Places(v, Math.round(a.length * 1e6)))
        avi = a
        play(0, 0)
    }

    private fun soundFormat(s: SoundTrack, c: SoundCutter?): Format {
        val f = Format.Builder().setId(1).setContainerMimeType(MimeTypes.VIDEO_AVI).setSampleRate(c?.rate ?: s.rate).setChannelCount(c?.channels ?: s.channels)
        when (c?.kind) {
            null -> f.setSampleMimeType(MIME_SILENT).setLabel(AviFormat.soundName(s.tag))      // kann niemand: das Video läuft ohne
            SoundKind.PCM -> f.setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
            SoundKind.MPEG -> f.setSampleMimeType((c as Mpeg).mime).setMaxInputSize(4096).setLabel(AviFormat.soundName(s.tag))
            SoundKind.AC3 -> f.setSampleMimeType(MIME_AC3).setMaxInputSize(3840)
            SoundKind.AAC -> {
                val config = if (s.extra.size >= 2) s.extra else AacUtil.buildAacLcAudioSpecificConfig(s.rate, s.channels)
                f.setSampleMimeType(MimeTypes.AUDIO_AAC).setInitializationData(listOf(config)).setLabel(AviFormat.soundName(s.tag))
                try { AacUtil.parseAudioSpecificConfig(config).let { f.setSampleRate(it.sampleRateHz).setChannelCount(it.channelCount).setCodecs(it.codecs) } } catch (e: ParserException) { }
            }
        }
        return f.build()
    }

    // ------------------------------------------------------------------------------------------------ Bilder und Ton
    /** Ab dem Schlüsselbild `key` weiter; zu sehen und zu hören ist es ab `timeUs`. */
    private fun play(key: Int, timeUs: Long) {
        val s = avi!!.sound
        nextPicture = key; fetching = null
        pictures.start(timeUs); avc?.reset()
        nextSound = 0
        if (s != null && cutter != null) {
            sound!!.start(timeUs); cutter!!.reset()
            // das letzte Stück, das davor anfängt; gepackter Ton braucht einen kleinen Anlauf
            val t = timeUs / 1e6 - if (cutter!!.kind == SoundKind.PCM) 0.0 else 0.15
            var z = s.count
            while (nextSound + 1 < z) { val m = (nextSound + z) ushr 1; if (s.time[m] <= t) nextSound = m else z = m }
        }
    }

    private fun piece(input: ExtractorInput, p: PositionHolder): Int {
        val a = avi!!; val v = a.video; val s = if (cutter != null) a.sound else null
        while (nextPicture < v.count && (v.len[nextPicture] == 0 || v.at[nextPicture] + v.len[nextPicture] > input.end)) nextPicture++   // leerer Platz: das Bild davor bleibt
        while (s != null && nextSound < s.count && (s.len[nextSound] == 0 || s.at[nextSound] + s.len[nextSound] > input.end)) nextSound++
        val more = nextPicture < v.count; val loud = s != null && nextSound < s.count
        if (!more) { avc?.end(::picture); pictures.end() }
        if (!loud) sound?.end()
        if (!more && !loud) return Extractor.RESULT_END_OF_INPUT

        if (more && (!loud || pictureFirst(v, s!!))) {
            val n = nextPicture; val size = v.len[n]
            if (!move(input, v.at[n], p)) return Extractor.RESULT_SEEK
            val own = v.kind != VideoKind.H264
            val b = ByteArray(if (own) size + 4 else size)
            input.readFully(b, 0, size)
            val key = n == 0 || (AviFormat.startsKey(v.kind!!, b, size) ?: v.key[n])
            // Die eigenen Decoder müssen den Platz des Bildes wissen: er steht dahinter
            if (own) { for (i in 0..3) b[size + i] = (n shr 8 * i).toByte(); picture(b, n, key) } else avc!!.put(b, n, key, ::picture)
            nextPicture++
        } else {
            val k = nextSound; val size = s!!.len[k]; val c = cutter!!
            if (!move(input, s.at[k], p)) return Extractor.RESULT_SEEK
            val b = ByteArray(size)
            input.readFully(b, 0, size)
            c.put(k, b) { data, from, n, time -> sound!!.put(data, from, n, Math.round(time * 1e6), true) }
            nextSound++
        }
        return Extractor.RESULT_CONTINUE
    }
    private val ExtractorInput.end get() = if (length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else length

    private fun picture(b: ByteArray, place: Int, key: Boolean) = pictures.put(b, 0, b.size, avi!!.video.timeUs(place), key)

    /** In der Reihenfolge der Datei, außer eine Spur liegt darin weit hinter der anderen: dann abwechselnd ein paar Sekunden von jeder. */
    private fun pictureFirst(v: VideoTrack, s: SoundTrack): Boolean {
        val picture = v.time(nextPicture); val sound = s.time[nextSound]
        if (fetching === pictures) { if (picture < sound + LEAD) return true } else if (fetching != null && sound < picture + LEAD) return false
        fetching = null
        val first = v.at[nextPicture] < s.at[nextSound]
        if (first && picture > sound + LEAD) { fetching = this.sound; return false }
        if (!first && sound > picture + LEAD) { fetching = pictures; return true }
        return first
    }

    /** Hält das letzte Stück einer Spur zurück, bis klar ist, ob noch eins kommt: das allerletzte bekommt ein Zeichen, sonst wartet der Player auf mehr. */
    private class Feed(val out: TrackOutput) {
        private val p = ParsableByteArray()
        private var size = -1; private var timeUs = 0L; private var flags = 0; private var fromUs = 0L

        fun start(us: Long) { fromUs = us; size = -1 }
        fun put(b: ByteArray, from: Int, n: Int, us: Long, key: Boolean) {
            send(0)
            p.reset(b, from + n); p.position = from; size = n; timeUs = us; flags = if (key) C.BUFFER_FLAG_KEY_FRAME else 0
        }
        /** War diese Spur vor der gewünschten Stelle zu Ende, muss der Player trotzdem ein Ende sehen. */
        fun end() { timeUs = max(timeUs, fromUs); send(C.BUFFER_FLAG_LAST_SAMPLE) }
        private fun send(more: Int) {
            if (size < 0) return
            out.sampleData(p, size)
            out.sampleMetadata(timeUs, flags or more, size, 0, null)
            size = -1
        }
    }

    private class Places(private val v: VideoTrack, private val us: Long) : SeekMap {
        private val listed = !v.loose && v.listed
        override fun isSeekable() = true
        override fun getDurationUs() = us
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            var n = v.placeAt(timeUs / 1e6)
            if (listed) while (n > 0 && !(v.key[n] && v.len[n] > 0)) n--
            return SeekMap.SeekPoints(SeekPoint(v.timeUs(n), v.at[n]))
        }
    }

    companion object {
        const val MIME_AC3 = "audio/x-bcc-ac3"
        const val MIME_SILENT = "audio/x-bcc-silent"
        val MIME = mapOf(VideoKind.MPEG4 to "video/x-bcc-mpeg4", VideoKind.JPEG to "video/x-bcc-jpeg", VideoKind.RAW to "video/x-bcc-raw")
        /** So weit überliest er, statt neu anzufangen: jede neue Stelle ist beim NAS eine eigene Anfrage. */
        private const val NEAR = 256L * 1024
        /** Sekunden, die eine Spur der anderen in der Datei voraus sein darf */
        private const val LEAD = 3.0
    }
}

/** AVI selbst lesen, alles andere wie gewohnt. */
@UnstableApi
class AviExtractors(private val rest: ExtractorsFactory = DefaultExtractorsFactory()) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = arrayOf<Extractor>(AviExtractor()) + rest.createExtractors()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        arrayOf<Extractor>(AviExtractor()) + rest.createExtractors(uri, responseHeaders)

    @Deprecated("wie in Media3") @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(on: Boolean) = apply { rest.experimentalSetTextTrackTranscodingEnabled(on) }
    override fun setSubtitleParserFactory(f: SubtitleParser.Factory) = apply { rest.setSubtitleParserFactory(f) }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int) = apply { rest.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs) }
}
