package de.bcc.fotos.avi

import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * AVI files: what is in them and where every frame and every piece of sound lies. Android hardly knows this format, so the
 * app brings its own reader (the same as on the NAS website, `video/avi.ts`).
 *
 * The reader only says which bytes it needs next ([Need]); the caller has to get them. So it works for the
 * player, which only reads forwards and has to be made to jump ([AviExtractor]), just as for previews ([AviStill]).
 */
class Need(val from: Long, val to: Long)

/** Nobody can show the video format here; [format] is its name for the message. */
class UnknownFormat(val format: String) : IOException("Videoformat $format")

/** Not an AVI file, or too broken to find anything in it. */
class BrokenFile(why: String) : IOException("AVI: $why")

/** The pieces of a track in the order of the file. */
open class Pieces {
    var at = LongArray(256); var len = IntArray(256); var key = BooleanArray(256); var count = 0
    /** Is there anything in it at all? Empty slots alone are not a video. */
    val empty: Boolean get() = (0 until count).none { len[it] > 0 }
    fun add(at: Long, len: Int, key: Boolean) {
        if (count == this.at.size) { this.at = this.at.copyOf(count * 2); this.len = this.len.copyOf(count * 2); this.key = this.key.copyOf(count * 2) }
        this.at[count] = at; this.len[count] = len; this.key[count++] = key
    }
    fun take(o: Pieces) { at = o.at; len = o.len; key = o.key; count = o.count }
}

enum class VideoKind { MPEG4, JPEG, H264, RAW }

class VideoTrack(
    val kind: VideoKind?,                       // null: nothing here can show that
    val codec: String, val width: Int, val height: Int,
    /** the top line comes first in the file (otherwise the bottom one) */
    val upright: Boolean, val bits: Int, val extra: ByteArray, val palette: ByteArray,
    /** Width : height, how it should look; 0 = is not given */
    val shape: Double,
    /** Seconds per frame and number of empty slots before the first */
    val tick: Double, val start: Long,
    /** This many frames it should be according to the header of the file (0 = is not given). */
    val told: Long,
) : Pieces() {
    /** Every frame has a fixed slot: seconds at which it is its turn. */
    fun time(n: Int) = (start + n) * tick
    fun timeUs(n: Int) = Math.round(time(n) * 1e6)
    /** The slot whose frame can be seen at this time (at empty slots the frame before stays). */
    fun placeAt(seconds: Double): Int {
        var n = floor(seconds / tick - start + 1e-6).coerceIn(0.0, max(0, count - 1).toDouble()).toInt()
        while (n > 0 && len[n] == 0) n--
        return n
    }
    /** Does none of the frames need another one? */
    val loose: Boolean get() = kind == VideoKind.JPEG || kind == VideoKind.RAW
}

class SoundTrack(val tag: Int, val channels: Int, val rate: Int, val perSecond: Long, val align: Int, val bits: Int, val extra: ByteArray) : Pieces() {
    /** when every piece starts, in seconds */
    var time = DoubleArray(0)
}

class Avi(val video: VideoTrack, val sound: SoundTrack?) {
    /** Length in seconds */
    val length: Double get() {
        val pictures = video.time(video.count)
        val s = sound ?: return pictures
        val last = s.time[s.count - 1] + if (s.perSecond > 0) s.len[s.count - 1] / s.perSecond.toDouble() else 0.0
        return if (last < pictures * 1.5 + 5) max(pictures, last) else pictures
    }
}

internal fun ByteArray.u8(i: Int) = this[i].toInt() and 255
internal fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
internal fun ByteArray.i16(i: Int) = u16(i).toShort().toInt()
internal fun ByteArray.i32(i: Int) = u16(i) or (u16(i + 2) shl 16)
internal fun ByteArray.u32(i: Int) = i32(i).toLong() and 0xffffffffL
private fun ByteArray.u64(i: Int) = u32(i) or (u32(i + 4) shl 32)
private fun ByteArray.name(i: Int) = String(CharArray(4) { u8(i + it).toChar() })

