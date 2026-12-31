package de.bcc.fotos.avi

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.container.ParsableNalUnitBitArray
import kotlin.math.max
import kotlin.math.min

/** Ein Stück eines Feldes, ohne es zu kopieren. */
internal class Part(val data: ByteArray, val from: Int, val size: Int)

internal object Jpeg {
    /** Die Tabellen, die jeder kennt; Kameras lassen sie weg. */
    private val DHT: ByteArray = (
        "0000010501010101010100000000000000000102030405060708090a0b" +
        "100002010303020403050504040000017d01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a43" +
        "4445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9ca" +
        "d2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa" +
        "0100030101010101010101010000000000000102030405060708090a0b" +
        "1100020102040403040705040400010277000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a" +
        "434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8" +
        "c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray().let { byteArrayOf(-1, 0xc4.toByte(), ((it.size + 2) shr 8).toByte(), (it.size + 2).toByte()) + it }

    /**
     * Ein vollständiges JPEG aus einem Bild der Datei: mit Tabellen, und bei Bildern in zwei Hälften (jede zweite Zeile) nur die erste
     * Hälfte. null = da ist kein Bild.
     */
    fun whole(b: ByteArray, size: Int = b.size): Part? {
        var i = 0
        while (i + 1 < size && !(b.u8(i) == 0xff && b.u8(i + 1) == 0xd8)) i++
        val from = i; var tables = false
        i += 2
        while (i + 4 < size) {
            if (b.u8(i) != 0xff) { i++; continue }
            val m = b.u8(i + 1)
            if (m == 0xff) { i++; continue }
            if (m == 0xc4) tables = true
            if (m == 0xda) {
                var end = size
                for (k in i + 2 until size - 1) if (b.u8(k) == 0xff && b.u8(k + 1) == 0xd9) { end = k + 2; break }
                if (tables) return Part(b, from, end - from)
                val out = ByteArray(end - from + DHT.size)
                b.copyInto(out, 0, from, i); DHT.copyInto(out, i - from); b.copyInto(out, i - from + DHT.size, i, end)
                return Part(out, 0, out.size)
            }
            i += 2 + (b.u8(i + 2) shl 8 or b.u8(i + 3))
        }
        return null
    }
}

/** Bilder, die gar nicht gepackt sind (oder nur ihre Farben auf je zwei Punkte zusammenlegen). */
internal class RawPicture private constructor(private val v: VideoTrack, private val need: Int, private val paint: RawPicture.(ByteArray, IntArray) -> Unit) {
    /** Schreibt das Bild als 0xAARRGGBB nach `out` (Breite × Höhe); false = es ist unvollständig. */
    fun read(b: ByteArray, size: Int, out: IntArray): Boolean { if (size < need) return false; paint(b, out); return true }

