package de.bcc.fotos

import de.bcc.fotos.data.Cleanup
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.e2e.StoreApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** The same cases and numbers as web/apps/nas/src/photos/gallery.test.ts (suggestions for tidying up). */
class CleanupTest {
    private var n = 0L
    private val ids = HashMap<String, Long>()

    /** Photo with the name `<id>.jpg`; the tests identify it by its file name without the extension. */
    private fun p(
        id: String, name: String = "$id.jpg", path: String = "Galerie/2026/11/$id.jpg", space: String = "own:anna",
        w: Int? = null, h: Int? = null, cam: String? = null, whenS: Long = 1_700_000_000, video: Boolean = false, archived: Boolean = false,
    ) = NasMedia(
        id = ids.getOrPut(id) { ++n }, path = path, space = space, name = name, size = 1, mtime = whenS, kind = if (video) "video" else "image",
        mime = if (video) "video/mp4" else "image/jpeg", taken = whenS, width = w, height = h, camera = cam, archived = archived,
    )

    private fun idOf(m: NasMedia) = ids.entries.first { it.value == m.id }.key

    @Test fun isScreenshot_name_folder_screen_size_without_camera() {
        assertTrue(Cleanup.isScreenshot(p("a", name = "Screenshot_2026-11-01.png")))
        assertTrue(Cleanup.isScreenshot(p("b", name = "x.png", path = "Pictures/Screenshots/x.png")))
        assertTrue(Cleanup.isScreenshot(p("c", name = "x.png", w = 1080, h = 2400)))
        assertTrue(!Cleanup.isScreenshot(p("d", name = "IMG_1.jpg", w = 1080, h = 2400, cam = "Pixel 8")))
        assertTrue(!Cleanup.isScreenshot(p("e", name = "IMG_2.jpg", w = 4000, h = 3000)))
    }

    @Test fun bursts_three_in_2s_are_one_group_a_3s_gap_breaks_it() {
        fun b(id: String, t: Long, cam: String = "Pixel") = p(id, whenS = t, cam = cam)
        fun ids(g: List<List<NasMedia>>) = g.map { it.map(::idOf) }
        assertEquals(listOf(listOf("a", "b", "c")), ids(Cleanup.bursts(listOf(b("c", 102), b("a", 100), b("b", 101)))))
        assertEquals(0, Cleanup.bursts(listOf(b("a", 100), b("b", 103))).size)
        assertEquals(0, Cleanup.bursts(listOf(b("a", 100), b("b", 101, "Other"))).size)
        assertEquals(
            listOf(listOf("a", "b"), listOf("c", "d")),
            ids(Cleanup.bursts(listOf(b("a", 100), b("b", 102), b("c", 105), b("d", 106)))),
        )
    }

