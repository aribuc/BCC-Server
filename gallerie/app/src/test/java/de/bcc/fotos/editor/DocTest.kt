package de.bcc.fotos.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Same cases as bcc-platform/web/apps/nas/src/photos/editor/doc.test.ts. */
class DocTest {
    private fun nearQuad(got: DoubleArray?, want: DoubleArray, what: String, tol: Double = 0.03) {
        assertNotNull("$what: no document found", got)
        for (i in want.indices) assertEquals("$what[$i] ${got!!.toList()}", want[i], got[i], tol)
    }

    /** Grey picture: `paper` inside the quad (TL, TR, BR, BL in 0..1), `back` outside, plus +-noise (fixed seed). */
    private fun synth(w: Int, h: Int, quad: DoubleArray?, paper: Int, back: Int, noise: Int): ByteArray {
        var seed = 12345L
        fun rnd(): Double { seed = (seed * 1103515245L + 12345L) % 2147483648L; return seed / 2147483648.0 }
        fun inside(x: Double, y: Double): Boolean {
            if (quad == null) return false
            for (i in 0 until 4) {
                val ax = quad[i * 2] * w; val ay = quad[i * 2 + 1] * h
                val bx = quad[(i * 2 + 2) % 8] * w; val by = quad[(i * 2 + 3) % 8] * h
                if ((bx - ax) * (y - ay) - (by - ay) * (x - ax) < 0) return false
            }
            return true
        }
        val out = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val v = (if (inside(x + 0.5, y + 0.5)) paper else back) + (rnd() * 2 - 1) * noise
            out[y * w + x] = max(0, min(255, v.roundToInt())).toByte()
        }
        return out
    }
    private fun turned(cx: Double, cy: Double, hw: Double, hh: Double, deg: Double, w: Int, h: Int): DoubleArray {
        val a = deg * Math.PI / 180; val c = cos(a); val s = sin(a)
        return listOf(-hw to -hh, hw to -hh, hw to hh, -hw to hh)
            .flatMap { (dx, dy) -> listOf((cx + dx * c - dy * s) / w, (cy + dx * s + dy * c) / h) }.toDoubleArray()
    }

    @Test fun movingACornerKeepsTheDocumentShape() {
        val found = Recipe.parse(org.json.JSONObject("""{"geo":{"persp":[0.3,0.1,0.7,0.1,0.72,0.694,0.28,0.694],"aspect":0.707}}"""))
        val q = listOf(0.0, 0.0, 1.0, 0.0, 1.0, 0.5, 0.0, 0.5)
        val m = moveQuad(found, q, 400, 200)
        assertEquals(q, m.geo.persp)
        assertEquals(4.0, m.geo.aspect!!, 1e-9)
        val free = moveQuad(Recipe(), q, 400, 200)
        assertNull(free.geo.aspect); assertEquals(q, free.geo.persp)
    }

    @Test fun straightSheetOnDarkTable() {
        val q = doubleArrayOf(0.2, 0.15, 0.8, 0.15, 0.8, 0.85, 0.2, 0.85)
        nearQuad(findDocument(synth(240, 180, q, 230, 60, 20), 240, 180), q, "straight")
    }

    @Test fun sheetTurnedBy15Degrees() {
        val q = turned(120.0, 90.0, 60.0, 70.0, 15.0, 240, 180)
        nearQuad(findDocument(synth(240, 180, q, 220, 50, 25), 240, 180), q, "turned")
    }

    @Test fun sheetSeenAtAnAngle() {
        val q = doubleArrayOf(0.3, 0.12, 0.72, 0.18, 0.86, 0.88, 0.12, 0.82)
        nearQuad(findDocument(synth(256, 192, q, 240, 90, 15), 256, 192), q, "trapezoid")
    }

    @Test fun a4AspectInSlightPerspective() {
        assertEquals(0.707, docAspect(doubleArrayOf(0.3, 0.1, 0.7, 0.1, 0.72, 0.694, 0.28, 0.694), 1000, 1000), 0.05)
        assertEquals(4.0, docAspect(doubleArrayOf(0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0), 400, 100), 1e-9)
    }

    @Test fun noSheet() {
        assertNull("bright", findDocument(synth(200, 150, null, 0, 230, 5), 200, 150))
        assertNull("dark", findDocument(synth(200, 150, null, 0, 30, 5), 200, 150))
        assertNull("noise", findDocument(synth(200, 150, null, 0, 128, 127), 200, 150))
        assertNull("full", findDocument(synth(200, 150, doubleArrayOf(0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0), 230, 40, 10), 200, 150))
    }

    @Test fun smallSheetIsNotADocument() {
        val q = doubleArrayOf(0.4, 0.4, 0.6, 0.4, 0.6, 0.6, 0.4, 0.6)
        assertNull(findDocument(synth(200, 150, q, 230, 40, 10), 200, 150))
    }

    @Test fun brightSkyCoveringAWholeEdgeIsNotADocument() {
        assertNull("sky", findDocument(synth(240, 180, doubleArrayOf(0.0, 0.0, 1.0, 0.0, 1.0, 0.55, 0.0, 0.55), 200, 70, 10), 240, 180))
        assertNull("left half", findDocument(synth(240, 180, doubleArrayOf(0.0, 0.0, 0.5, 0.0, 0.5, 1.0, 0.0, 1.0), 220, 50, 10), 240, 180))
        assertNull("band", findDocument(synth(240, 180, doubleArrayOf(0.0, 0.3, 1.0, 0.3, 1.0, 0.65, 0.0, 0.65), 210, 60, 10), 240, 180))
    }

    @Test fun sheetTouchingOneEdgeInPartIsStillFound() {
        val q = doubleArrayOf(0.15, 0.0, 0.6, 0.0, 0.6, 0.8, 0.15, 0.8)
        nearQuad(findDocument(synth(240, 180, q, 230, 60, 10), 240, 180), q, "edge", 0.04)
    }
}
