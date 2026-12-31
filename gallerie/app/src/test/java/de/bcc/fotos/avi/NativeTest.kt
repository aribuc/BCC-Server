package de.bcc.fotos.avi

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Die Decoder in C, genau die Datei, die auch im Test-Handy steckt (jniLibs/x86_64). */
class NativeTest {
    @Test fun `libbccavi ist aus diesen Quellen gebaut`() {
        val dir = File("src/main/native"); val h = MessageDigest.getInstance("SHA-256")
        for (n in listOf("ac3.c", "ac3.h", "bccavi.c", "mpeg4.c")) h.update(File(dir, n).readBytes())
        assertEquals("erst src/main/native/bauen.sh laufen lassen", File(dir, "quellen.sha256").readText().trim(), h.digest().joinToString("") { "%02x".format(it) })
        for (abi in listOf("arm64-v8a", "x86_64")) assertTrue(abi, File("src/main/jniLibs/$abi/libbccavi.so").length() > 50_000)
    }

    internal class Shot(val place: Int, val data: ByteArray)
    private fun direct(b: ByteArray, from: Int, n: Int): ByteBuffer = ByteBuffer.allocateDirect(max(1, n)).apply { put(b, from, n) }

    /** Alle Bilder ab dem Schlüsselbild `key`, wie der Player sie bekommt; vor dem Platz `from` darf fehlen, was kein anderes braucht. */
    private fun pictures(b: ByteArray, v: VideoTrack, order: FilmOrder, key: Int = 0, from: Int = 0): List<Shot> {
        val out = ArrayList<Shot>()
        val see = { i: Int, place: Int -> val f = order.film; val to = ByteBuffer.allocateDirect(f.width * f.height * 4); if (f.picture(i, to)) out += Shot(place, ByteArray(to.capacity()).also { to.get(it) }) }
        order.restart()
        for (n in key until v.count) if (v.len[n] > 0) order.put(direct(b, v.at[n].toInt(), v.len[n]), v.len[n], n, from, see)
        order.end(see)
        return out
    }

    @Test fun `alle Bilder wie auf der Website`() {
        // Die Prüfsummen gehören zu Bildern, die einzeln mit ffmpeg verglichen sind (bcc-platform: video/test/sums.json)
        for ((name, count, sum) in listOf(Triple("xvid", 22, "9f690eb3ee97b92500ce9325"), Triple("halb", 24, "68dd9a62f4c0dcd3b05271ab"))) {
            val b = Hand.file("$name.avi"); val v = Hand.open(b).video
            FilmOrder(v).use { order ->
                val all = pictures(b, v, order); val h = MessageDigest.getInstance("SHA-256")
                for (x in all) { h.update("%.4f".format(Locale.ROOT, v.time(x.place)).toByteArray()); h.update(x.data) }
                assertEquals(name, count, all.size); assertEquals(name, sum, h.digest().joinToString("") { "%02x".format(it) }.take(24))
                assertTrue("Reihenfolge", all.zipWithNext().all { (a, z) -> a.place < z.place })
                // Nach einem Sprung zu jedem Schlüsselbild kommen dieselben Bilder zu denselben Zeiten
                for (n in (1 until v.count).filter { v.len[it] > 0 && AviFormat.startsKey(VideoKind.MPEG4, b.copyOfRange(v.at[it].toInt(), v.at[it].toInt() + v.len[it])) == true }) {
                    val rest = pictures(b, v, order, n)
                    assertEquals("$name ab $n", all.filter { it.place >= rest.first().place }.map { it.place }, rest.map { it.place })
                    rest.forEach { x -> assertArrayEquals("$name ab $n, Bild ${x.place}", all.first { it.place == x.place }.data, x.data) }
                }
            }
        }
    }