object AviFormat {
    fun isAvi(name: String, mime: String?) = name.substringAfterLast('.', "").lowercase() in setOf("avi", "divx") ||
        mime != null && Regex("video/(x-msvideo|avi|msvideo|vnd\\.avi|x-avi|divx)").matches(mime.lowercase())

    /** The first bytes say it for certain, no matter what the file is called. */
    fun startsAsAvi(b: ByteArray) = b.size >= 12 && b.name(0) == "RIFF" && b.name(8).startsWith("AVI")

    /** The many programs of that time gave names of their own to the same few formats. */
    private val MPEG4 = ("FMP4 DIVX DX50 XVID MP4S M4S2 DIV1 BLZ0 MP4V UMP4 WV1F SEDG RMP4 3IV2 3IVX WAWV FFDS FVFW DCOD MVXM PM4V SMP4 DXGM VIDM M4T3 GEOX HDX4 " +
        "DM4V DMK2 DYM4 DIGI EPHV EM4A M4CC SN40 VSPX ULDX GEOV SIPP SM4V XVIX DREX QMP4 PLV1 GLV4 GMP4 MNM4 GTM4").split(' ').toSet()
    private val JPEG = "MJPG JPEG JPGL IJPG DMB1 AVRN AVDJ ACDV QIVG CJPG LJPG AVI1 MJPA SLMJ".split(' ').toSet()
    private val H264 = "H264 X264 AVC1 DAVC SMV2 VSSH Q264 V264 GAVC UMSV".split(' ').toSet()
    private val RAW = setOf("RGB ", "DIB ", "RAW ", "YUY2", "YUYV", "YUNV", "UYVY", "UYNV", "HDYC", "I420", "IYUV", "YV12", "Y800", "Y8  ", "GREY")
    private val NAMES = listOf(
        "DIV[3-6]|MP4[123]|AP41|COL[01]|MPG[34]|DVX3|3IVD" to "DivX 3", "DV[A-Z0-9]{2}|CDV.|SL25" to "DV", "IV[0-9]{2}|RT21" to "Indeo", "CVID" to "Cinepak",
        "WMV.|WVC1|WMVA|WVP2" to "Windows Media", "MPG[12]|MPEG|M[12]V1|PIM[12]|VCR2" to "MPEG-2", "CRAM|MSVC|WHAM|MRLE|RLE " to "Microsoft Video",
        "H263|U263|S263|FLV1|I263|M263|L263|VIVO" to "H.263", "HEVC|H265|X265|HVC1" to "H.265", "TSCC|TSC2" to "TechSmith", "FPS1" to "Fraps",
        "HFYU|FFVH|LAGS|FFV1|ULRG|ULY." to "Huffyuv",
    ).map { (r, n) -> Regex(r) to n }

    fun codecName(codec: String): String =
        NAMES.firstOrNull { it.first.matches(codec.uppercase()) }?.second ?: codec.filter { it in '!'..'~' }.ifEmpty { "?" }

    /** The names of the sound formats, for the message "ohne Ton". */
    fun soundName(tag: Int) = when (tag) {
        0x55, 0x50 -> "MP3"; 0x2000 -> "AC-3"; 0x2001 -> "DTS"; 0x160, 0x161, 0x162 -> "Windows Media"; 0xff, 0x1600, 0x706d -> "AAC"
        0x674f, 0x6750, 0x6751, 0x676f, 0x6770, 0x6771, 0x566f -> "Vorbis"; 0x75 -> "VoxWare"; 0x31 -> "GSM"; 0x42 -> "G.723"; 0x130 -> "ACELP"; 0x401 -> "Indeo Audio"; 0x61, 0x62 -> "Duck"
        else -> "0x" + tag.toString(16)
    }

    internal fun kindOf(codec: String): VideoKind? {
        val c = codec.uppercase()
        return when {
            c in MPEG4 -> VideoKind.MPEG4
            c in JPEG -> VideoKind.JPEG
            c in H264 -> VideoKind.H264
            c in RAW || codec == "\u0000\u0000\u0000\u0000" || codec == "\u0003\u0000\u0000\u0000" -> VideoKind.RAW
            else -> null
        }
    }

