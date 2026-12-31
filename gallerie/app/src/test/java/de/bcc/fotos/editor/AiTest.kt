package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.hypot

/** Same checks as bcc-platform/web/apps/nas/src/photos/editor/ai.test.ts, against the same frozen vectors. */
class AiTest {
    private fun ai(json: String) = parseAi(JSONArray(json))
    private fun r(json: String) = Recipe.parse(JSONObject(json))
    private fun zeros(m: ByteArray) = m.count { it == 0.toByte() }
    private fun u(b: Byte) = b.toInt() and 255
    private fun holeMask(w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int) = ByteArray(w * h) { -1 }.also { m ->
        for (y in y0..y1) for (x in x0..x1) m[y * w + x] = 0
    }
    /** RGBA bytes (web) <-> ARGB ints (Android) */
    private fun argb(rgba: List<Int>) = IntArray(rgba.size / 4) { (rgba[4 * it + 3] shl 24) or (rgba[4 * it] shl 16) or (rgba[4 * it + 1] shl 8) or rgba[4 * it + 2] }
    private fun rgba(p: IntArray) = p.flatMap { listOf((it shr 16) and 255, (it shr 8) and 255, it and 255, (it ushr 24) and 255) }

    @Test fun parseKeepsOrderAndDropsBad() {
        val a = ai("""[{"tool":"blur","amount":140},
            {"tool":"erase","strokes":[{"w":1,"pts":[0.5,0.5]},{"w":7,"pts":[0.1,0.1]},{"w":0,"pts":[0.2]},{"w":2,"pts":[-1,2,0.3,0.4]}]},
            {"tool":"sky"},{"tool":"erase","strokes":[{"w":0,"pts":[0.9,0.9]}]}]""")
        assertEquals(listOf(AiStep.Erase(listOf(EraseStroke(1, listOf(0.5, 0.5)), EraseStroke(2, listOf(0.0, 1.0, 0.3, 0.4)))), AiStep.Blur(100)), a)
        assertEquals(emptyList<AiStep>(), parseAi("x"))
        assertEquals(emptyList<AiStep>(), ai("""[{"tool":"blur","amount":0}]"""))
        assertEquals(emptyList<AiStep>(), ai("""[{"tool":"erase","strokes":[]}]"""))
    }

    @Test fun identityWithoutAi() {
        assertTrue(r("{}").isIdentity())
        assertEquals(emptyList<AiStep>(), r("{}").ai)
        assertTrue(!r("""{"ai":[{"tool":"blur","amount":30}]}""").isIdentity())
        assertTrue(!r("""{"ai":[{"tool":"erase","strokes":[{"w":0,"pts":[0.5,0.5]}]}]}""").isIdentity())
    }

    @Test fun helpersReadAndWriteTheList() {
        var x = r("{}")
        x = withBlur(x, 40)
        x = withErase(x, listOf(EraseStroke(1, listOf(0.1, 0.2))))
        assertEquals(listOf(AiStep.Erase(listOf(EraseStroke(1, listOf(0.1, 0.2)))), AiStep.Blur(40)), x.ai)
        assertEquals(40, blurOf(x))
        assertEquals(listOf(EraseStroke(1, listOf(0.1, 0.2))), eraseOf(x))
        assertEquals(emptyList<AiStep>(), withBlur(withErase(x, emptyList()), 0).ai)
        assertEquals(x.ai, Recipe.parse(JSONObject(x.toJson().toString())).ai)
    }

    @Test fun pasteKeepsTargetAi() {
        val target = r("""{"ai":[{"tool":"blur","amount":30}]}""")
        val clip = r("""{"tone":{"bright":20},"ai":[{"tool":"erase","strokes":[{"w":0,"pts":[0.5,0.5]}]}]}""")
        assertEquals(target.ai, pasteRecipe(target, clip).ai)
        assertEquals(emptyList<AiStep>(), copyable(clip).ai)
    }

