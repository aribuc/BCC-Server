package de.bcc.fotos.editor

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Stabilising (stage 3b), the pure computing part: measure the motion between two small brightness pictures,
 * smooth the path of the camera and make a correction per frame from it. Everything in pixels of the small picture,
 * centre = (0, 0), y downwards, rotation in radians (positive = clockwise on the screen).
 * Decoding is in StabilizeFrames.kt, applying it in VideoExport.kt.
 */
class Luma(val w: Int, val h: Int, val px: ByteArray)

/** How far the content moves from one frame to the next: point p goes to p + (dx, dy) + da * (-py, px). */
data class Motion(val dx: Double, val dy: Double, val da: Double)

/** A frame is moved and turned by this much, so that it looks calm. */
data class Correction(val dx: Double, val dy: Double, val da: Double)

const val STAB_ZOOM = 1.1
const val MAX_TURN = 0.03
private const val BLOCK = 16
private const val SEARCH = 10
private const val COLS = 8
private const val ROWS = 5
private const val MIN_VAR = 30.0

/** Turn the small picture the way the container demands for showing (90/180/270 clockwise). */
fun turnLuma(l: Luma, deg: Int): Luma {
    val d = ((deg % 360) + 360) % 360
    if (d == 0) return l
    val w = l.w
    val h = l.h
    val nw = if (d == 180) w else h
    val nh = if (d == 180) h else w
    val out = ByteArray(w * h)
    for (y in 0 until nh) for (x in 0 until nw) {
        val (sx, sy) = when (d) {
            90 -> y to (h - 1 - x)
            180 -> (w - 1 - x) to (h - 1 - y)
            else -> (w - 1 - y) to x
        }
        out[y * nw + x] = l.px[sy * w + sx]
    }
    return Luma(nw, nh, out)
}

private fun sad(a: Luma, b: Luma, x0: Int, y0: Int, u: Int, v: Int): Int {
    var s = 0
    for (y in 0 until BLOCK) {
        val ra = (y0 + y) * a.w + x0
        val rb = (y0 + y + v) * b.w + x0 + u
        for (x in 0 until BLOCK) s += abs((a.px[ra + x].toInt() and 255) - (b.px[rb + x].toInt() and 255))
    }
    return s
}

private fun variance(a: Luma, x0: Int, y0: Int): Double {
    var s = 0.0
    var q = 0.0
    for (y in 0 until BLOCK) for (x in 0 until BLOCK) {
        val p = (a.px[(y0 + y) * a.w + x0 + x].toInt() and 255).toDouble()
        s += p
        q += p * p
    }
    val n = (BLOCK * BLOCK).toDouble()
    return q / n - (s / n) * (s / n)
}

/** Subpixels from three values around the minimum (parabola). */
private fun sub(l: Int, c: Int, r: Int): Double {
    val d = l - 2 * c + r
    return if (d <= 0) 0.0 else ((l - r) / (2.0 * d)).coerceIn(-0.5, 0.5)
}

/** Motion from `a` to `b` (same size). Without enough structure: no motion. */
fun estimateMotion(a: Luma, b: Luma): Motion {
    val m = SEARCH + 1
    if (a.w < BLOCK + 2 * m || a.h < BLOCK + 2 * m) return Motion(0.0, 0.0, 0.0)
    val pts = ArrayList<DoubleArray>() // x, y (from the centre), dx, dy
    for (r in 0 until ROWS) for (c in 0 until COLS) {
        val x0 = m + ((a.w - BLOCK - 2 * m) * c) / (COLS - 1)
        val y0 = m + ((a.h - BLOCK - 2 * m) * r) / (ROWS - 1)
        if (variance(a, x0, y0) < MIN_VAR) continue
        // coarsely in steps of two, then finely
        var bu = 0
        var bv = 0
        var best = Int.MAX_VALUE
        for (v in -SEARCH..SEARCH step 2) for (u in -SEARCH..SEARCH step 2) {
            val s = sad(a, b, x0, y0, u, v)
            if (s < best) { best = s; bu = u; bv = v }
        }
        val cu = bu
        val cv = bv
        for (dv in -1..1) for (du in -1..1) {
            val u = cu + du
            val v = cv + dv
            if (abs(u) > SEARCH || abs(v) > SEARCH || (du == 0 && dv == 0)) continue
            val s = sad(a, b, x0, y0, u, v)
            if (s < best) { best = s; bu = u; bv = v }
        }
        if (abs(bu) >= SEARCH || abs(bv) >= SEARCH) continue // at the edge: uncertain
        val fx = bu + sub(sad(a, b, x0, y0, bu - 1, bv), best, sad(a, b, x0, y0, bu + 1, bv))
        val fy = bv + sub(sad(a, b, x0, y0, bu, bv - 1), best, sad(a, b, x0, y0, bu, bv + 1))
        pts += doubleArrayOf(x0 + BLOCK / 2.0 - a.w / 2.0, y0 + BLOCK / 2.0 - a.h / 2.0, fx, fy)
    }
    var use: List<DoubleArray> = pts
    repeat(2) {
        val f = fit(use) ?: return Motion(0.0, 0.0, 0.0)
        val keep = use.filter { p -> abs(p[2] - (f.dx - f.da * p[1])) < 1.5 && abs(p[3] - (f.dy + f.da * p[0])) < 1.5 }
        if (keep.size == use.size) return f
        use = keep
    }
    return fit(use) ?: Motion(0.0, 0.0, 0.0)
}