    /** Some files name a format that nobody knows: look at the first frame. */
    internal fun kindFrom(b: ByteArray): VideoKind? {
        if (b.size < 5) return null
        if (b.u8(0) == 0xff && b.u8(1) == 0xd8) return VideoKind.JPEG
        val i = if (b.u8(0) == 0 && b.u8(1) == 0) { if (b.u8(2) == 1) 3 else if (b.u8(2) == 0 && b.u8(3) == 1) 4 else 0 } else 0
        if (i == 0) return null
        return when (b.u8(i)) {
            0x00, 0x20, 0xb0, 0xb3, 0xb5, 0xb6 -> VideoKind.MPEG4
            0x67, 0x47, 0x27, 0x68, 0x65, 0x45, 0x25, 0x09, 0x06 -> VideoKind.H264
            else -> null
        }
    }

    /** Does a frame start here that needs no other? null = cannot be said. */
    fun startsKey(kind: VideoKind, b: ByteArray, size: Int = b.size): Boolean? {
        if (kind == VideoKind.JPEG || kind == VideoKind.RAW) return size > 0
        for (i in 0 until size - 4) {
            if (b[i].toInt() != 0 || b[i + 1].toInt() != 0 || b[i + 2].toInt() != 1) continue
            // Some programs fill empty slots with a frame of only a few bytes ("like the one before") that also passes itself off as a whole one
            if (kind == VideoKind.MPEG4) { if (b.u8(i + 3) == 0xb6) return b.u8(i + 4) shr 6 == 0 && size - i >= 12 }
            else { val t = b.u8(i + 3) and 31; if (t == 5 || t == 7) return true; if (t == 1) return false }
        }
        if (kind == VideoKind.H264 && size > 4 && b[0].toInt() == 0) {          // with lengths in front instead of start codes
            val t = b.u8(4) and 31
            if (t == 5 || t == 7) return true
            if (t == 1) return false
        }
        return null
    }

    /** "01wb" -> 1; -1 = not a piece of a track */
    internal fun streamOf(b: ByteArray, i: Int): Int {
        val a = b[i] - 48; val c = b[i + 1] - 48
        if (a !in 0..9 || c !in 0..9) return -1
        val x = b.u8(i + 2).toChar(); val y = b.u8(i + 3).toChar()
        return if (x == 'd' && y > ' ' || x == 'w' && y == 'b' || x == 'i' && y == 'v' || x == 's' && y == 'b') a * 10 + c else -1
    }
}

private class Head {
    var kind = ""; var handler = ""; var start = 0L; var tick = 0.0; var unit = 0L; var told = 0L; var format = ByteArray(0); var index: ByteArray? = null; var shape = 0.0
    /** The video format, as far as the header gives it away. */
    val video: VideoKind? get() = if (kind != "vids") null else AviFormat.kindOf(if (format.size >= 20) format.name(16) else handler) ?: AviFormat.kindOf(handler)
}

/**
 * Reads header and index of an AVI file. [steps] names one after the other the places it needs; the caller puts the bytes there with
 * [give] and goes on. After that the result is in [avi].
 */
class AviReader(private val size: Long) {
    var avi: Avi? = null; private set
    /** After [stepsForPlayer]: the sound (null = none, or this format stays silent) and for H.264 the first frame. */
    internal var cutter: SoundCutter? = null; private set
    internal var first = ByteArray(0); private set

    private var have = ByteArray(0); private var haveAt = 0L
    /** The start of the frames is kept: checking the index (at the end of the file) then does not have to come here once more. */
    private var start = ByteArray(0); private var startAt = 0L
    /** Bytes from `at`: as many as wanted, fewer only at the end of the file. */
    fun give(at: Long, b: ByteArray) { have = b; haveAt = at }