    @Test fun strokeMaskDot() {
        val m = strokeMask(listOf(EraseStroke(1, listOf(0.5, 0.5))), 100, 100)
        assertEquals(10000, m.size)
        var n = 0
        for (y in 0 until 100) for (x in 0 until 100) if (hypot(x + 0.5 - 50, y + 0.5 - 50) <= 2.5) n++
        assertEquals(n, zeros(m))
        assertEquals(0, u(m[50 * 100 + 50])); assertEquals(255, u(m[50 * 100 + 53])); assertEquals(255, u(m[0]))
    }

    @Test fun strokeMaskLineCoversTheSegment() {
        val m = strokeMask(listOf(EraseStroke(0, listOf(0.1, 0.5, 0.9, 0.5))), 200, 100)
        for (x in 21 until 179) assertEquals("x$x", 0, u(m[50 * 200 + x]))
        assertEquals(255, u(m[40 * 200 + 100]))
    }

    @Test fun maskCoversBorder() {
        val m = strokeMask(listOf(EraseStroke(2, listOf(0.0, 0.0, 1.0, 1.0, 0.0, 1.0, 1.0, 0.0))), 64, 48)
        assertEquals(0, u(m[0])); assertEquals(0, u(m[64 * 48 - 1]))
        assertTrue(zeros(m) >= 64 * 48 / 4)
    }

    @Test fun modnetSizeMultipleOf32() {
        assertEquals(512 to 384, modnetSize(4000, 3000))
        assertEquals(384 to 512, modnetSize(3000, 4000))
        assertEquals(512 to 512, modnetSize(100, 100))
        assertEquals(512 to 32, modnetSize(5000, 100))
    }

    @Test fun blurRadiusScales() {
        assertEquals(80, blurRadius(100, 4000, 3000)); assertEquals(40, blurRadius(50, 4000, 3000))
        assertEquals(1, blurRadius(1, 100, 50)); assertEquals(10, blurRadius(100, 512, 384))
    }

    @Test fun noPersonDetected() {
        val a = ByteArray(100)
        assertTrue(!hasPerson(a))
        a[0] = -1; assertTrue(!hasPerson(a))
        a[1] = -1; a[2] = -1; assertTrue(hasPerson(a))
    }

    @Test fun compositeBlends() {
        val o = argb(listOf(200, 100, 0, 255, 200, 100, 0, 255, 200, 100, 0, 255))
        val b = argb(listOf(0, 0, 100, 255, 0, 0, 100, 255, 0, 0, 100, 255))
        assertEquals(listOf(200, 100, 0, 255, 0, 0, 100, 255, 100, 50, 50, 255), rgba(composite(o, b, byteArrayOf(-1, 0, -128))))
    }

    @Test fun boxBlur3KeepsFlatAreasAndTheSize() {
        val a = IntArray(24) { 0xFF4D4D4D.toInt() }
        assertEquals(a.toList(), boxBlur3(a, 6, 4, 2).toList())
    }

    @Test fun budgetCountsErase() {
        assertEquals(listOf(0.02, 0.05, 0.1), ERASE_W.toList())
        val pts = List(1000) { (it % 97) / 97.0 }
        val big = listOf(EraseStroke(1, pts))
        assertTrue(markupFits(emptyList(), emptyList()))
        assertTrue(!markupFits(listOf(Mark.Line("pen", 0, 0, pts)), big))
    }

