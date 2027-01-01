package de.bcc.fotos.avi

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.MpegAudioUtil
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** How the sound arrives at the player: as finished numbers with 16 bits, or still packed. */
internal enum class SoundKind { PCM, MPEG, AC3, AAC }

/**
 * Takes the sound of an AVI file apart into frames as the player needs them (in the file the pieces are cut anywhere).
 * The simple formats of the cameras become numbers right here. Every phone can do MP3 and AAC, our own decoder AC-3.
 */
internal abstract class SoundCutter(protected val s: SoundTrack, val kind: SoundKind) {
    var rate = s.rate; protected set
    var channels = s.channels; protected set
    /** Only a look into the sound shows whether it really is this format. */
    open val unsure = false
    private var rest = ByteArray(0)
    private var at = Double.NaN

    /** The next piece comes from somewhere else. */
    fun reset() { rest = ByteArray(0); at = Double.NaN }

    /** The piece `k` of the file. Every complete frame goes to [on], with the time in seconds; the rest waits for the next piece. */
    fun put(k: Int, b: ByteArray, on: (data: ByteArray, from: Int, size: Int, time: Double) -> Unit) {
        // A gap in the recording, or its clock runs differently: go with the file
        val t = s.time[k]
        if (at.isNaN() || abs(t - at) > (if (kind == SoundKind.AAC) 0.0 else 0.3)) at = t
        val all = if (rest.isEmpty()) b else rest + b
        val left = cut(all) { data, from, size, samples -> on(data, from, size, at); at += samples / rate.toDouble() }
        rest = if (left < all.size) all.copyOfRange(left, all.size) else ByteArray(0)
    }

    /** Passes on everything that is complete (with the number of sound values per channel) and says where the rest starts. */
    protected abstract fun cut(b: ByteArray, on: (data: ByteArray, from: Int, size: Int, samples: Int) -> Unit): Int

    companion object {
        /** null = nobody here can do this format, the video runs without sound. */
        fun of(s: SoundTrack): SoundCutter? {
            val n = s.channels; val bits = s.bits; val align = s.align
            if (s.rate !in 1000..192_000 || n > 8) return null
            return when (s.tag) {
                1 -> when (bits) {
                    8 -> Plain(s, n) { b, size -> shorts(size) { (b.u8(it) - 128) shl 8 } }
                    16 -> Plain(s, 2 * n) { b, size -> if (size == b.size) b else b.copyOf(size) }
                    24 -> Plain(s, 3 * n) { b, size -> shorts(size / 3) { b.i16(3 * it + 1) } }
                    32 -> Plain(s, 4 * n) { b, size -> shorts(size / 4) { b.i16(4 * it + 2) } }
                    else -> null
                }
                3 -> when (bits) {
                    32 -> Plain(s, 4 * n) { b, size -> shorts(size / 4) { whole(Float.fromBits(b.i32(4 * it)).toDouble()) } }
                    64 -> Plain(s, 8 * n) { b, size -> shorts(size / 8) { whole(Double.fromBits(b.u32(8 * it) or (b.u32(8 * it + 4) shl 32))) } }
                    else -> null
                }
                6 -> Plain(s, n) { b, size -> shorts(size) { A_LAW[b.u8(it)] } }
                7 -> Plain(s, n) { b, size -> shorts(size) { U_LAW[b.u8(it)] } }
                0x11 -> if (bits == 4 && align > 4 * n) Plain(s, align) { b, size -> ima(b, size, n, align) } else null
                2 -> if (align > 7 * n && n < 3) { val own = pairs(s.extra); Plain(s, align) { b, size -> ms(b, size, n, align, own) } } else null
                0x50, 0x55 -> Mpeg(s)
                0x2000 -> Ac3(s)
                0xff, 0x1600, 0x706d -> Aac(s)
                else -> null
            }
        }

        private inline fun shorts(n: Int, at: (Int) -> Int): ByteArray {
            val out = ByteArray(2 * n)
            for (i in 0 until n) { val v = at(i); out[2 * i] = v.toByte(); out[2 * i + 1] = (v shr 8).toByte() }
            return out
        }
        private fun whole(x: Double) = (if (x.isNaN()) 0.0 else x * 32768).coerceIn(-32768.0, 32767.0).toInt()

        private val U_LAW = IntArray(256) { i ->
            val x = i.inv() and 255; val t = ((((x and 15) shl 3) + 132) shl ((x and 112) shr 4)) - 132
            if (x and 128 != 0) -t else t
        }
        private val A_LAW = IntArray(256) { i ->
            val x = i xor 0x55; val e = (x and 112) shr 4; val t = if (e > 0) (((x and 15) shl 4) + 264) shl (e - 1) else ((x and 15) shl 4) + 8
            if (x and 128 != 0) t else -t
        }
    }
}

