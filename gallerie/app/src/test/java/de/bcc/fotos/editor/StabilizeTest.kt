package de.bcc.fotos.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Stage 3b: measure the motion, smooth the path, correction as a matrix. */
class StabilizeTest {
    private val w = 256
    private val h = 144

    /** Smooth pattern with structure everywhere; (ox, oy) moves, a turns around the centre (content of the picture). */
    private fun scene(ox: Double = 0.0, oy: Double = 0.0, a: Double = 0.0): Luma {
        val px = ByteArray(w * h)
        val cx = w / 2.0; val cy = h / 2.0
        for (y in 0 until h) for (x in 0 until w) {
            // Point in the picture -> point in the scene (content turned by +a and moved by (ox, oy))
            val qx = x - cx - ox; val qy = y - cy - oy
            val sx = cos(a) * qx + sin(a) * qy; val sy = -sin(a) * qx + cos(a) * qy
            val v = 128 + 40 * sin(sx / 5.3) * cos(sy / 4.1) + 35 * sin((sx + 2 * sy) / 9.7) + 25 * cos((sx * 0.7 - sy) / 3.9)
            px[y * w + x] = v.toInt().coerceIn(0, 255).toByte()
        }
        return Luma(w, h, px)
    }

    @Test fun measuresAShift() {
        val m = estimateMotion(scene(), scene(3.0, -2.0))
        assertEquals(3.0, m.dx, 0.25); assertEquals(-2.0, m.dy, 0.25); assertEquals(0.0, m.da, 0.002)
    }

    @Test fun measuresHalfPixels() {
        val m = estimateMotion(scene(), scene(1.5, 0.5))
        assertEquals(1.5, m.dx, 0.25); assertEquals(0.5, m.dy, 0.25)
    }

    @Test fun measuresASmallTurn() {
        val m = estimateMotion(scene(), scene(a = 0.01))
        assertEquals(0.01, m.da, 0.003); assertEquals(0.0, m.dx, 0.3); assertEquals(0.0, m.dy, 0.3)
    }

    @Test fun flatPictureGivesNoMotion() {
        val flat = Luma(w, h, ByteArray(w * h) { 90 })
        assertEquals(Motion(0.0, 0.0, 0.0), estimateMotion(flat, flat))
    }

    @Test fun steadyPanIsLeftAlone() {
        val c = stabilize(List(60) { Motion(2.0, 0.0, 0.0) }, w, h, fps = 30.0)
        assertEquals(61, c.size)
        c.forEach { assertEquals(0.0, it.dx, 1e-6); assertEquals(0.0, it.dy, 1e-6) }
    }

    @Test fun shakeIsTakenOut() {
        val shake = List(90) { i -> Motion(if (i % 2 == 0) 3.0 else -3.0, if (i % 3 == 0) 2.0 else -1.0, 0.0) }
        val c = stabilize(shake, w, h, fps = 30.0)
        var px = 0.0; var py = 0.0
        val pos = mutableListOf(Pair(c[0].dx, c[0].dy))
        shake.forEachIndexed { i, m -> px += m.dx; py += m.dy; pos += Pair(px + c[i + 1].dx, py + c[i + 1].dy) }
        // After the correction the position hardly changes any more from frame to frame.
        for (i in 16 until pos.size - 16) {
            assertTrue("x $i", abs(pos[i].first - pos[i - 1].first) < 0.5)
            assertTrue("y $i", abs(pos[i].second - pos[i - 1].second) < 0.5)
        }
    }

    @Test fun correctionStaysInsideTheZoomBorder() {
        val wild = List(60) { i -> Motion(if (i < 30) 15.0 else -15.0, 9.0, if (i % 2 == 0) 0.08 else -0.08) }
        stabilize(wild, w, h, fps = 30.0, zoom = 1.1).forEach { k ->
            assertTrue(abs(k.da) <= MAX_TURN + 1e-9)
            val hw = w / 2.0; val hh = h / 2.0
            assertTrue("x", abs(k.dx) + (hw * cos(k.da) + hh * abs(sin(k.da))) / 1.1 <= hw + 1e-6)
            assertTrue("y", abs(k.dy) + (hh * cos(k.da) + hw * abs(sin(k.da))) / 1.1 <= hh + 1e-6)
        }
    }

    @Test fun ndcMatrixZoomsAndShifts() {
        // no correction: only 10 % larger
        assertArrayEquals(floatArrayOf(1.1f, 0f, 0f, 0f, 1.1f, 0f, 0f, 0f, 1f), ndcMatrix(Correction(0.0, 0.0, 0.0), 200, 100, 1.1))
        // 10 px to the right and 10 px down (picture y points down, NDC y points up)
        val m = ndcMatrix(Correction(10.0, 10.0, 0.0), 200, 100, 1.0)
        assertEquals(0.1f, m[2], 1e-6f); assertEquals(-0.2f, m[5], 1e-6f)
        // Rotation: a point (50 px right of the centre) moves down by a (picture y), so NDC y is negative
        val r = ndcMatrix(Correction(0.0, 0.0, 0.1), 200, 100, 1.0)
        val x = 0.5f; val y = 0f // NDC of (50 px, 0)
        val ox = r[0] * x + r[1] * y + r[2]; val oy = r[3] * x + r[4] * y + r[5]
        assertEquals((50 * cos(0.1) / 100).toFloat(), ox, 1e-5f)
        assertEquals((-50 * sin(0.1) / 50).toFloat(), oy, 1e-5f)
    }

    @Test fun correctionAtTimePicksTheNearestFrame() {
        val c = listOf(Correction(1.0, 0.0, 0.0), Correction(2.0, 0.0, 0.0), Correction(3.0, 0.0, 0.0))
        val t = longArrayOf(0, 33_000, 66_000)
        assertEquals(1.0, correctionAt(c, t, -5_000).dx, 0.0)
        assertEquals(2.0, correctionAt(c, t, 40_000).dx, 0.0)
        assertEquals(3.0, correctionAt(c, t, 99_000).dx, 0.0)
    }

    @Test fun lumaTurnsWithTheContainer() {
        val l = Luma(3, 2, byteArrayOf(1, 2, 3, 4, 5, 6))
        val r = turnLuma(l, 90)
        assertEquals(2, r.w); assertEquals(3, r.h)
        assertArrayEquals(byteArrayOf(4, 1, 5, 2, 6, 3), r.px)
        assertArrayEquals(byteArrayOf(6, 5, 4, 3, 2, 1), turnLuma(l, 180).px)
        assertArrayEquals(byteArrayOf(3, 6, 2, 5, 1, 4), turnLuma(l, 270).px)
    }

    private fun assertArrayEquals(a: FloatArray, b: FloatArray) = org.junit.Assert.assertArrayEquals(a, b, 1e-6f)
    private fun assertArrayEquals(a: ByteArray, b: ByteArray) = org.junit.Assert.assertArrayEquals(a, b)
}