    @Test fun blendHoleFullInTheHoleSoftAtTheEdge() {
        // 4x3 picture, crop x=1 y=0 w=2 h=3, hole at picture (2,1); strip = crop rows 1..2
        val mask = ByteArray(12) { -1 }.also { it[1 * 4 + 2] = 0 }
        val c = EraseCrop(1, 0, 2, 3, 2, 3)
        val grey = { a: Int -> (0xFF shl 24) or (a shl 16) or (a shl 8) or a }
        val px = { v: Int -> (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        val cur = intArrayOf(px(10), px(10), px(10), px(10))
        // alpha says 0 for the hole pixel too: the hole is always filled fully
        blendHole(cur, IntArray(4) { px(210) }, intArrayOf(grey(0), grey(0), grey(128), grey(255)), mask, 4, c, 1, 2)
        assertEquals(listOf(10, 210, 110, 210), cur.map { it and 255 })
        assertEquals(0xFF, cur[2] ushr 24)
    }

    @Test fun eraseCropNoHole() = assertNull(eraseCrop(ByteArray(12) { -1 }, 4, 3))

    @Test fun eraseCropTwiceTheHole() =
        assertEquals(EraseCrop(1969, 869, 1028, 1028, 512, 512), eraseCrop(holeMask(3000, 2000, 2243, 1126, 2721, 1639), 3000, 2000))

    @Test fun eraseCropAtLeast512() =
        assertEquals(EraseCrop(1744, 1244, 512, 512, 512, 512), eraseCrop(holeMask(4000, 3000, 1995, 1495, 2004, 1504), 4000, 3000))

    @Test fun eraseCropStaysInside() {
        assertEquals(EraseCrop(0, 0, 512, 512, 512, 512), eraseCrop(holeMask(1000, 800, 0, 0, 9, 9), 1000, 800))
        assertEquals(EraseCrop(488, 288, 512, 512, 512, 512), eraseCrop(holeMask(1000, 800, 990, 790, 999, 799), 1000, 800))
    }

    @Test fun eraseCropSmallPictures() {
        assertEquals(EraseCrop(0, 0, 600, 300, 512, 256), eraseCrop(holeMask(600, 300, 0, 100, 599, 120), 600, 300))
        assertEquals(EraseCrop(0, 0, 100, 80, 100, 80), eraseCrop(holeMask(100, 80, 50, 40, 50, 40), 100, 80))
    }

    @Test fun cropMaskNearest() {
        val m = ByteArray(16) { it.toByte() }
        assertEquals(listOf(5, 7, 13, 15), cropMask(m, 4, EraseCrop(0, 0, 4, 4, 2, 2)).map { u(it) })
        assertEquals(listOf(9, 10, 13, 14), cropMask(m, 4, EraseCrop(1, 2, 2, 2, 2, 2)).map { u(it) })
    }

    private fun ints(a: JSONArray) = List(a.length()) { a.getInt(it) }
    @Test fun eraseEdgeGrowsAndFeathers() {
        // 41 x 1 line, hole at x = 0: full up to 8 px, soft to 16 px, then untouched
        val m = ByteArray(41) { -1 }; m[0] = 0
        val e = eraseEdge(m, 41, 1)
        assertEquals(listOf(255, 255, 128, 32, 0, 0), listOf(0, 8, 12, 15, 16, 40).map { u(e.alpha[it]) })
        assertEquals(listOf(1, 1, 0), listOf(0, 15, 16).map { u(e.mask[it]) })
        assertEquals(8 to 8, ERASE_GROW to ERASE_FEATHER)
    }

    @Test fun eraseEdgeDiagonalAndEmpty() {
        val m = ByteArray(20 * 20) { -1 }; m[0] = 0
        assertEquals(255, u(eraseEdge(m, 20, 20).alpha[6 * 20 + 6]))
        val none = eraseEdge(ByteArray(9) { -1 }, 3, 3)
        assertTrue(none.alpha.all { it == 0.toByte() } && none.mask.all { it == 0.toByte() })
    }

    private fun strokes(a: JSONArray) = (parseAi(JSONArray().put(JSONObject().put("tool", "erase").put("strokes", a))).first() as AiStep.Erase).strokes
    private fun crop(o: JSONObject) = EraseCrop(o.getInt("x"), o.getInt("y"), o.getInt("w"), o.getInt("h"), o.getInt("sw"), o.getInt("sh"))

    @Test fun vectorsMatch() {
        val v = JSONObject(File("../../platform/web/apps/nas/src/photos/editor/vectors/ai-vectors.json").readText())
        val masks = v.getJSONArray("masks")
        for (i in 0 until masks.length()) {
            val k = masks.getJSONObject(i)
            val m = strokeMask(strokes(k.getJSONArray("strokes")), k.getInt("w"), k.getInt("h"))
            assertEquals("mask $i", ints(k.getJSONArray("zeros")), m.indices.filter { m[it] == 0.toByte() })
        }
        val sizes = v.getJSONArray("sizes")
        for (i in 0 until sizes.length()) sizes.getJSONObject(i).let { k ->
            assertEquals("size $i", ints(k.getJSONArray("out")), modnetSize(k.getInt("w"), k.getInt("h")).toList())
        }
        val radii = v.getJSONArray("radii")
        for (i in 0 until radii.length()) radii.getJSONObject(i).let { k ->
            assertEquals("radius $i", k.getInt("r"), blurRadius(k.getInt("a"), k.getInt("w"), k.getInt("h")))
        }
        val b = v.getJSONObject("blur")
        assertEquals("blur", ints(b.getJSONArray("out")), rgba(boxBlur3(argb(ints(b.getJSONArray("src"))), b.getInt("w"), b.getInt("h"), b.getInt("r"))))
        val parse = v.getJSONArray("parse")
        for (i in 0 until parse.length()) parse.getJSONObject(i).let { k ->
            assertEquals("parse $i", parseAi(k.opt("out")), parseAi(k.opt("in")))
        }
        val crops = v.getJSONArray("crops")
        for (i in 0 until crops.length()) crops.getJSONObject(i).let { k ->
            val q = ints(k.getJSONArray("rect")); val w = k.getInt("w"); val h = k.getInt("h")
            assertEquals("crop $i", if (k.isNull("out")) null else crop(k.getJSONObject("out")), eraseCrop(holeMask(w, h, q[0], q[1], q[2], q[3]), w, h))
        }
        val cm = v.getJSONObject("cropMask")
        val full = strokeMask(strokes(cm.getJSONArray("strokes")), cm.getInt("w"), cm.getInt("h"))
        assertEquals("cropMask", ints(cm.getJSONArray("out")), cropMask(full, cm.getInt("w"), crop(cm.getJSONObject("crop"))).map { u(it) })
        val ed = v.getJSONObject("edge")
        val em = strokeMask(strokes(ed.getJSONArray("strokes")), ed.getInt("w"), ed.getInt("h"))
        assertEquals("edge", ints(ed.getJSONArray("alpha")), eraseEdge(em, ed.getInt("w"), ed.getInt("h")).alpha.map { u(it) })
        assertTrue(masks.length() >= 3 && crops.length() >= 5)
    }

    // --- eraser job for the server (same layout as ai.test.ts) ---
    private val en = 512 * 512

    private fun bytes(a: JSONArray) = ByteArray(a.length()) { a.getInt(it).toByte() }
    @Test fun skyAndLightMatchTheWebsite() {
        val v = JSONObject(File("../../platform/web/apps/nas/src/photos/editor/vectors/ai-vectors.json").readText()).getJSONObject("look")
        val w = v.getInt("w"); val h = v.getInt("h"); val n = v.getInt("row") * w
        val src = argb(ints(v.getJSONArray("src"))); val mask = bytes(v.getJSONArray("mask"))
        val wide = growSky(mask, w, h); val info = skyInfo(src, mask, w, h)
        assertArrayEquals(bytes(v.getJSONArray("wide")), wide)
        assertEquals(SkyInfo(v.getJSONObject("info").getInt("base"), v.getJSONObject("info").getDouble("end")), info)
        // two strips, like on a big photo
        fun rows(f: (px: IntArray, from: Int, to: Int, y0: Int) -> Unit): List<Int> {
            val a = src.copyOfRange(0, n); val b = src.copyOfRange(n, w * h)
            f(a, 0, n, 0); f(b, n, w * h, n / w)
            return rgba(a + b)
        }
        val skies = v.getJSONArray("skies")
        for (i in 0 until skies.length()) {
            val k = skies.getJSONObject(i)
            assertEquals(k.getString("look"), ints(k.getJSONArray("out")), rows { px, a, b, y -> skyMix(px, mask.copyOfRange(a, b), wide.copyOfRange(a, b), w, h, y, k.getString("look"), k.getInt("amount"), info) })
        }
        val l = v.getJSONObject("light"); val person = bytes(l.getJSONArray("person")); val at = headOf(person, w, h)
        assertEquals(List(2) { l.getJSONArray("head").getDouble(it) }, at)
        assertEquals(ints(l.getJSONArray("out")), rows { px, a, b, y -> lightMix(px, person.copyOfRange(a, b), w, h, y, l.getInt("amount"), at) })
    }

    @Test fun lightOnlyFallsOnThePerson() {
        val px = IntArray(100) { 0xFF646464.toInt() }; px[55] = 0xFF000000.toInt()
        lightMix(px, ByteArray(100) { if (it / 10 >= 5) -1 else 0 }, 10, 10, 0, 100, listOf(0.5, 0.5))
        assertTrue(px.take(50).all { it == 0xFF646464.toInt() })          // nobody there
        assertTrue((px[54] and 255) > 120)
        assertEquals(0xFF000000.toInt(), px[55])                          // black stays black
        assertEquals(listOf(0.5, 0.5), headOf(ByteArray(100), 10, 10))
    }

    @Test fun stepsKeepTheirOrder() {
        var r = withStep(withBlur(r("{}"), 40), AiStep.Light(30, listOf(0.25, 0.5)))
        r = withStep(r, AiStep.Sky("sunset", 80))
        assertEquals(listOf(AiStep.Sky("sunset", 80), AiStep.Blur(40), AiStep.Light(30, listOf(0.25, 0.5))), r.ai)
        assertEquals(r.ai, parseAi(aiJson(r.ai)))
        assertEquals(listOf(AiStep.Blur(40)), withStep(withStep(r, AiStep.Sky("blue", 0)), AiStep.Light(0)).ai)
    }

    @Test fun packEraseLayout() {
        val px = IntArray(en); px[0] = (99 shl 24) or (10 shl 16) or (20 shl 8) or 30; px[1] = (4 shl 24) or (1 shl 16) or (2 shl 8) or 3
        val mask = ByteArray(en); mask[5] = 1; mask[6] = 200.toByte()
        val b = packErase(px, mask)
        assertEquals(ERASE_REQ, b.size); assertEquals(1048576, ERASE_REQ)
        assertEquals(listOf(10, 20, 30, 1, 2, 3), (0 until 6).map { u(b[it]) })
        assertEquals(listOf(0, 1, 1), listOf(u(b[3 * en + 4]), u(b[3 * en + 5]), u(b[3 * en + 6])))
    }

    @Test fun packEraseWrongSize() {
        assertTrue(runCatching { packErase(IntArray(4), ByteArray(en)) }.isFailure)
        assertTrue(runCatching { packErase(IntArray(en), ByteArray(3)) }.isFailure)
    }

    @Test fun unpackEraseArgb() {
        val rgb = ByteArray(ERASE_OUT); rgb[0] = 7; rgb[1] = 8; rgb[2] = 9; rgb[3] = 200.toByte()
        val px = unpackErase(rgb)
        assertEquals(en, px.size)
        assertEquals((0xFF shl 24) or (7 shl 16) or (8 shl 8) or 9, px[0])
        assertEquals(200, (px[1] shr 16) and 255); assertEquals(255, (px[1] ushr 24))
        assertTrue(runCatching { unpackErase(ByteArray(5)) }.isFailure)
    }

    @Test fun memoEraseReusesSameJob() {
        var calls = 0
        val m = EraseMemo(InpaintApi { calls++; byteArrayOf((it[0] + 1).toByte()) }, 2)
        assertEquals(2, m.erase(byteArrayOf(1))[0].toInt())
        assertEquals(2, m.erase(byteArrayOf(1))[0].toInt())
        assertEquals(1, calls)
        m.erase(byteArrayOf(2)); m.erase(byteArrayOf(3)); m.erase(byteArrayOf(1))
        assertEquals(4, calls)                                   // oldest dropped after 2
        var bad = 0
        val g = EraseMemo(InpaintApi { bad++; throw java.io.IOException("x") }, 2)
        repeat(2) { runCatching { g.erase(byteArrayOf(1)) } }
        assertEquals(2, bad)                                     // errors are not kept
    }
}