/** Blocks of a fixed size that become numbers with 16 bits. */
private class Plain(s: SoundTrack, private val block: Int, private val make: (ByteArray, Int) -> ByteArray) : SoundCutter(s, SoundKind.PCM) {
    override fun cut(b: ByteArray, on: (ByteArray, Int, Int, Int) -> Unit): Int {
        val whole = b.size / block * block
        if (whole == 0) return 0
        // In small portions: the sound then starts precisely enough when jumping
        val out = make(b, whole); val one = 2 * channels; val step = max(1, rate / 20) * one
        var i = 0
        while (i < out.size) { val n = min(step, out.size - i); on(out, i, n, n / one); i += n }
        return whole
    }
}

private val STEP = intArrayOf(7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845,
    8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)
private val MOVE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
private fun ByteArray.put16(i: Int, v: Int) { this[i] = v.toByte(); this[i + 1] = (v shr 8).toByte() }

/** IMA ADPCM: 4 bits per value, the difference from the one before. Every block starts anew. */
internal fun ima(b: ByteArray, size: Int, channels: Int, align: Int): ByteArray {
    val rows = (align - 4 * channels) / (4 * channels); val each = 1 + rows * 8; val blocks = size / align
    val out = ByteArray(blocks * each * channels * 2)
    for (k in 0 until blocks) for (c in 0 until channels) {
        var p = k * align + 4 * c; var v = b.i16(p); var at = min(88, b.u8(p + 2)); var o = (k * each * channels + c) * 2
        out.put16(o, v); o += 2 * channels
        p = k * align + 4 * channels + 4 * c
        repeat(rows) {
            for (i in 0 until 8) {
                val x = b.u8(p + (i shr 1)) shr ((i and 1) * 4) and 15; val s = STEP[at]
                val d = (s shr 3) + (if (x and 1 != 0) s shr 2 else 0) + (if (x and 2 != 0) s shr 1 else 0) + (if (x and 4 != 0) s else 0)
                v = (if (x and 8 != 0) v - d else v + d).coerceIn(-32768, 32767)
                at = (at + MOVE[x and 7]).coerceIn(0, 88)
                out.put16(o, v); o += 2 * channels
            }
            p += 4 * channels
        }
    }
    return out
}

private val GROW = intArrayOf(230, 230, 230, 230, 307, 409, 512, 614, 768, 614, 512, 409, 307, 230, 230, 230)
private val PAIRS = intArrayOf(256, 0, 512, -256, 0, 0, 192, 64, 240, 0, 460, -208, 392, -232)
private fun pairs(extra: ByteArray): IntArray {
    if (extra.size < 18) return PAIRS
    val own = IntArray(min(extra.u16(2) * 2, (extra.size - 4) / 2)) { extra.i16(4 + 2 * it) }
    return if (own.size >= 14) own else PAIRS
}

/** Microsoft ADPCM: 4 bits per value, guessed from the last two. */
internal fun ms(b: ByteArray, size: Int, channels: Int, align: Int, pairs: IntArray): ByteArray {
    val each = 2 + (align - 7 * channels) * 2 / channels; val blocks = size / align
    val out = ByteArray(blocks * each * channels * 2)
    val a = IntArray(channels); val z = IntArray(channels); val step = IntArray(channels); val one = IntArray(channels); val two = IntArray(channels)
    for (k in 0 until blocks) {
        val p = k * align; val to = k * each * channels
        for (c in 0 until channels) {
            val i = min(pairs.size / 2 - 1, b.u8(p + c))
            one[c] = pairs[2 * i]; two[c] = pairs[2 * i + 1]
            step[c] = b.i16(p + channels + 2 * c); a[c] = b.i16(p + 3 * channels + 2 * c); z[c] = b.i16(p + 5 * channels + 2 * c)
            out.put16((to + c) * 2, z[c]); out.put16((to + channels + c) * 2, a[c])
        }
        val from = p + 7 * channels
        for (i in 0 until (each - 2) * channels) {
            val c = i % channels; val x = if (i and 1 != 0) b.u8(from + (i shr 1)) and 15 else b.u8(from + (i shr 1)) shr 4
            val v = ((a[c] * one[c] + z[c] * two[c]) / 256 + (if (x and 8 != 0) x - 16 else x) * step[c]).coerceIn(-32768, 32767)
            z[c] = a[c]; a[c] = v
            step[c] = max(16, GROW[x] * step[c] shr 8)
            out.put16((to + 2 * channels + i) * 2, v)
        }
    }
    return out
}

