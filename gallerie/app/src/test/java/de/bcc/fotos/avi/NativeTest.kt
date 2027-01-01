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

/** The decoders in C, exactly the file that is also in the test phone (jniLibs/x86_64). */
class NativeTest {
    @Test fun `libbccavi is built from these sources`() {
        val dir = File("src/main/native"); val h = MessageDigest.getInstance("SHA-256")
        for (n in listOf("ac3.c", "ac3.h", "bccavi.c", "mpeg4.c")) h.update(File(dir, n).readBytes())
        assertEquals("run src/main/native/build.sh first", File(dir, "sources.sha256").readText().trim(), h.digest().joinToString("") { "%02x".format(it) })
        for (abi in listOf("arm64-v8a", "x86_64")) assertTrue(abi, File("src/main/jniLibs/$abi/libbccavi.so").length() > 50_000)
    }

    internal class Shot(val place: Int, val data: ByteArray)
    private fun direct(b: ByteArray, from: Int, n: Int): ByteBuffer = ByteBuffer.allocateDirect(max(1, n)).apply { put(b, from, n) }

    /** All frames from the key frame `key` on, as the player gets them; before the slot `from` what no other needs may be missing. */
    private fun pictures(b: ByteArray, v: VideoTrack, order: FilmOrder, key: Int = 0, from: Int = 0): List<Shot> {
        val out = ArrayList<Shot>()
        val see = { i: Int, place: Int -> val f = order.film; val to = ByteBuffer.allocateDirect(f.width * f.height * 4); if (f.picture(i, to)) out += Shot(place, ByteArray(to.capacity()).also { to.get(it) }) }
        order.restart()
        for (n in key until v.count) if (v.len[n] > 0) order.put(direct(b, v.at[n].toInt(), v.len[n]), v.len[n], n, from, see)
        order.end(see)
        return out
    }

    @Test fun `all frames as on the website`() {
        // The checksums belong to frames that were compared with ffmpeg one by one (platform/web/apps/nas/src/video/test/sums.json)
        for ((name, count, sum) in listOf(Triple("xvid", 22, "9f690eb3ee97b92500ce9325"), Triple("halb", 24, "68dd9a62f4c0dcd3b05271ab"))) {
            val b = Hand.file("$name.avi"); val v = Hand.open(b).video
            FilmOrder(v).use { order ->
                val all = pictures(b, v, order); val h = MessageDigest.getInstance("SHA-256")
                for (x in all) { h.update("%.4f".format(Locale.ROOT, v.time(x.place)).toByteArray()); h.update(x.data) }
                assertEquals(name, count, all.size); assertEquals(name, sum, h.digest().joinToString("") { "%02x".format(it) }.take(24))
                assertTrue("order", all.zipWithNext().all { (a, z) -> a.place < z.place })
                // After a jump to every key frame the same frames come at the same times
                for (n in (1 until v.count).filter { v.len[it] > 0 && AviFormat.startsKey(VideoKind.MPEG4, b.copyOfRange(v.at[it].toInt(), v.at[it].toInt() + v.len[it])) == true }) {
                    val rest = pictures(b, v, order, n)
                    assertEquals("$name from $n", all.filter { it.place >= rest.first().place }.map { it.place }, rest.map { it.place })
                    rest.forEach { x -> assertArrayEquals("$name from $n, frame ${x.place}", all.first { it.place == x.place }.data, x.data) }
                }
            }
        }
    }

