package de.bcc.fotos.avi

import de.bcc.fotos.avi.Hand.Way
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AviReaderTest {
    private fun ids(p: Pieces, b: ByteArray) = List(p.count) { b.copyOfRange(p.at[it].toInt(), p.at[it].toInt() + p.len[it]).toList() }

    @Test fun `was eine AVI-Datei ist`() {
        assertEquals(listOf(true, true, true, false, false), listOf(AviFormat.isAvi("Urlaub.AVI", null), AviFormat.isAvi("a.divx", null), AviFormat.isAvi("x", "video/x-msvideo"), AviFormat.isAvi("a.mp4", "video/mp4"), AviFormat.isAvi("avi.txt", null)))
        assertTrue(AviFormat.startsAsAvi(Hand.camera(Way.NONE))); assertFalse(AviFormat.startsAsAvi(ByteArray(20)))
        assertEquals(
            listOf("DivX 3", "DivX 3", "DV", "Indeo", "Cinepak", "Windows Media", "ABC"),
            listOf("DIV3", "MP43", "dvsd", "IV50", "cvid", "WMV3", "AB\u0000C").map(AviFormat::codecName),
        )
    }

    @Test fun `Bilder, Ton und ihre Zeiten`() {
        val b = Hand.camera(Way.PICTURES); val a = Hand.open(b); val v = a.video; val s = a.sound!!
        assertEquals(listOf(VideoKind.JPEG, 16, 16, 0.1, 4), listOf(v.kind, v.width, v.height, v.tick, v.count))
        assertEquals(listOf(1, 1, 8000, 4), listOf(s.tag, s.channels, s.rate, s.count))
        assertArrayEquals(doubleArrayOf(0.0, 0.1, 0.2, 0.3), s.time, 1e-9)
        assertEquals(Hand.JPEGS.map { it.toList() }, ids(v, b)); assertEquals(Hand.SOUNDS.map { it.toList() }, ids(s, b))
        assertEquals(0.4, a.length, 1e-9)
    }

    @Test fun `jede Art Verzeichnis, ein falsches und gar keins`() {
        for (way in Way.entries) {
            val b = Hand.camera(way); val a = Hand.open(b)
            assertEquals("$way Bilder", Hand.JPEGS.map { it.toList() }, ids(a.video, b))
            assertEquals("$way Ton", Hand.SOUNDS.map { it.toList() }, ids(a.sound!!, b))
        }
    }

    @Test fun `ein Verzeichnis, das nach einem Schnitt nicht mehr passt, wird durchschaut`() {
        // Ein Bild fehlt mitten in der Datei: alles dahinter ist verrutscht, der Anfang stimmt noch
        val b = Hand.camera(Way.PICTURES); val v = Hand.open(b).video
        val from = v.at[1].toInt() - 8; val gone = 8 + v.len[1] + (v.len[1] and 1)
        val cut = b.copyOfRange(0, from) + b.copyOfRange(from + gone, b.size)
        val movie = String(cut, Charsets.ISO_8859_1).indexOf("movi") - 4
        Hand.w4(cut.i32(movie) - gone).copyInto(cut, movie); Hand.w4(cut.i32(4) - gone).copyInto(cut, 4)
        assertEquals(listOf(0, 2, 3).map { Hand.JPEGS[it].toList() }, ids(Hand.open(cut).video, cut))
    }

    @Test fun `keine AVI-Datei, oder nichts darin`() {
        assertThrows(BrokenFile::class.java) { Hand.open(ByteArray(100)) }
        assertThrows(BrokenFile::class.java) { Hand.open(Hand.camera(Way.NONE).copyOf(60)) }
    }

    @Test fun `echte Dateien`() {
        for ((name, codec) in listOf("xvid" to "XVID", "halb" to "FMP4")) {
            val a = Hand.open(Hand.file("$name.avi")); val v = a.video
            assertEquals(listOf(VideoKind.MPEG4, codec, 112, 80, 24), listOf(v.kind, v.codec, v.width, v.height, v.count))
            assertEquals(2.0, a.length, 0.1); assertTrue(v.key[0]); assertEquals(24L, v.told)
        }
    }

    @Test fun `Vorschaubild - ein paar Stellen reichen, auch bei unbekanntem Format`() {
        val b = Hand.camera(Way.NONE, "DIV3").also { for (i in 0 until it.size - 1) if (it.u8(i) == 0xff && it.u8(i + 1) == 0xd8) it[i] = 0 }
        val r = AviReader(b.size.toLong()); val needs = Hand.give(r, r.stepsForStill(), b)
        assertNull(r.avi!!.video.kind); assertTrue(needs.size < 12)
        val big = AviReader(1L shl 33); val long = b + ByteArray(1000)
        assertTrue("liest eine riesige Datei nicht durch", Hand.give(big, big.stepsForStill(), long).size < 40)
    }

    @Test fun `ein Video vom NAS braucht zum Öffnen nur wenige verschiedene Stellen`() {
        // Kopf, Verzeichnis am Ende, erstes Bild oder Ton: jede neue Stelle lädt dort 4 MB
        val sound = List(300) { ByteArray(320) { 1 } }; val b = Hand.build(Way.PICTURES, "MJPG", List(300) { Hand.JPEGS[it % 4] + ByteArray(40_000) }, sound, 25)
        val r = AviReader(b.size.toLong()); val jumps = Hand.give(r, r.stepsForPlayer(), b).map { it.from / AviReader.BLOCK }.zipWithNext().count { (x, y) -> x != y }
        assertEquals(300, r.avi!!.video.count); assertTrue("$jumps Sprünge", jumps <= 2)
    }

    @Test fun `Schlüsselbilder - Verzeichnis und Bild müssen sich einig sein`() {
        val b = Hand.file("xvid.avi"); val r = AviReader(b.size.toLong()); Hand.give(r, r.steps(), b); val v = r.avi!!.video
        val real = (0 until v.count).filter { v.len[it] > 0 && AviFormat.startsKey(VideoKind.MPEG4, b.copyOfRange(v.at[it].toInt(), v.at[it].toInt() + v.len[it])) == true }
        assertTrue(real.size > 1)
        for (marks in listOf(null, true, false)) {          // wie es dasteht; alle; keins
            if (marks != null) v.key.fill(marks)
            for (n in 0 until v.count) { Hand.give(r, r.stepsForKey(v, n), b); assertEquals("$marks $n", real.last { it <= n }, r.key) }
        }
    }

    @Test fun `beschädigte Dateien enden auch`() {
        val random = java.util.Random(7)
        for (name in listOf("xvid.avi", "halb.avi", "h264.avi", "ac3.avi")) {
            val b = Hand.file(name)
            repeat(300) { k ->
                val d = b.copyOf(if (k % 4 == 0) 1 + random.nextInt(b.size) else b.size)
                repeat(1 + k % 40) { d[random.nextInt(if (k % 3 == 0) minOf(d.size, 2500) else d.size)] = random.nextInt().toByte() }
                for (still in listOf(false, true)) {
                    val r = AviReader(d.size.toLong()); var n = 0
                    try { for (x in if (still) r.stepsForStill() else r.stepsForPlayer()) { r.give(x.from, Hand.part(d, x.from, x.to)); if (++n > 400_000) error("$name $k hört nicht auf") } } catch (e: IOException) { /* sagt, dass sie kaputt ist */ }
                }
            }
        }
    }
}
