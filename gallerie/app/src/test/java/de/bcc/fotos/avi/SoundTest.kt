package de.bcc.fotos.avi

import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundTest {
    private fun track(tag: Int, bits: Int, channels: Int = 1, rate: Int = 8000, align: Int = 1, count: Int = 1) =
        SoundTrack(tag, channels, rate, 0, align, bits, ByteArray(0)).apply { repeat(count) { add(0, 1, true) }; time = DoubleArray(count) }
    private fun values(tag: Int, bits: Int, channels: Int, vararg b: Int): List<Int> {
        val out = ArrayList<Int>()
        SoundCutter.of(track(tag, bits, channels))!!.put(0, ByteArray(b.size) { b[it].toByte() }) { d, from, n, _ -> for (i in from until from + n step 2) out += d.i16(i) }
        return out
    }

    @Test fun `Zahlen mit 8, 16, 24 und 32 Bit`() {
        assertEquals(listOf(-32768, 0, 127 * 256), values(1, 8, 1, 0, 128, 255))
        assertEquals(listOf(-32768, 32767), values(1, 16, 2, 0, 128, 255, 127))
        assertEquals(listOf(-32768, 16384), values(1, 24, 1, 0, 0, 128, 0, 0, 64))
        assertEquals(listOf(-32768, 16384), values(1, 32, 1, 0, 0, 0, 128, 0, 0, 0, 64))
        assertEquals(listOf(16384, -32768, 32767, 0), values(3, 32, 1, 0, 0, 0, 0x3f, 0, 0, 128, 0xbf, 0, 0, 128, 0x40, 0, 0, 0xc0, 0x7f))
    }

    @Test fun `die Kurven der Telefone`() {
        assertEquals(listOf(-32124, 0, 32124), values(7, 8, 1, 0, 0xff, 0x80))
        assertEquals(listOf(-8, 8, -32256), values(6, 8, 1, 0x55, 0xd5, 0x2a))
    }

    /** Dieselbe Prüfsumme wie auf der Website; dort sind die Werte mit ffmpeg verglichen. */
    internal fun sum(b: ByteArray, size: Int = b.size): String {
        val o = ByteArray(size)
        for (i in 0 until size step 2) { val x = Math.round(b.i16(i) / 32768.0 * 32767).toInt(); o[i] = x.toByte(); o[i + 1] = (x shr 8).toByte() }
        return MessageDigest.getInstance("SHA-256").digest(o).joinToString("") { "%02x".format(it) }.take(24)
    }
    private fun left(b: ByteArray, channels: Int): ByteArray { val o = ByteArray(b.size / channels); for (i in o.indices step 2) { o[i] = b[i * channels]; o[i + 1] = b[i * channels + 1] }; return o }
    private fun right(b: ByteArray) = left(b.copyOfRange(2, b.size) + ByteArray(2), 2)

    @Test fun `die gepackten Blöcke der Kameras`() {
        val b = ByteArray(512) { (it * 73 + (it shr 3) * 31).toByte() }; val m = b.copyOf()
        for (p in listOf(0, 256)) { b[p + 2] = 40; b[p + 3] = 0; b[p + 6] = 12; b[p + 7] = 0; m[p] = 1; m[p + 1] = 2 }
        val i = ima(b, 512, 2, 256); val pairs = intArrayOf(256, 0, 512, -256, 0, 0, 192, 64, 240, 0, 460, -208, 392, -232); val k = ms(m, 512, 2, 256, pairs)
        assertEquals("0d03cc16640d7864b2333a05", sum(left(i, 2) + right(i)))
        assertEquals("6adab0be9499b333e1079707", sum(left(k, 2) + right(k)))
    }

    @Test fun `Stücke sind irgendwo abgeschnitten, es geht nichts verloren`() {
        val mp3 = Hand.file("h264.avi"); val a = Hand.open(mp3); val s = a.sound!!
        val all = java.io.ByteArrayOutputStream().apply { for (k in 0 until s.count) write(mp3, s.at[k].toInt(), s.len[k]) }.toByteArray()
        fun frames(step: Int): List<Pair<Int, Double>> {
            val t = track(0x55, 0, rate = 22050, count = all.size / step + 1); val out = ArrayList<Pair<Int, Double>>(); val c = SoundCutter.of(t)!!
            for (k in 0 until t.count) { val e = minOf(all.size, (k + 1) * step); if (k * step < e) c.put(k, all.copyOfRange(k * step, e)) { d, from, n, time -> out += d.copyOfRange(from, from + n).contentHashCode() to time } }
            return out
        }
        // Die Zeiten der Stücke stehen hier alle auf 0: solange er mitzählt, läuft seine Uhr nur um einen Rahmen voraus
        val whole = frames(all.size).map { it.first }
        assertTrue("${whole.size} Rahmen", whole.size in 60..70)
        for (step in listOf(1, 7, 100, 417, 1000)) assertEquals("Stücke zu $step", whole, frames(step).map { it.first })
    }

    @Test fun `die Zeit läuft mit den Tonwerten, und eine Lücke in der Datei zählt`() {
        val s = track(1, 8, rate = 8000, count = 4).apply { time = doubleArrayOf(0.0, 0.1, 5.0, 5.1) }; val out = ArrayList<Double>(); val c = SoundCutter.of(s)!!
        for (k in 0 until 4) c.put(k, ByteArray(800)) { _, _, _, t -> out += t }
        assertArrayEquals(doubleArrayOf(0.0, 0.05, 0.1, 0.15, 5.0, 5.05, 5.1, 5.15), out.toDoubleArray(), 1e-9)
        c.reset(); out.clear(); c.put(2, ByteArray(800)) { _, _, _, t -> out += t }
        assertEquals(5.0, out[0], 1e-9)
    }

    @Test fun `AC-3 und AAC - wo ein Rahmen anfängt`() {
        assertEquals(768, Ac3.length(byteArrayOf(0x0b, 0x77, 0, 0, 0x14, 0x40, 0x43, 0), 0))
        assertEquals(0, Ac3.length(ByteArray(20), 0)); assertEquals(44100, Ac3.rateOf(0x54)); assertEquals(48000, Ac3.rateOf(0x14))
        val body = ByteArray(20) { 5 }; val adts = byteArrayOf(-1, 0xf1.toByte(), 0x50, 0x80.toByte(), ((27 shr 3) and 255).toByte(), ((27 and 7) shl 5 or 0x1f).toByte(), 0xfc.toByte())
        for ((b, n) in listOf(body to 1, adts + body to 1, adts + body + adts + body to 2)) {
            val got = ArrayList<List<Byte>>(); SoundCutter.of(track(0xff, 16, 2, 44100))!!.put(0, b) { d, from, size, _ -> got += d.copyOfRange(from, from + size).toList() }
            assertEquals(List(n) { body.toList() }, got)
        }
    }

    @Test fun `was niemand kann, bleibt stumm und hat einen Namen`() {
        assertNull(SoundCutter.of(track(0x161, 16))); assertEquals("Windows Media", AviFormat.soundName(0x161)); assertEquals("0x999", AviFormat.soundName(0x999))
        assertNull(SoundCutter.of(track(1, 12))); assertNull(SoundCutter.of(track(1, 16, rate = 0))); assertNull(SoundCutter.of(track(2, 4, align = 6)))
    }
}