    private fun grid(w: Int, h: Int, f: (Int, Int) -> Int): ByteArray {
        val g = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) g[y * w + x] = f(x, y).toByte()
        return g
    }

    private fun checker(x: Int, y: Int) = if (((x shr 2) + (y shr 2)) and 1 != 0) 230 else 25

    private fun boxBlur(g: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        val o = ByteArray(g.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0
            var c = 0
            for (dy in -r..r) for (dx in -r..r) {
                val xx = x + dx
                val yy = y + dy
                if (xx >= 0 && yy >= 0 && xx < w && yy < h) { s += g[yy * w + xx].toInt() and 0xff; c++ }
            }
            o[y * w + x] = (s.toDouble() / c).toInt().toByte()   // like Uint8Array: cut off
        }
        return o
    }

    @Test fun sharpness_flat_lt_blurred_checkerboard_lt_checkerboard_limit_in_between() {
        val w = 64
        val h = 64
        val flat = Cleanup.sharpness(grid(w, h) { _, _ -> 128 }, w, h)
        val sharp = grid(w, h, ::checker)
        val s = Cleanup.sharpness(sharp, w, h)
        val b = Cleanup.sharpness(boxBlur(sharp, w, h, 3), w, h)
        assertEquals(0.0, flat, 0.0)
        assertTrue(flat < b && b < s)
        assertTrue(flat < Cleanup.BLUR_LIMIT && Cleanup.BLUR_LIMIT <= s)
        assertTrue(b < Cleanup.BLUR_LIMIT)
        assertEquals(100.0, Cleanup.BLUR_LIMIT, 0.0)
    }

    @Test fun suggestions_kept_archived_locked_and_videos_are_ignored() {
        val shot = p("s", name = "Screenshot_1.png")
        val shotKept = p("sk", name = "Screenshot_2.png")
        val shotArch = p("sa", name = "Screenshot_3.png", archived = true)
        val shotLock = p("sl", name = "Screenshot_4.png", space = "locked:anna")
        val blur = p("b", cam = "X", whenS = 1000)
        val blurKept = p("bk", cam = "X", whenS = 2000)
        val clear = p("c", cam = "X", whenS = 3000)
        val vid = p("v", video = true, cam = "X", whenS = 4000)
        val sh = mapOf(blur.id to 1.0, blurKept.id to 1.0, clear.id to 99999.0, vid.id to 1.0)
        val r = Cleanup.suggestions(listOf(shot, shotKept, shotArch, shotLock, blur, blurKept, clear, vid), sh, setOf(shotKept.id, blurKept.id))
        assertEquals(listOf("s"), r.screens.map(::idOf))
        assertEquals(listOf("b"), r.blurry.map(::idOf))
        assertEquals(0, r.bursts.size)
        val q = listOf(p("x1", cam = "X", whenS = 10), p("x2", cam = "X", whenS = 11), p("x3", cam = "X", whenS = 12, archived = true))
        assertEquals(listOf(listOf("x1", "x2")), Cleanup.suggestions(q, emptyMap(), emptySet()).bursts.map { g -> g.map(::idOf) })
        assertEquals(0, Cleanup.suggestions(q, emptyMap(), setOf(q[1].id)).bursts.size)
    }

    @Test fun a_photo_without_score_or_with_failed_score_is_never_blurry() {
        val a = p("a", cam = "X", whenS = 1)
        val b = p("b", cam = "Y", whenS = 100)
        // not a number = not measured yet; Infinity = measuring failed -> neither is ever suggested
        assertEquals(0, Cleanup.suggestions(listOf(a, b), mapOf(b.id to Double.POSITIVE_INFINITY), emptySet()).blurry.size)
    }

    @Test fun loadKept_absent_is_empty_a_failed_read_throws() = runBlocking {
        assertEquals(emptySet<String>(), Cleanup.loadKept { null })
        assertEquals(setOf("a", "b"), Cleanup.loadKept { """["a","b"]""" })
        assertEquals(emptySet<String>(), Cleanup.loadKept { """{"x":1}""" })
        var err = false
        try { Cleanup.loadKept { throw IOException("offline") } } catch (e: IOException) { err = true }
        assertTrue(err)
        var bad = false
        try { Cleanup.loadKept { "kaputt{" } } catch (e: Exception) { bad = true }
        if (!bad) fail("broken JSON must not look like empty")
    }

    @Test fun kept_json_roundtrip_and_store_id_to_number_mapping() = runBlocking {
        val kept = setOf("abc", "def")
        assertEquals(kept, Cleanup.loadKept { Cleanup.keptJson(kept) })
        assertEquals(setOf(StoreApi.lid("abc"), StoreApi.lid("def")), kept.map(StoreApi::lid).toSet())
    }

    @Test fun score_cache_roundtrip_ignores_broken_lines() {
        val m = mapOf("1:100" to 12.5, "2:200" to 99999.0)
        val back = Cleanup.decodeScores(Cleanup.encodeScores(m))
        assertEquals(m, back)
        assertEquals(mapOf("3:3" to 1.0), Cleanup.decodeScores("kaputt\nx=abc\n3:3=1.0\n4:4=Infinity".toByteArray()))
        assertEquals(0, Cleanup.decodeScores(null).size)
    }
}
