package de.bcc.fotos.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Same cases as collage.test.ts on the website. */
class CollageTest {
    private fun near(a: Double, b: Double, what: String, tol: Double = 1e-9) = assertTrue("$what: $a != $b", abs(a - b) <= tol)

    @Test fun everyCountHasTwoLayoutsWithThatManyCells() {
        for (n in 2..9) {
            val ls = COLLAGE_LAYOUTS.getValue(n)
            assertEquals("layouts for $n", 2, ls.size)
            ls.forEachIndexed { i, l -> assertEquals("cells in $n/$i", n, l.size) }
        }
    }

    @Test fun everyLayoutCoversTheSquare() {
        for (n in 2..9) COLLAGE_LAYOUTS.getValue(n).forEachIndexed { li, l ->
            var sum = 0.0
            for (c in l) {
                assertTrue("$n/$li out of range", c.x > -1e-9 && c.y > -1e-9 && c.x + c.w < 1 + 1e-9 && c.y + c.h < 1 + 1e-9 && c.w > 0 && c.h > 0)
                sum += c.w * c.h
            }
            near(sum, 1.0, "$n/$li area")
            for (i in l.indices) for (j in i + 1 until l.size) {
                val a = l[i]; val b = l[j]
                val ox = min(a.x + a.w, b.x + b.w) - max(a.x, b.x)
                val oy = min(a.y + a.h, b.y + b.h) - max(a.y, b.y)
                assertTrue("$n/$li: $i and $j overlap", !(ox > 1e-9 && oy > 1e-9))
            }
        }
    }

    @Test fun cellRectsWithBorderKeep45px() {
        for (n in 2..9) COLLAGE_LAYOUTS.getValue(n).forEachIndexed { li, l ->
            val r = cellRects(l, 3000, true)
            for (q in r) assertTrue("$n/$li border: ${q.toList()}", q[0] >= 45 && q[1] >= 45 && q[0] + q[2] <= 2955 && q[1] + q[3] <= 2955)
            for (i in r.indices) for (j in i + 1 until r.size) {
                val a = r[i]; val b = r[j]
                val gx = max(a[0], b[0]) - min(a[0] + a[2], b[0] + b[2])
                val gy = max(a[1], b[1]) - min(a[1] + a[3], b[1] + b[3])
                assertTrue("$n/$li gap $i/$j", max(gx, gy) >= 45)
            }
        }
    }

    @Test fun cellRectsWithoutBorderEdgeToEdge() {
        assertEquals(listOf(listOf(0, 0, 1500, 3000), listOf(1500, 0, 1500, 3000)), cellRects(COLLAGE_LAYOUTS.getValue(2)[0], 3000, false).map { it.toList() })
    }

    @Test fun panoramaFillsTallCell() {
        val s = cellSource(4000, 1000, 500.0, 1000.0, 1.0, 0.5, 0.5)
        near(s[2] / s[3], 0.5, "ratio")
        assertEquals(listOf(1750.0, 0.0, 500.0, 1000.0), s.toList())
    }

    @Test fun zoomAndEdges() {
        near(cellSource(4000, 1000, 500.0, 1000.0, 2.0, 0.5, 0.5)[2], 250.0, "zoom sw")
        assertEquals(0.0, cellSource(4000, 1000, 500.0, 1000.0, 1.0, 0.0, 0.5)[0], 0.0)
        val r = cellSource(4000, 1000, 500.0, 1000.0, 1.0, 1.0, 0.5)
        near(r[0] + r[2], 4000.0, "right edge")
        val tall = cellSource(900, 1600, 1000.0, 500.0, 1.0, 0.5, 1.0)
        near(tall[2] / tall[3], 2.0, "tall ratio")
        near(tall[1] + tall[3], 1600.0, "tall bottom")
    }

    @Test fun collageNameLocalTime() {
        val c = Calendar.getInstance().apply { set(2026, 11, 1, 17, 5, 9) }
        assertEquals("Collage_20261201_170509.jpg", collageName(c.time))
    }
}