    private suspend fun SequenceScope<Need>.read(from: Long, until: Long): ByteArray {
        val to = min(until, size)
        if (from >= to || from < 0) return ByteArray(0)
        if (from >= startAt && to <= startAt + start.size) return start.copyOfRange((from - startAt).toInt(), (to - startAt).toInt())
        if (to - from > MOST) throw BrokenFile("zu großes Stück")
        val end = haveAt + have.size
        if (from < haveAt || to > end) {
            // It often has the start already: only get the rest, otherwise the player would have to jump back for a few bytes
            val old = if (from in haveAt until end) have.copyOfRange((from - haveAt).toInt(), have.size) else ByteArray(0)
            val next = from + old.size
            yield(Need(next, to))
            if (next != haveAt) throw BrokenFile("falsches Stück")
            if (old.isNotEmpty()) { have = old + have; haveAt = from }
        }
        return have.copyOfRange((from - haveAt).toInt(), min(to - haveAt, have.size.toLong()).toInt())
    }

    /** Everything: header, index (or go through the whole file if there is none). Throws [UnknownFormat] or IOException. */
    fun steps(): Iterator<Need> = iterator { avi = open(false) }

    /** Plus the first sound (is what the header says really in it?) and for H.264 the first frame (often only that says what the decoder must know). */
    internal fun stepsForPlayer(): Iterator<Need> = iterator {
        val a = open(false); val v = a.video; val s = a.sound
        if (v.kind == VideoKind.H264) {
            val n = (0 until v.count).firstOrNull { v.len[it] > 0 } ?: throw BrokenFile("keine Bilder")
            first = read(v.at[n], v.at[n] + v.len[n])
        }
        val c = if (s != null) SoundCutter.of(s) else null
        if (c != null && s != null) {
            var found = !c.unsure; var k = 0; var tries = 0
            while (!found && k < s.count && tries < 12) {
                if (s.len[k] > 0) { tries++; c.put(k, read(s.at[k], s.at[k] + s.len[k])) { _, _, _, _ -> found = true } }
                k++
            }
            c.reset()
            if (found) cutter = c
        }
        avi = a
    }

    /** Only the start of the file, enough for a preview: the key frames of the first few MB. */
    fun stepsForStill(): Iterator<Need> = iterator { avi = open(true) }

    private fun chunks(b: ByteArray, from: Int, to: Int, list: String, on: (String, Int, Int, String, Boolean) -> Unit) {
        var i = from
        while (i + 8 <= to) {
            val id = b.name(i); val end = min(to.toLong(), i + 8 + b.u32(i + 4)).toInt()
            if (id == "LIST" && i + 12 <= to) { val kind = b.name(i + 8); on(id, i + 12, end, kind, true); chunks(b, i + 12, end, kind, on) }
            else on(id, i + 8, end, list, false)
            i = end + ((end - i) and 1)
        }
    }

    private fun heads(b: ByteArray): List<Head> {
        val all = ArrayList<Head>()
        var perPicture = 0.0
        chunks(b, 0, b.size, "hdrl") { id, from, to, list, start ->
            val h = all.lastOrNull(); val n = to - from
            when {
                start -> if (list == "strl") all += Head()
                id == "avih" && n >= 4 -> perPicture = b.u32(from) / 1e6
                h == null || list != "strl" -> {}
                id == "strh" && n >= 48 -> {
                    val scale = b.u32(from + 20); val rate = b.u32(from + 24)
                    h.kind = b.name(from); h.handler = b.name(from + 4); h.unit = b.u32(from + 44)
                    h.tick = if (scale > 0 && rate > 0) scale.toDouble() / rate else 0.0
                    if (h.kind == "vids" && (h.tick < 1.0 / 1000 || h.tick > 60)) h.tick = if (perPicture > 0) perPicture else 1.0 / 25
                    h.start = b.u32(from + 28); h.told = b.u32(from + 32)
                    if (h.start * h.tick > 3600) h.start = 0            // Unsinn
                }
                id == "strf" -> h.format = b.copyOfRange(from, max(from, to))
                id == "indx" -> h.index = b.copyOfRange(from, max(from, to))
                id == "vprp" && n >= 32 -> {
                    val a = b.u32(from + 20); val high = a and 0xffff
                    val shape = if (high > 0) (a shr 16).toDouble() / high else 0.0
                    if (shape > 0.3 && shape < 4) h.shape = shape
                }
            }
        }
        return all
    }