    companion object {
        const val MOST = 4096 * 4096
        private fun c8(x: Int) = if (x < 0) 0 else if (x > 255) 255 else x
        private fun rgb(r: Int, g: Int, b: Int) = 0xff shl 24 or (r shl 16) or (g shl 8) or b
        internal fun yuv(y: Int, u: Int, v: Int): Int {
            val l = 298 * (y - 16) + 128; val a = u - 128; val b = v - 128
            return rgb(c8(l + 409 * b shr 8), c8(l - 100 * a - 208 * b shr 8), c8(l + 516 * a shr 8))
        }

        /** null = diese Art kennt er nicht. */
        fun of(v: VideoTrack): RawPicture? {
            val w = v.width; val h = v.height; val bits = v.bits; val c = v.codec.uppercase()
            if (w <= 0 || h <= 0 || w.toLong() * h > MOST) return null
            if (c in setOf("YUY2", "YUYV", "YUNV", "UYVY", "UYNV", "HDYC")) {
                val y0 = if (c[0] == 'Y') 0 else 1; val row = (w + 1) / 2 * 4
                return RawPicture(v, row * h) { b, out ->
                    for (y in 0 until h) for (x in 0 until w) { val p = y * row + (x shr 1) * 4; out[y * w + x] = yuv(b.u8(p + y0 + (x and 1) * 2), b.u8(p + 1 - y0), b.u8(p + 3 - y0)) }
                }
            }
            if (c in setOf("I420", "IYUV", "YV12")) {
                val cw = (w + 1) / 2; val one = w * h; val two = one + cw * ((h + 1) / 2)
                val (pu, pv) = if (c == "YV12") two to one else one to two
                return RawPicture(v, two + cw * ((h + 1) / 2)) { b, out ->
                    for (y in 0 until h) for (x in 0 until w) { val p = (y shr 1) * cw + (x shr 1); out[y * w + x] = yuv(b.u8(y * w + x), b.u8(pu + p), b.u8(pv + p)) }
                }
            }
            if (c in setOf("Y800", "Y8  ", "GREY")) return RawPicture(v, w * h) { b, out -> for (i in 0 until w * h) { val g = b.u8(i); out[i] = rgb(g, g, g) } }
            if (bits !in setOf(8, 16, 24, 32)) return null
            val row = (w * bits + 31 shr 5) * 4
            // Bei 16 Bit steht manchmal dabei, welche davon rot, grün und blau sind
            val own = v.codec[0] == '\u0003' && v.extra.size >= 12
            val masks = if (own) IntArray(3) { v.extra.i32(4 * it) } else intArrayOf(0x7c00, 0x3e0, 0x1f)
            val low = IntArray(3) { if (masks[it] == 0) 0 else masks[it].countTrailingZeroBits() }; val top = IntArray(3) { max(1, masks[it] ushr low[it]) }
            val colours = IntArray(256) { i -> if (4 * i + 2 < v.palette.size) rgb(v.palette.u8(4 * i + 2), v.palette.u8(4 * i + 1), v.palette.u8(4 * i)) else rgb(0, 0, 0) }
            return RawPicture(v, row * h) { b, out ->
                for (y in 0 until h) {
                    val from = (if (v.upright) y else h - 1 - y) * row; val to = y * w     // die unterste Zeile kommt meist zuerst
                    when (bits) {
                        8 -> for (x in 0 until w) out[to + x] = colours[b.u8(from + x)]
                        16 -> for (x in 0 until w) {
                            val q = b.u16(from + 2 * x)
                            fun part(k: Int) = ((q and masks[k] ushr low[k]) * 255 + top[k] / 2) / top[k]
                            out[to + x] = rgb(part(0), part(1), part(2))
                        }
                        else -> for (x in 0 until w) { val p = from + x * bits / 8; out[to + x] = rgb(b.u8(p + 2), b.u8(p + 1), b.u8(p)) }
                    }
                }
            }
        }
    }
}

/**
 * H.264 aus einer AVI-Datei, so wie der Decoder des Handys es braucht: mit Startzeichen, und jedes Bild mit der Zeit, zu der es zu
 * sehen ist. In der Datei steht nur die Reihenfolge, und Bilder, die ein späteres brauchen, stehen hinter ihm.
 */
@OptIn(UnstableApi::class)
internal class Avc(v: VideoTrack, first: ByteArray) {
    val sps: ByteArray; val pps: ByteArray?
    val info: NalUnitUtil.SpsData
    /** So viele Bytes sagen vor jedem Teil, wie lang er ist; 0 = Startzeichen trennen sie. */
    private val lengths: Int
    /** So viele Bilder können höchstens auf ein späteres warten. */
    private val depth: Int

    init {
        val x = v.extra; val lists = ArrayList<ByteArray>()
        if (x.size > 8 && x[0].toInt() == 1) {
            var i = 5
            for (mask in intArrayOf(31, 255)) {
                if (i >= x.size) break
                var n = x.u8(i++) and mask
                while (n-- > 0 && i + 2 <= x.size) { val len = x.u8(i) shl 8 or x.u8(i + 1); if (i + 2 + len > x.size) break; lists += x.copyOfRange(i + 2, i + 2 + len); i += 2 + len }
            }
            lengths = if (starts(first)) 0 else (x.u8(4) and 3) + 1
        } else lengths = 0
        if (lengths == 0) for (b in listOf(first, x)) for ((i, e) in parts(b)) lists += b.copyOfRange(i, e)
        sps = lists.firstOrNull { it.size > 4 && it[0].toInt() and 31 == 7 } ?: throw UnknownFormat("H.264")
        pps = lists.firstOrNull { it.size > 1 && it[0].toInt() and 31 == 8 }
        info = try { NalUnitUtil.parseSpsNalUnit(sps, 0, sps.size) } catch (e: RuntimeException) { throw UnknownFormat("H.264") }
        depth = if (info.picOrderCountType == 0) info.maxNumReorderFrames.coerceIn(0, 16) else 0
    }