    @Test fun `ein Sprung zeigt genau das gewünschte Bild`() {
        for (name in listOf("xvid", "halb")) {
            val b = Hand.file("$name.avi"); val r = AviReader(b.size.toLong()); Hand.give(r, r.steps(), b); val v = r.avi!!.video
            run {
                val all = FilmOrder(v).use { pictures(b, v, it) }; var left = 0; var exact = 0
                for (n in 0 until v.count) {
                    Hand.give(r, r.stepsForKey(v, n), b)
                    val got = FilmOrder(v).use { pictures(b, v, it, r.key, n) }; val seen = got.filter { it.place >= n }; val first = if (seen.isEmpty()) continue else seen.first().place
                    // Ein ganzes Bild kann zwei Plätze zu früh in der Datei stehen. Springt man dazwischen, ist es selbst das erste
                    if (all.none { it.place in n until first }) exact++ else assertTrue("$name, Sprung zu $n zeigt $first", n - r.key <= 1 && first - n <= 2)
                    assertEquals("$name, Sprung zu $n", all.filter { it.place >= first }.map { it.place }, seen.map { it.place })
                    seen.forEach { g -> assertArrayEquals("$name, Sprung zu $n, Bild ${g.place}", all.first { it.place == g.place }.data, g.data) }
                    left += all.count { it.place in r.key until n } - got.count { it.place in r.key until n }
                }
                assertTrue("$name: genau waren $exact von ${v.count}", exact > v.count * 3 / 4)
                assertTrue("$name: unterwegs hat er sich nur $left Bilder gespart", left > v.count)
            }
        }
    }

    @Test fun `ohne brauchbares Verzeichnis landet ein Sprung trotzdem auf einem ganzen Bild`() {
        // xvid.avi enthält Platzhalter aus 6 Bytes, die sich als ganzes Bild ausgeben
        val b = Hand.file("xvid.avi"); val r = AviReader(b.size.toLong()); Hand.give(r, r.steps(), b); val v = r.avi!!.video
        FilmOrder(v).use { order ->
            val all = pictures(b, v, order).associate { it.place to it.data }
            for (marks in listOf(true, false)) {
                v.key.fill(marks)
                for (n in 0 until v.count) {
                    Hand.give(r, r.stepsForKey(v, n), b)
                    pictures(b, v, order, r.key).filter { it.place >= n }.forEach { assertArrayEquals("$marks, Sprung zu $n, Bild ${it.place}", all[it.place], it.data) }
                }
            }
        }
    }

    @Test fun `kaputte Bilder machen nichts kaputt`() {
        val random = java.util.Random(3)
        for (name in listOf("xvid", "halb")) {
            val b = Hand.file("$name.avi"); val v = Hand.open(b).video
            FilmOrder(v).use { order ->
                val want = pictures(b, v, order).first().data
                repeat(60) { val d = b.copyOf(); repeat(1 + it) { d[2100 + random.nextInt(d.size - 2100)] = random.nextInt().toByte() }; pictures(d, v, order) }
                assertArrayEquals("danach geht es wieder", want, pictures(b, v, order).first().data)
            }
        }
    }

    @Test fun `AC-3 klingt wie bei ffmpeg`() {
        val b = Hand.file("ac3.avi"); val s = Hand.open(b).sound!!; val want = Hand.file("ac3.s16"); val got = java.io.ByteArrayOutputStream(); val c = Ac3(s)
        Ac3Sound().use { sound ->
            for (k in 0 until s.count) c.put(k, b.copyOfRange(s.at[k].toInt(), s.at[k].toInt() + s.len[k])) { d, from, n, _ ->
                val out = ByteBuffer.allocateDirect(Ac3Sound.BYTES).order(ByteOrder.nativeOrder())
                assertTrue(sound.decode(direct(d, from, n), 0, n, out, 0)); val x = ByteArray(Ac3Sound.BYTES); out.get(x); got.write(x)
            }
            val a = got.toByteArray()
            assertEquals(want.size, a.size); assertEquals(48000, c.rate)
            // Wo im Ton nichts steht, füllt jeder Decoder mit eigenem leisem Rauschen auf: gleich heißt hier 60 dB darunter
            var off = 0.0; var loud = 0.0; var worst = 0
            for (i in a.indices step 2) { val d = a.i16(i) - want.i16(i); worst = max(worst, abs(d)); off += d.toDouble() * d; loud += want.i16(i).toDouble() * want.i16(i) }
            val db = 10 * kotlin.math.log10(loud / max(1.0, off))
            assertTrue("$db dB, größter Unterschied $worst", db > 60 && worst < 40)
            // ein kaputter Rahmen wird erkannt
            val n = s.len[0]; val bad = b.copyOfRange(s.at[0].toInt(), s.at[0].toInt() + n); bad[n / 2] = (bad[n / 2] + 1).toByte()
            assertEquals(false, sound.decode(direct(bad, 0, n), 0, n, ByteBuffer.allocateDirect(Ac3Sound.BYTES), 0))
        }
    }
}