    /** Index of the newer files (OpenDML, also above 2 GB): one list per track, spread over the file in several parts. */
    private suspend fun SequenceScope<Need>.fromLists(b: ByteArray, out: Pieces) {
        fun list(b: ByteArray) {
            if (b.size < 24 || b[3].toInt() != 1) return
            val step = 4 * max(2, b.u16(0)); val base = b.u64(12)
            for (i in 0 until min(b.u32(4), ((b.size - 24) / step).toLong()).toInt()) {
                val len = b.u32(24 + i * step + 4); val at = base + b.u32(24 + i * step)
                if (at in 0 until size) out.add(at, (len and 0x7fffffff).toInt(), len < 0x80000000L)
            }
        }
        if (b.size < 24) return
        if (b[3].toInt() == 1) { list(b); return }
        for (i in 0 until min(b.u32(4), ((b.size - 24) / 16).toLong()).toInt()) {
            val at = b.u64(24 + 16 * i); val len = b.u32(24 + 16 * i + 8)
            if (at > 0 && len > 8 && at < size) { val part = read(at, at + len); if (part.size > 8) list(part.copyOfRange(8, part.size)) }
        }
    }

    /** The single index at the end of the older files. Its positions count from the start of the frames or of the file. */
    private suspend fun SequenceScope<Need>.fromIndex(at: Long, to: Long, movie: Long, tracks: List<Pieces>): Boolean {
        val b = read(at, to)
        val entries = 0..b.size - 16 step 16
        val real = { e: Int -> tracks.getOrNull(AviFormat.streamOf(b, e)) != null && b.u32(e + 12) > 0 }
        val one = entries.firstOrNull(real) ?: return false; val last = entries.last(real)
        val first = read(movie + 4, movie + 12)
        val bases = ArrayList<Long>().apply { add(movie); add(0); if (first.size >= 8 && AviFormat.streamOf(first, 0) >= 0) add(movie + 4 - b.u32(one + 8)) }
        for (base in bases) {
            var right = true
            // the last piece lies right before the index, and if something was cut out anywhere, it is no longer right
            for (e in listOf(last, one)) {
                val p = base + b.u32(e + 8); val h = read(p, p + 8)
                if (h.size < 8 || AviFormat.streamOf(h, 0) != AviFormat.streamOf(b, e)) { right = false; break }
            }
            if (!right) continue
            for (e in entries) {
                val t = tracks.getOrNull(AviFormat.streamOf(b, e)) ?: continue
                val place = base + b.u32(e + 8) + 8
                if (place in 0..size) t.add(place, b.u32(e + 12).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), b[e + 4].toInt() and 16 != 0)
            }
            return true
        }
        return false
    }

    /** No index (cancelled recording) or a wrong one: go through the whole file. [still]: only the start, see [stepsForStill]. */
    private suspend fun SequenceScope<Need>.fromPieces(movies: List<LongArray>, tracks: List<Pieces>, heads: List<Head>, still: Boolean) {
        val kinds = heads.map { it.video }
        var lost = 0; var keys = 0
        for ((from, to) in movies) {
            var i = from + 4
            while (i + 8 <= to) {
                if (still && (keys > 0 && i > BLOCK || i > STILL_MOST)) return
                val h = read(i, i + 8 + 256)
                if (h.size < 8) return
                val n = h.u32(4); val id = h.name(0); val t = AviFormat.streamOf(h, 0)
                if (id == "LIST" || id == "RIFF") { i += 12; continue }         // "rec " around pieces that belong together
                if (t >= 0 && i + 8 + n <= size) {
                    val kind = kinds.getOrNull(t); val head = h.copyOfRange(8, min(h.size.toLong(), 8 + n).toInt())
                    val key = if (kind != null) AviFormat.startsKey(kind, head) ?: false else true
                    if (n <= Int.MAX_VALUE) tracks.getOrNull(t)?.add(i + 8, n.toInt(), key)
                    if (key && n > 0 && heads.getOrNull(t)?.kind == "vids") keys++      // an unknown format: one is enough for the answer
                } else if (t >= 0 || !OTHER.matches(id) || i + 8 + n > size) {  // it is broken here: look for the next piece
                    if (still && ++lost > 1 shl 16) return
                    i++; continue
                }
                i += 8 + n + (n and 1)
            }
        }
    }

    /** Do the lists point to pieces at all? (Some programs cut files without correcting them.) */
    private suspend fun SequenceScope<Need>.places(tracks: List<Pieces>, heads: List<Head>): Boolean {
        for ((i, t) in tracks.withIndex()) {
            if (heads[i].kind != "vids" || t.count == 0) continue
            for (k in listOf(t.count - 1, 0)) {
                val h = read(t.at[k] - 8, t.at[k])
                if (h.size < 8 || AviFormat.streamOf(h, 0) != i) return false
            }
        }
        return true
    }

    private suspend fun SequenceScope<Need>.open(still: Boolean): Avi {
        if (!AviFormat.startsAsAvi(read(0, 12))) throw BrokenFile("keine AVI-Datei")
        var heads = emptyList<Head>(); var index: LongArray? = null
        val movies = ArrayList<LongArray>()
        var at = 0L
        while (at + 12 <= size) {
            val h = read(at, at + 12)
            if (h.size < 12) break
            val id = h.name(0); val n = h.u32(4); val kind = h.name(8); val end = min(size, at + 8 + n)
            if (id == "RIFF") { at += 12; continue }
            if (id == "LIST" && kind == "hdrl" && heads.isEmpty()) heads = heads(read(at + 12, min(end, at + 8 * BLOCK)))
            else if (id == "LIST" && kind == "movi") {
                if (movies.isEmpty()) { startAt = at + 8; start = read(at + 8, at + 8 + 1024) }
                movies += longArrayOf(at + 8, if (n > 4) end else size)         // no length: the recording broke off
                if (n <= 4 || still || heads.any { it.index != null }) break    // the lists say everything
            } else if (id == "idx1" && index == null) index = longArrayOf(at + 8, end)
            else if (!id.all { it in ' '..'~' }) break
            at += 8 + n + (n and 1)
        }
        fun fresh() = heads.map { Pieces() }
        var tracks = fresh()
        fun some() = tracks.indices.any { heads[it].kind == "vids" && tracks[it].count > 0 }
        val all = movies.ifEmpty { listOf(longArrayOf(8, size)) }
        if (still) fromPieces(all, tracks, heads, true)
        else {
            for ((i, h) in heads.withIndex()) h.index?.let { fromLists(it, tracks[i]) }
            if (some() && !places(tracks, heads)) tracks = fresh()
            val x = index
            if (!some() && x != null && movies.isNotEmpty()) { tracks = fresh(); fromIndex(x[0], x[1], movies[0][0], tracks) }
            if (!some()) { tracks = fresh(); fromPieces(all, tracks, heads, false) }
        }

        var video: VideoTrack? = null; var sound: SoundTrack? = null
        for ((i, h) in heads.withIndex()) {
            val f = h.format; val t = tracks[i]
            if (h.kind == "vids" && video == null && !t.empty && f.size >= 40) video = videoTrack(h, f, t)
            else if (h.kind == "auds" && sound == null && t.count > 0 && f.size >= 14) sound = soundTrack(h, f, t)
        }
        return Avi(video ?: throw BrokenFile("keine Bilder"), sound)
    }

    private suspend fun SequenceScope<Need>.videoTrack(h: Head, f: ByteArray, t: Pieces): VideoTrack {
        var codec = f.name(16); var kind = AviFormat.kindOf(codec)
        if (kind == null && AviFormat.kindOf(h.handler) != null) { kind = AviFormat.kindOf(h.handler); if (!codec.all { it in ' '..'~' }) codec = h.handler }
        if (kind == null || kind == VideoKind.RAW) {
            val k = (0 until t.count).firstOrNull { t.len[it] > 0 }
            val seen = if (k == null) null else AviFormat.kindFrom(read(t.at[k], t.at[k] + 8))
            if (seen != null && (kind == null || seen == VideoKind.JPEG)) kind = seen
        }
        val bits = f.u16(14)
        val colours = if (bits <= 8) min(256L, f.u32(32).let { if (it > 0) it else 1L shl bits }).toInt() * 4 else 0
        val head = min(f.size.toLong(), max(40L, f.u32(0))).toInt()
        return VideoTrack(
            kind, codec, abs(f.i32(4)), abs(f.i32(8)), f.i32(8) < 0, bits,
            f.copyOfRange(min(f.size, if (bits <= 8) 40 + colours else 40), f.size), f.copyOfRange(head, min(f.size, head + colours)), h.shape, h.tick, h.start, h.told,
        ).apply { take(t) }
    }

    private fun soundTrack(h: Head, f: ByteArray, t: Pieces): SoundTrack {
        val align = f.u16(12); val perSecond = f.u32(8)
        val extra = if (f.size > 18) f.copyOfRange(18, min(f.size, 18 + f.u16(16))) else ByteArray(0)
        var tag = f.u16(0)
        if (tag == 0xfffe && extra.size >= 8) tag = extra.u16(6)
        // When every piece starts: counted in bytes, or every piece (every block) is a step
        var unit = h.unit; var tick = h.tick
        if (unit > 0 && align > 0 && unit != align.toLong() && tag != 0x55) unit = align.toLong()
        if (tick <= 0 || unit > 0 && perSecond > 0 && abs(unit / tick / perSecond - 1) > 0.5) { unit = 1; tick = 1.0 / (if (perSecond > 0) perSecond else 16000) }
        return SoundTrack(tag, max(1, f.u16(2)), f.i32(4), perSecond, align, if (f.size >= 16) f.u16(14) else 0, extra).apply {
            take(t)
            time = DoubleArray(count)
            var sum = h.start.toDouble()
            for (k in 0 until count) {
                time[k] = sum * tick
                sum += if (unit > 0) len[k] / unit.toDouble() else if (align > 0) ceil(len[k] / align.toDouble()) else 1.0
            }
        }
    }

    /**
     * The last frame at or before `n` that needs no other. The index often says it, the frame itself for certain.
     * The result is in [key] afterwards.
     */
    fun stepsForKey(v: VideoTrack, n: Int): Iterator<Need> = iterator { key = keyBefore(v, n) }
    var key = 0; private set

    private suspend fun SequenceScope<Need>.keyBefore(v: VideoTrack, n: Int): Int {
        val kind = v.kind
        if (kind == null || v.loose) return n
        val listed = v.listed
        var i = n; var looked = 0
        while (i > 0 && looked < 4000) {
            if (!(listed && !v.key[i]) && v.len[i] > 0) {
                looked++
                val at = v.at[i]; val end = at + min(512, v.len[i])
                if (!listed && (at < haveAt || end > haveAt + have.size)) read(max(0, end - (256 shl 10)), end)      // backwards, in larger bites
                if (AviFormat.startsKey(kind, read(at, end)) ?: v.key[i]) return i
            }
            i--
        }
        return 0
    }

    companion object {
        /** The encrypted store works in pieces of 4 MB. */
        const val BLOCK = 4L * 1024 * 1024
        /** The index of a film has a few MB; more in one piece is a broken file. */
        private const val MOST = 48L * 1024 * 1024
        private const val STILL_MOST = 64L * 1024 * 1024
        private val OTHER = Regex("ix\\d\\d|\\d\\d..|JUNK|idx1")
    }
}

/** Does the index say which frames need no other? (In some files it is set for all or for none.) */
val VideoTrack.listed: Boolean get() { var marked = 0; for (i in 0 until count) if (key[i]) marked++; return marked in 1 until count }