    private class Picture(val data: ByteArray, val key: Boolean, val order: Int) { var place = -1 }
    /** In der Reihenfolge der Datei, bis ihre Zeit feststeht. */
    private val held = ArrayDeque<Picture>()
    /** Noch nicht drangekommen. */
    private val coming = ArrayList<Picture>()
    /** Die Plätze dieser Bilder: das nächste, das drankommt, bekommt den ersten. */
    private val places = ArrayDeque<Int>()
    private var high = 0; private var low = 0

    fun reset() { held.clear(); coming.clear(); places.clear(); high = 0; low = 0 }

    /** Das Bild am Platz `place`. Fertige gehen in der Reihenfolge der Datei an [on], mit dem Platz, zu dem sie zu sehen sind. */
    fun put(b: ByteArray, place: Int, marked: Boolean, on: (data: ByteArray, place: Int, key: Boolean) -> Unit) {
        val data = coded(b)
        val slice = parts(data).firstOrNull { (i, e) -> e > i && data[i].toInt() and 31 in setOf(1, 5) }
        val whole = slice != null && data[slice.first].toInt() and 31 == 5
        if (whole) { while (coming.isNotEmpty()) next(); high = 0; low = 0 }          // hier fängt alles neu an
        val p = Picture(data, whole || marked, if (slice == null || depth == 0) 0 else orderOf(data, slice.first, slice.second, whole))
        held += p; coming += p; places += place
        while (coming.size > depth) next()
        while (held.isNotEmpty() && held.first().place >= 0) held.removeFirst().let { on(it.data, it.place, it.key) }
    }

    /** Es kommt keins mehr. */
    fun end(on: (data: ByteArray, place: Int, key: Boolean) -> Unit) {
        while (coming.isNotEmpty()) next()
        while (held.isNotEmpty()) held.removeFirst().let { on(it.data, it.place, it.key) }
    }

    private fun next() { val p = coming.minBy { it.order }; coming.remove(p); p.place = places.removeFirst() }

    /** Die Nummer in der Reihenfolge des Zeigens („picture order count“, H.264 Abschnitt 8.2.1.1). */
    private fun orderOf(b: ByteArray, from: Int, to: Int, whole: Boolean): Int = try {
        val r = ParsableNalUnitBitArray(b, from, min(to, from + 64))
        r.skipBits(1); val used = r.readBits(2) != 0; r.skipBits(5)
        r.readUnsignedExpGolombCodedInt(); r.readUnsignedExpGolombCodedInt(); r.readUnsignedExpGolombCodedInt()
        if (info.separateColorPlaneFlag) r.skipBits(2)
        r.skipBits(info.frameNumLength)
        if (!info.frameMbsOnlyFlag && r.readBit()) r.skipBits(1)
        if (whole) r.readUnsignedExpGolombCodedInt()
        val l = r.readBits(info.picOrderCntLsbLength); val most = 1 shl info.picOrderCntLsbLength
        val h = if (l < low && low - l >= most / 2) high + most else if (l > low && l - low > most / 2) high - most else high
        if (used) { high = h; low = l }
        h + l
    } catch (e: RuntimeException) { high + low }

    /** Das Bild mit Startzeichen statt Längen. */
    fun coded(b: ByteArray): ByteArray {
        if (lengths == 0) return b
        val out = java.io.ByteArrayOutputStream(b.size + 16)
        var i = 0
        while (i + lengths < b.size) {
            var n = 0
            repeat(lengths) { n = n shl 8 or b.u8(i++) }
            if (n <= 0 || n > b.size - i) break
            out.write(CODE); out.write(b, i, n)
            i += n
        }
        return out.toByteArray()
    }

    companion object {
        val CODE = byteArrayOf(0, 0, 0, 1)
        private fun starts(b: ByteArray) = b.size > 3 && b[0].toInt() == 0 && b[1].toInt() == 0 && (b[2].toInt() == 1 || b[2].toInt() == 0 && b[3].toInt() == 1)
        /** Die Teile zwischen den Startzeichen: erstes Byte und das hinter dem letzten. */
        fun parts(b: ByteArray): List<Pair<Int, Int>> {
            val out = ArrayList<Pair<Int, Int>>(); var i = 0; var open = -1
            while (i + 3 < b.size) {
                if (b[i + 2].toInt() > 1) { i += 3; continue }
                if (b[i].toInt() != 0 || b[i + 1].toInt() != 0 || b[i + 2].toInt() != 1) { i++; continue }
                if (open >= 0) out += open to if (i > 0 && b[i - 1].toInt() == 0) i - 1 else i
                open = i + 3; i += 3
            }
            if (open >= 0) out += open to b.size
            return out
        }
    }
}