    @Test fun `a jump shows exactly the wanted frame`() {
        for (name in listOf("xvid", "halb")) {
            val b = Hand.file("$name.avi"); val r = AviReader(b.size.toLong()); Hand.give(r, r.steps(), b); val v = r.avi!!.video
            run {
                val all = FilmOrder(v).use { pictures(b, v, it) }; var left = 0; var exact = 0
                for (n in 0 until v.count) {
                    Hand.give(r, r.stepsForKey(v, n), b)
                    val got = FilmOrder(v).use { pictures(b, v, it, r.key, n) }; val seen = got.filter { it.place >= n }; val first = if (seen.isEmpty()) continue else seen.first().place
                    // A whole frame can be in the file two slots too early. If one jumps in between, it is the first one itself
                    if (all.none { it.place in n until first }) exact++ else assertTrue("$name, jump to $n shows $first", n - r.key <= 1 && first - n <= 2)
                    assertEquals("$name, jump to $n", all.filter { it.place >= first }.map { it.place }, seen.map { it.place })
                    seen.forEach { g -> assertArrayEquals("$name, jump to $n, frame ${g.place}", all.first { it.place == g.place }.data, g.data) }
                    left += all.count { it.place in r.key until n } - got.count { it.place in r.key until n }
                }
                assertTrue("$name: $exact of ${v.count} were exact", exact > v.count * 3 / 4)
                assertTrue("$name: it only saved $left frames on the way", left > v.count)
            }
        }
    }

    @Test fun `without a usable index a jump still ends up at a whole frame`() {
        // xvid.avi contains placeholders of 6 bytes that pass themselves off as a whole frame
        val b = Hand.file("xvid.avi"); val r = AviReader(b.size.toLong()); Hand.give(r, r.steps(), b); val v = r.avi!!.video
        FilmOrder(v).use { order ->
            val all = pictures(b, v, order).associate { it.place to it.data }
            for (marks in listOf(true, false)) {
                v.key.fill(marks)
                for (n in 0 until v.count) {
                    Hand.give(r, r.stepsForKey(v, n), b)
                    pictures(b, v, order, r.key).filter { it.place >= n }.forEach { assertArrayEquals("$marks, jump to $n, frame ${it.place}", all[it.place], it.data) }
                }
            }
        }
    }

    @Test fun `broken frames break nothing`() {
        val random = java.util.Random(3)
        for (name in listOf("xvid", "halb")) {
            val b = Hand.file("$name.avi"); val v = Hand.open(b).video
            FilmOrder(v).use { order ->
                val want = pictures(b, v, order).first().data
                repeat(60) { val d = b.copyOf(); repeat(1 + it) { d[2100 + random.nextInt(d.size - 2100)] = random.nextInt().toByte() }; pictures(d, v, order) }
                assertArrayEquals("it works again afterwards", want, pictures(b, v, order).first().data)
            }
        }
    }

    @Test fun `AC-3 sounds as with ffmpeg`() {
        val b = Hand.file("ac3.avi"); val s = Hand.open(b).sound!!; val want = Hand.file("ac3.s16"); val got = java.io.ByteArrayOutputStream(); val c = Ac3(s)
        Ac3Sound().use { sound ->
            for (k in 0 until s.count) c.put(k, b.copyOfRange(s.at[k].toInt(), s.at[k].toInt() + s.len[k])) { d, from, n, _ ->
                val out = ByteBuffer.allocateDirect(Ac3Sound.BYTES).order(ByteOrder.nativeOrder())
                assertTrue(sound.decode(direct(d, from, n), 0, n, out, 0)); val x = ByteArray(Ac3Sound.BYTES); out.get(x); got.write(x)
            }
            val a = got.toByteArray()
            assertEquals(want.size, a.size); assertEquals(48000, c.rate)
            // Where there is nothing in the sound, every decoder fills up with a quiet noise of its own: equal here means 60 dB below
            var off = 0.0; var loud = 0.0; var worst = 0
            for (i in a.indices step 2) { val d = a.i16(i) - want.i16(i); worst = max(worst, abs(d)); off += d.toDouble() * d; loud += want.i16(i).toDouble() * want.i16(i) }
            val db = 10 * kotlin.math.log10(loud / max(1.0, off))
            assertTrue("$db dB, largest difference $worst", db > 60 && worst < 40)
            // a broken frame is noticed
            val n = s.len[0]; val bad = b.copyOfRange(s.at[0].toInt(), s.at[0].toInt() + n); bad[n / 2] = (bad[n / 2] + 1).toByte()
            assertEquals(false, sound.decode(direct(bad, 0, n), 0, n, ByteBuffer.allocateDirect(Ac3Sound.BYTES), 0))
        }
    }
}
