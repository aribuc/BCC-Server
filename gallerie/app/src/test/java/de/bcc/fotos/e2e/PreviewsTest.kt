package de.bcc.fotos.e2e

import de.bcc.fotos.ThumbKeys
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PreviewsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val own = SpaceKey.create("own:anna").first
    private val srv = FakeStore()

    /** Kopf eines JPEG mit dieser Größe; das letzte Byte steht hier für die Helligkeit. */
    private fun jpeg(w: Int, h: Int, light: Int, bytes: Int = 1200): ByteArray {
        val head = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte(), 0, 4, 1, 2, -1, 0xC4.toByte(), 0, 3, 9,
            -1, 0xC0.toByte(), 0, 17, 8, (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(), 3, 1, 2, 3)
        return head.copyOf(maxOf(head.size + 1, bytes)).also { it[it.size - 1] = light.toByte() }
    }
    private fun light(b: ByteArray) = b.last().toInt() and 255
    private fun both(light: Int) = mapOf(256 to jpeg(256, 144, light), 1024 to jpeg(1024, 576, light))

    private var drawn = 0
    private var draw: (Node) -> Map<Int, ByteArray> = { both(200) }
    private fun maker() = PreviewMaker({ srv }, { _, n -> synchronized(this) { drawn++ }; draw(n) }, ::light)
    private var given = 0
    private fun file(name: String, there: Map<Int, ByteArray>, mime: String = "video/mp4"): Pair<StoreFs, Node> {
        val fs = StoreFs(srv, { mapOf(own.id to own) }, "anna", MemIndex(), MemPending()) { _, _, _ -> there }
        runBlocking { fs.upload("", name, 1, mime, "k${given++}", { ByteArrayInputStream(ByteArray(5000) { it.toByte() }) }) }
        return fs to fs.find(name)!!
    }

    /** Dieselben Stellen wie auf der Website (still.ts). */
    @Test fun placesToLookFor() {
        assertEquals(listOf(1.0, 2.5, 6.25, 12.5), Still.places(25.0).map { Math.round(it * 100) / 100.0 })
        assertEquals(listOf(1.0, 6.0, 15.0, 30.0), Still.places(60.0))
        assertEquals(listOf(0.5), Still.places(1.5).filter { it < 0.7 })
        assertEquals(listOf(0.1), Still.places(0.3).map { Math.round(it * 100) / 100.0 })
        assertEquals(listOf(0.0), Still.places(null)); assertEquals(listOf(0.0), Still.places(0.0))
    }

    @Test fun sizeFromTheHead() {
        assertEquals(1024 to 576, Still.size(jpeg(1024, 576, 0)))
        assertEquals(1 to 1, Still.size(jpeg(1, 1, 0, 0)))
        assertNull(Still.size(ByteArray(0))); assertNull(Still.size("kein Bild, nur Text".toByteArray())); assertNull(Still.size(jpeg(9, 9, 0).copyOf(15)))
    }

    @Test fun missingOneIsMadeStoredAndNotMadeTwice() {
        val (fs, n) = file("a.mp4", emptyMap()); val m = maker()
        assertEquals(200, light(m.get(fs, n, 256)!!)); assertEquals(1024 to 576, Still.size(m.get(fs, n, 1024)!!))
        assertEquals(1, drawn)
        assertArrayEquals(both(200)[256], fs.thumb(n, 256)); assertArrayEquals(both(200)[1024], fs.thumb(n, 1024))
    }

    /** Die Website speicherte einen schwarzen Punkt, wenn der Browser das Video nicht zeigen konnte: das ist keins. */
    @Test fun oneDotOnAVideoCountsAsNone() {
        val dot = mapOf(256 to jpeg(1, 1, 0, 631), 1024 to jpeg(1, 1, 0, 631))
        val (fs, n) = file("a.mp4", dot); val m = maker()
        assertTrue(Still.none(n, dot[256]!!))
        assertEquals(256 to 144, Still.size(m.get(fs, n, 256)!!)); assertEquals(256 to 144, Still.size(fs.thumb(n, 256)!!)); assertEquals(1024 to 576, Still.size(fs.thumb(n, 1024)!!))
        // ein Foto aus einem Punkt ist eben so
        val (fs2, p) = file("p.png", dot, "image/png")
        assertEquals(1 to 1, Still.size(m.get(fs2, p, 256)!!)); assertEquals(1, drawn)
    }

    @Test fun blackOneIsReplaced() {
        val (fs, n) = file("a.mp4", both(3)); val m = maker()
        assertEquals(3, light(m.get(fs, n, 256, mend = false)!!)); assertEquals(0, drawn)        // unterwegs nicht
        assertEquals(200, light(m.get(fs, n, 256)!!)); assertEquals(200, light(fs.thumb(n, 1024)!!)); assertEquals(1, drawn)
    }

    @Test fun reallyBlackVideoIsReadOnlyOnce() {
        val (fs, n) = file("a.mp4", both(3)); val m = maker(); draw = { both(4) }
        repeat(3) { assertEquals(3, light(m.get(fs, n, 256)!!)) }
        assertEquals(1, drawn); assertEquals(3, light(fs.thumb(n, 256)!!)); assertTrue(m.given.has(n.id))
    }

    @Test fun onlyBlackVideosAreLookedAtAgain() {
        val m = maker(); val (_, n) = file("a.mp4", emptyMap()); val (_, p) = file("p.jpg", emptyMap(), "image/jpeg")
        assertTrue(m.black(n, 256, jpeg(256, 144, 16))); assertFalse(m.black(n, 256, jpeg(256, 144, 17)))
        assertFalse(m.black(p, 256, jpeg(256, 144, 0)))                         // ein Nachtfoto ist so gewollt
        assertFalse(m.black(n, 256, jpeg(256, 144, 0, 9_000)))                  // so groß ist kein schwarzes
        assertTrue(m.black(n, 1024, jpeg(1024, 576, 0, 17_000)))
    }

    /** Nicht lesbar: nach dem nächsten Start noch ein Versuch, dann erst mit einer neuen App wieder. */
    @Test fun unreadableVideoIsNotLoadedAgainAndAgain() {
        val (fs, n) = file("a.mp4", emptyMap()); val f = tmp.newFile(); draw = { emptyMap() }
        fun start(by: String) = maker().also { it.given = GivenUp(f, by) }
        start("40 x").let { m -> repeat(5) { assertNull(m.get(fs, n, 256)) } }; assertEquals(1, drawn)
        repeat(3) { start("40 x").let { m -> repeat(5) { assertNull(m.get(fs, n, 1024)) } } }; assertEquals(2, drawn)
        start("41 x").let { m -> assertNull(m.get(fs, n, 256)) }; assertEquals(3, drawn)
        val g = GivenUp(f, "41 x"); assertFalse(g.has(n.id)); g.add(n.id, sure = true); assertTrue(GivenUp(f, "41 x").has(n.id))
        g.clear(); assertFalse(g.has(n.id)); assertFalse(f.exists()); assertFalse(GivenUp(f, "41 x").has(n.id))
    }

    @Test fun listOfUnreadableOnesStaysSmall() {
        val f = tmp.newFile(); val g = GivenUp(f, "x", most = 3)
        for (i in 1..5) g.add("n$i", sure = true)
        assertEquals(listOf("n1", "n2"), (1..5).map { "n$it" }.filterNot { GivenUp(f, "x").has(it) })
    }

    /** Kein Netz heißt nicht, dass es kein Bild gibt. */
    @Test fun lostNetworkIsNotRemembered() {
        val m = maker(); draw = { throw IOException("weg") }
        val (fs, n) = file("a.mp4", emptyMap()); val (fs2, b) = file("b.mp4", both(0))
        repeat(2) { try { m.get(fs, n, 256); fail() } catch (e: IOException) { } }
        assertEquals(0, light(m.get(fs2, b, 256)!!))                              // dann bleibt das alte stehen
        assertFalse(m.given.has(n.id)); assertFalse(m.given.has(b.id))
        draw = { both(90) }
        assertEquals(90, light(m.get(fs, n, 256)!!)); assertEquals(90, light(m.get(fs2, b, 256)!!))
    }

    @Test fun twoWhoWantTheSameLoadItOnce() {
        val (fs, n) = file("a.mp4", emptyMap()); val m = maker(); val go = CountDownLatch(1); val got = java.util.Collections.synchronizedList(ArrayList<Int>())
        draw = { go.await(5, TimeUnit.SECONDS); both(70) }
        val all = listOf(256, 1024, 256, 1024).map { s -> thread { got += Still.size(m.make(fs, n, s)!!)!!.first } }
        Thread.sleep(80); go.countDown(); all.forEach { it.join(5000) }
        assertEquals(listOf(256, 256, 1024, 1024), got.sorted()); assertEquals(1, drawn)
    }

    @Test fun keysOfTheSamePicture() {
        assertEquals(5L to 77L, ThumbKeys.of(ThumbKeys.key(5, 77, 1024)))
        assertNull(ThumbKeys.of("https://store.bcc/t/x/256")); assertNull(ThumbKeys.of("phone:a:b:c"))
        assertTrue(ThumbKeys.key(5, 77, 256) in ThumbKeys.all(5, 77))
    }
}
