package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Same checks as bcc-platform/web/apps/nas/src/photos/editor/recipe.test.ts, against the same frozen vectors. */
class RecipeTest {
    private fun r(json: String) = Recipe.parse(JSONObject(json))
    private val id = r("{}")

    private fun near(a: FloatArray, b: DoubleArray, what: String, tol: Double = 1e-5) {
        assertEquals("$what length", b.size, a.size)
        for (i in a.indices) assertTrue("$what[$i]: ${a.toList()} != ${b.toList()}", abs(a[i] - b[i]) <= tol)
    }
    private fun nums(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
    private fun apply(m: FloatArray, u: Double, v: Double): DoubleArray {
        val x = m[0] * u + m[1] * v + m[2]; val y = m[3] * u + m[4] * v + m[5]; val z = m[6] * u + m[7] * v + m[8]
        return doubleArrayOf(x / z, y / z)
    }

    @Test fun parseClampsAndIgnoresUnknownFields() {
        assertTrue(id.isIdentity())
        assertEquals(100.0, r("""{"tone":{"bright":500}}""").tone.bright, 0.0)
        assertEquals(-45.0, r("""{"geo":{"straighten":-90}}""").geo.straighten, 0.0)
        assertEquals(0, r("""{"geo":{"rot":45}}""").geo.rot)
        assertEquals(0.0, r("""{"color":{"sharpen":-20}}""").color.sharpen, 0.0)
        assertTrue(r("""{"foo":1,"tone":{"bar":2}}""").isIdentity())
        assertTrue(!r("""{"tone":{"bright":1}}""").isIdentity())
        assertNull(r("""{"filter":{"name":"nope","amount":50}}""").filter)
    }

    @Test fun jsonRoundTrip() {
        val a = r("""{"geo":{"rot":90,"straighten":3.5,"flipH":true,"crop":[0.1,0.2,0.9,0.8],"persp":[0.1,0,1,0,1,1,0,1]},"tone":{"bright":20},"color":{"warmth":-30},"filter":{"name":"film","amount":70}}""")
        assertEquals(a, Recipe.parse(a.toJson()))
    }

    @Test fun geometryBasics() {
        val g = geometry(r("""{"geo":{"rot":90}}"""), 400, 300, 1)
        assertEquals(300, g.outW); assertEquals(400, g.outH)
        near(apply(g.m, 0.0, 0.0).map { it.toFloat() }.toFloatArray(), doubleArrayOf(0.0, 1.0), "rot90 tl")
        val g6 = geometry(id, 400, 300, 6)
        near(apply(g6.m, 0.0, 0.0).map { it.toFloat() }.toFloatArray(), doubleArrayOf(0.0, 1.0), "exif6 tl")
    }

    @Test fun filtersAndCopyable() {
        assertTrue(FILTERS.size >= 6)
        for (f in FILTERS) assertTrue(f.name, r("""{"filter":{"name":"${f.name}","amount":0}}""").isIdentity())
        val c = copyable(r("""{"geo":{"rot":90},"tone":{"bright":20}}"""))
        assertEquals(id.geo, c.geo); assertEquals(20.0, c.tone.bright, 0.0)
    }

    private fun hist(lo: Int, hi: Int, blo: Int = lo, bhi: Int = hi): Hist {
        fun h(a: Int, b: Int) = IntArray(256) { if (it in a..b) 100 else 0 }
        val l = IntArray(256)
        for (i in 0..255) {
            val k = Math.floor(0.2126 * (lo + (hi - lo) * i / 255.0) + 0.7152 * (lo + (hi - lo) * i / 255.0) + 0.0722 * (blo + (bhi - blo) * i / 255.0) + 0.5).toInt()
            l[k] += 100
        }
        return Hist(h(lo, hi), h(lo, hi), h(blo, bhi), l)
    }

    @Test fun autoAndSuggestions() {
        assertTrue(autoEnhance(hist(0, 90)).tone.bright > 0)
        assertTrue(autoEnhance(hist(20, 200, 60, 250)).color.warmth > 0)
        val s = suggestions(hist(0, 200))
        assertEquals(listOf("Dynamisch", "Warm", "Kühl"), s.map { it.first })
        assertTrue(s[1].second.color.warmth > s[2].second.color.warmth)
    }

    @Test fun markupParseKeepsValidDropsInvalid() {
        val ok = """[{"t":"pen","c":2,"w":1,"pts":[0.1,0.2,0.3,0.4]},{"t":"hl","c":4,"w":2,"pts":[0.5,0.5]},{"t":"text","c":0,"s":1,"x":0.5,"y":0.25,"text":"Hallo"}]"""
        val many = JSONArray(List(4002) { 0.5 }).toString()
        val bad = """[{"t":"brush","c":1,"w":1,"pts":[0,0]},{"t":"pen","c":9,"w":1,"pts":[0,0]},{"t":"pen","c":1,"w":3,"pts":[0,0]},
            {"t":"pen","c":1,"w":1,"pts":$many},{"t":"pen","c":1,"w":1,"pts":[0.1]},
            {"t":"text","c":1,"s":1,"x":0.5,"y":0.5,"text":"${"x".repeat(201)}"},{"t":"text","c":1,"s":1,"x":0.5,"y":0.5,"text":""}]"""
        val all = JSONArray(ok).let { a -> JSONArray(bad).let { b -> for (i in 0 until b.length()) a.put(b.get(i)) }; a }
        val rr = Recipe.parse(JSONObject().put("markup", all))
        assertEquals(3, rr.markup.size)
        assertEquals(Mark.Line("pen", 2, 1, listOf(0.1, 0.2, 0.3, 0.4)), rr.markup[0])
        assertEquals(Mark.Text(0, 1, 0.5, 0.25, "Hallo"), rr.markup[2])
        assertEquals(Mark.Line("pen", 1, 1, listOf(1.0, 0.1235)), r("""{"markup":[{"t":"pen","c":1,"w":1,"pts":[1.5,0.123456]}]}""").markup[0])
        assertEquals(200, Recipe.parse(JSONObject().put("markup", JSONArray(List(250) { JSONArray(ok).get(0) }))).markup.size)
        assertEquals(emptyList<Mark>(), id.markup)
        assertTrue(!Recipe.parse(JSONObject().put("markup", JSONArray(ok))).isIdentity())
        assertEquals(emptyList<Mark>(), copyable(Recipe.parse(JSONObject().put("markup", JSONArray(ok)))).markup)
        assertEquals(listOf(0xFFFFFFFF, 0xFF000000, 0xFFE53935, 0xFFFB8C00, 0xFFFDD835, 0xFF43A047, 0xFF1E88E5, 0xFF8E24AA).map { it.toInt() }, MARK_COLORS.toList())
        assertEquals(rr, Recipe.parse(rr.toJson()))
    }

    @Test fun markupTurnsAndFlips() {
        val m = r("""{"markup":[{"t":"pen","c":1,"w":0,"pts":[0.2,0.1,0.7,0.33]},{"t":"text","c":1,"s":0,"x":0.3,"y":0.6,"text":"a"}]}""").markup
        assertEquals(Mark.Line("pen", 1, 0, listOf(0.9, 0.2, 0.67, 0.7)), turnMarkup(m, "rot")[0])
        assertEquals(m, turnMarkup(turnMarkup(turnMarkup(turnMarkup(m, "rot"), "rot"), "rot"), "rot"))
        assertEquals(Mark.Text(1, 0, 0.7, 0.6, "a"), turnMarkup(m, "flip")[1])
        assertEquals(m, turnMarkup(turnMarkup(m, "flip"), "flip"))
    }

    @Test fun strokesAreSimplified() {
        val line = (0..100).flatMap { listOf(it / 100.0, it / 200.0) }
        assertEquals(listOf(0.0, 0.0, 1.0, 0.5), simplifyPts(line))
        val ell = (0..50).flatMap { listOf(it / 100.0, 0.0) } + (1..50).flatMap { listOf(0.5, it / 100.0) }
        assertEquals(listOf(0.0, 0.0, 0.5, 0.0, 0.5, 0.5), simplifyPts(ell))
        assertEquals(listOf(0.0, 0.0, 1.0, 0.0), simplifyPts(listOf(0.0, 0.0, 0.3, 0.0005, 0.6, -0.0005, 1.0, 0.0)))
        assertEquals(listOf(0.2, 0.3), simplifyPts(listOf(0.2, 0.3)))
    }

    @Test fun markupBudgetKeepsMetaSmall() {
        assertTrue(markupFits(emptyList()))
        val wild = List(2000) { i -> listOf(((i * 7919) % 1000) / 1000.0, ((i.toLong() * 104729) % 997) / 997.0) }.flatten()
            .map { Math.round(it * 1e4) / 1e4 }
        assertTrue(!markupFits(listOf(Mark.Line("pen", 1, 1, wild))))
    }

    @Test fun turnRecipeKeepsDocumentAndMarks() {
        val rr = r("""{"geo":{"persp":[0.1,0.2,0.9,0.1,0.8,0.9,0.2,0.8],"aspect":0.5,"crop":[0.1,0.1,0.9,0.9]},"markup":[{"t":"pen","c":1,"w":0,"pts":[0.2,0.1]}]}""")
        val t1 = turnRecipe(rr, "rot")
        assertEquals(90, t1.geo.rot)
        assertEquals(listOf(0.2, 0.2, 0.8, 0.1, 0.9, 0.9, 0.1, 0.8), t1.geo.persp)
        assertEquals(2.0, t1.geo.aspect!!, 1e-12)
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), t1.geo.crop)
        assertEquals(turnMarkup(rr.markup, "rot"), t1.markup)
        val r4x = turnRecipe(turnRecipe(turnRecipe(t1, "rot"), "rot"), "rot")
        assertEquals(rr.geo.persp, r4x.geo.persp); assertEquals(0.5, r4x.geo.aspect!!, 1e-12); assertEquals(rr.markup, r4x.markup)
        val f1 = turnRecipe(rr, "flip")
        assertTrue(f1.geo.flipH)
        assertEquals(listOf(0.1, 0.1, 0.9, 0.2, 0.8, 0.8, 0.2, 0.9), f1.geo.persp)
        assertEquals(0.5, f1.geo.aspect!!, 1e-12)
        assertEquals(listOf(0.1, 0.1, 0.9, 0.9), f1.geo.crop)
        val f2 = turnRecipe(f1, "flip")
        assertEquals(rr.geo, f2.geo); assertEquals(rr.markup, f2.markup)
        assertNull(turnRecipe(id, "rot").geo.persp)
    }

    @Test fun markupOpsInOutputPixels() {
        val pen = Mark.Line("pen", 2, 1, listOf(0.75, 0.5, 1.0, 1.0))
        val l = markupOps(listOf(pen), listOf(0.5, 0.0, 1.0, 1.0), 1000, 2000)[0] as MarkOp.Line
        near(l.pts, doubleArrayOf(500.0, 1000.0, 1000.0, 2000.0), "pts", 1e-3)
        assertEquals(0xFFE53935.toInt(), l.color); assertEquals(1f, l.alpha)
        assertEquals(0.012 * 2000, l.width.toDouble(), 1e-3)
        assertEquals(36.0, (markupOps(listOf(pen), listOf(0.0, 0.0, 1.0, 1.0), 4000, 3000)[0] as MarkOp.Line).width.toDouble(), 1e-4)
        assertEquals(3.6, (markupOps(listOf(pen), listOf(0.0, 0.0, 1.0, 1.0), 400, 300)[0] as MarkOp.Line).width.toDouble(), 1e-4)
        val hl = markupOps(listOf(Mark.Line("hl", 4, 1, listOf(0.0, 0.0))), listOf(0.0, 0.0, 1.0, 1.0), 400, 300)[0] as MarkOp.Line
        assertEquals(0.4f, hl.alpha); assertEquals(10.8, hl.width.toDouble(), 1e-4)
        val tx = markupOps(listOf(Mark.Text(0, 2, 0.5, 0.25, "Hi")), listOf(0.0, 0.0, 1.0, 1.0), 400, 300)[0] as MarkOp.Text
        near(floatArrayOf(tx.x, tx.y, tx.size), doubleArrayOf(200.0, 75.0, 33.0), "text", 1e-4)
        assertEquals(0xFFFFFFFF.toInt(), tx.color); assertEquals("Hi", tx.text)
    }

    @Test fun pasteKeepsTargetGeometryAndMarks() {
        val target = r("""{"geo":{"rot":90,"crop":[0.1,0.1,0.9,0.9]},"tone":{"bright":-50},"markup":[{"t":"pen","c":1,"w":1,"pts":[0,0]}]}""")
        val clip = copyable(r("""{"geo":{"flipH":true},"tone":{"bright":30},"color":{"sat":20},"filter":{"name":"bw","amount":60}}"""))
        val p = pasteRecipe(target, clip)
        assertEquals(target.geo, p.geo); assertEquals(target.markup, p.markup)
        assertEquals(30.0, p.tone.bright, 0.0); assertEquals(20.0, p.color.sat, 0.0); assertEquals(FilterChoice("bw", 60.0), p.filter)
    }

    @Test fun frameAspectChangesOnlyTheSize() {
        val q = "[0.1,0.1,0.9,0.1,0.9,0.9,0.1,0.9]"
        val plain = geometry(r("""{"geo":{"persp":$q}}"""), 1000, 1000, 1)
        val g = geometry(r("""{"geo":{"persp":$q,"aspect":0.5}}"""), 1000, 1000, 1)
        assertEquals(707, g.outW); assertEquals(1414, g.outH)
        near(g.m, plain.m.map { it.toDouble() }.toDoubleArray(), "m")
        assertNull(r("""{"geo":{"aspect":0.1}}""").geo.aspect)
        assertNull(r("""{"geo":{"aspect":6}}""").geo.aspect)
        assertNull(id.geo.aspect)
        assertTrue(!r("""{"geo":{"aspect":1.5}}""").isIdentity())
        val c = geometry(r("""{"geo":{"aspect":2,"crop":[0,0,0.5,1]}}"""), 1000, 1000, 1)
        assertEquals(707, c.outW); assertEquals(707, c.outH)
    }

    private fun color(s: String) = (0xFF000000 or s.substring(1).toLong(16)).toInt()

    @Test fun frozenVectorsMatchTheWebsite() {
        val vs = JSONArray(File("../../../bcc-platform/web/apps/nas/src/photos/editor/vectors/recipe-vectors.json").readText())
        assertTrue(vs.length() >= 20)
        for (i in 0 until vs.length()) {
            val v = vs.getJSONObject(i)
            val rec = Recipe.parse(v.getJSONObject("recipe"))
            val what = v.getJSONObject("recipe").toString()
            val g = geometry(rec, v.getInt("w"), v.getInt("h"), v.getInt("o"))
            assertEquals("$what outW", v.getInt("outW"), g.outW)
            assertEquals("$what outH", v.getInt("outH"), g.outH)
            near(g.m, nums(v.getJSONArray("m")), "$what m")
            val lut = toneLut(rec).map { it.toInt() and 255 }
            assertEquals("$what lut", nums(v.getJSONArray("lut")).map { it.toInt() }, lut)
            near(colorMatrix(rec), nums(v.getJSONArray("color")), "$what color")
            val e = effects(rec)
            near(floatArrayOf(e.shadows, e.highlights, e.pop, e.vignette, e.sharpen, e.denoise, e.skin, e.blue), nums(v.getJSONArray("fx")), "$what fx")
            val ops = markupOps(rec.markup, rec.geo.crop, g.outW, g.outH); val want = v.getJSONArray("ops")
            assertEquals("$what ops", want.length(), ops.size)
            for (k in ops.indices) {
                val w = want.getJSONObject(k)
                when (val op = ops[k]) {
                    is MarkOp.Line -> {
                        assertEquals("$what op$k", "line", w.getString("kind")); assertEquals(color(w.getString("color")), op.color)
                        near(floatArrayOf(op.alpha, op.width), doubleArrayOf(w.getDouble("alpha"), w.getDouble("width")), "$what op$k", 1e-3)
                        near(op.pts, nums(w.getJSONArray("pts")), "$what op$k pts", 1e-3)
                    }
                    is MarkOp.Text -> {
                        assertEquals("$what op$k", "text", w.getString("kind")); assertEquals(color(w.getString("color")), op.color)
                        assertEquals(w.getString("text"), op.text)
                        near(floatArrayOf(op.size, op.x, op.y), doubleArrayOf(w.getDouble("size"), w.getDouble("x"), w.getDouble("y")), "$what op$k", 1e-3)
                    }
                }
            }
        }
        assertTrue((0 until vs.length()).count { vs.getJSONObject(it).getJSONArray("ops").length() > 0 } >= 3)
    }
}