/** Least squares for dx = tx - a*y, dy = ty + a*x. */
private fun fit(p: List<DoubleArray>): Motion? {
    if (p.size < 4) return null
    val n = p.size.toDouble()
    val mx = p.sumOf { it[0] } / n
    val my = p.sumOf { it[1] } / n
    val mu = p.sumOf { it[2] } / n
    val mv = p.sumOf { it[3] } / n
    var num = 0.0
    var den = 0.0
    for (q in p) {
        val x = q[0] - mx
        val y = q[1] - my
        num += x * (q[3] - mv) - y * (q[2] - mu)
        den += x * x + y * y
    }
    val a = if (den > 1e-9) num / den else 0.0
    return Motion(mu + a * my, mv - a * mx, a)
}

/**
 * Correction per frame (motions + 1 of them): sum up the path, moving average over about 1 s (mirrored at the start and
 * the end, so a calm pan stays unchanged), correction = smoothed - real, limited to the margin of the zoom.
 */
fun stabilize(motions: List<Motion>, w: Int, h: Int, fps: Double, zoom: Double = STAB_ZOOM): List<Correction> {
    val n = motions.size + 1
    val path = Array(3) { DoubleArray(n) }
    motions.forEachIndexed { i, m ->
        path[0][i + 1] = path[0][i] + m.dx
        path[1][i + 1] = path[1][i] + m.dy
        path[2][i + 1] = path[2][i] + m.da
    }
    val r = max(1, (fps * 0.5).roundToInt())
    fun at(p: DoubleArray, k: Int): Double = when {
        k < 0 -> 2 * p[0] - p[minOf(-k, n - 1)]
        k > n - 1 -> 2 * p[n - 1] - p[maxOf(2 * (n - 1) - k, 0)]
        else -> p[k]
    }
    val hw = w / 2.0
    val hh = h / 2.0
    return List(n) { i ->
        val c = DoubleArray(3) { d ->
            var s = 0.0
            for (j in -r..r) s += at(path[d], i + j)
            s / (2 * r + 1) - path[d][i]
        }
        val a = c[2].coerceIn(-MAX_TURN, MAX_TURN)
        val bx = (hw - (hw * cos(a) + hh * abs(sin(a))) / zoom).coerceAtLeast(0.0)
        val by = (hh - (hh * cos(a) + hw * abs(sin(a))) / zoom).coerceAtLeast(0.0)
        Correction(c[0].coerceIn(-bx, bx), c[1].coerceIn(-by, by), a)
    }
}

/** The correction as a 3x3 matrix (rows, like android.graphics.Matrix.setValues) in NDC (y up), with zoom. */
fun ndcMatrix(c: Correction, w: Int, h: Int, zoom: Double): FloatArray {
    val co = cos(c.da) * zoom
    val si = sin(c.da) * zoom
    return floatArrayOf(
        co.toFloat(), (si * h / w).toFloat(), (zoom * c.dx / (w / 2.0)).toFloat(),
        (-si * w / h).toFloat(), co.toFloat(), (-zoom * c.dy / (h / 2.0)).toFloat(),
        0f, 0f, 1f,
    )
}

/** Correction for a point in time (µs): the nearest measured frame. `t` ascending, as long as `c`. */
fun correctionAt(c: List<Correction>, t: LongArray, us: Long): Correction {
    var i = java.util.Arrays.binarySearch(t, us)
    if (i >= 0) return c[i]
    i = -i - 1
    if (i <= 0) return c[0]
    if (i >= t.size) return c[t.size - 1]
    return if (us - t[i - 1] <= t[i] - us) c[i - 1] else c[i]
}