/** MP3: every frame on its own. */
@OptIn(UnstableApi::class)
internal class Mpeg(s: SoundTrack) : SoundCutter(s, SoundKind.MPEG) {
    override val unsure = true
    var mime = ""; private set
    private val h = MpegAudioUtil.Header()
    private fun word(b: ByteArray, i: Int) = b.u8(i) shl 24 or (b.u8(i + 1) shl 16) or (b.u8(i + 2) shl 8) or b.u8(i + 3)

    override fun cut(b: ByteArray, on: (ByteArray, Int, Int, Int) -> Unit): Int {
        var i = 0
        while (i + 4 <= b.size) {
            val w = word(b, i)
            if (!h.setForHeaderData(w) || h.frameSize < 8) { i++; continue }
            val next = i + h.frameSize
            if (next > b.size) return i
            // by chance the same bits as a start? Then the next one does not fit
            if (next + 4 <= b.size && (word(b, next) xor w) and 0xfffe0c00.toInt() != 0) { i++; continue }
            rate = h.sampleRate; channels = h.channels; mime = h.mimeType ?: ""
            on(b, i, h.frameSize, h.samplesPerFrame)
            i = next
        }
        return min(i, b.size)
    }
}

/** AC-3 ("Dolby Digital"): every frame on its own, our own decoder turns it into stereo. */
internal class Ac3(s: SoundTrack) : SoundCutter(s, SoundKind.AC3) {
    override val unsure = true
    init { channels = 2 }

    override fun cut(b: ByteArray, on: (ByteArray, Int, Int, Int) -> Unit): Int {
        var i = 0
        while (i + 8 <= b.size) {
            val n = length(b, i)
            if (n == 0) { i++; continue }
            if (i + n > b.size) return i
            rate = rateOf(b.u8(i + 4))
            on(b, i, n, Ac3Sound.SAMPLES)
            i += n
        }
        return i
    }

    companion object {
        private val RATE = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)
        /** Sound values per second; is in the fifth byte of a frame. */
        fun rateOf(b: Int) = when (b shr 6) { 0 -> 48000; 1 -> 44100; else -> 32000 }
        /** Length of the frame that starts at `i`; 0 = none starts here. */
        fun length(b: ByteArray, i: Int): Int {
            if (b.u8(i) != 0x0b || b.u8(i + 1) != 0x77 || b.u8(i + 5) shr 3 > 10) return 0
            val code = b.u8(i + 4) and 63; val k = RATE.getOrNull(code shr 1) ?: return 0
            return 2 * when (b.u8(i + 4) shr 6) { 0 -> k * 2; 1 -> k * 320 / 147 + (code and 1); 2 -> k * 3; else -> 0 }
        }
    }
}

/** AAC: every piece of the file is a frame, sometimes with a header of its own (ADTS). */
internal class Aac(s: SoundTrack) : SoundCutter(s, SoundKind.AAC) {
    override fun cut(b: ByteArray, on: (ByteArray, Int, Int, Int) -> Unit): Int {
        var i = 0
        while (i + 7 < b.size && b.u8(i) == 0xff && b.u8(i + 1) and 0xf6 == 0xf0) {
            val n = (b.u8(i + 3) and 3 shl 11) or (b.u8(i + 4) shl 3) or (b.u8(i + 5) shr 5); val head = if (b.u8(i + 1) and 1 != 0) 7 else 9
            if (n <= head || i + n > b.size) break
            on(b, i + head, n - head, 1024)
            i += n
        }
        if (i == 0 && b.isNotEmpty()) on(b, 0, b.size, 1024)
        return b.size
    }
}
