package de.bcc.fotos.editor

import kotlin.math.hypot
import kotlin.math.max

/*
 * „Dokument“: findet ein helles Blatt auf dunklerem Grund. Gleicher Ablauf wie
 * bcc-platform/web/apps/nas/src/photos/editor/doc.ts: 3x3-Weichzeichnen -> Otsu-Schwelle -> größte helle Fläche
 * (4er-Nachbarn) -> Ecken = äußerste Punkte von x+y und x-y. null, wenn die zwei Grauklassen zu nah sind (kein Blatt)
 * die Fläche unter 20 % / über 97 % des Bildes liegt, 80 % oder mehr einer Bildkante bedeckt oder von einer Kante
 * bis zur gegenüberliegenden reicht (Himmel, Wand).
 */

private const val MIN_AREA = 0.2
private const val MAX_AREA = 0.97
private const val MIN_CONTRAST = 40.0
private const val MAX_EDGE = 0.8

private fun blur3(g: ByteArray, w: Int, h: Int): IntArray {
    val out = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        var s = 0; var n = 0
        for (dy in -1..1) {
            val yy = y + dy; if (yy < 0 || yy >= h) continue
            for (dx in -1..1) { val xx = x + dx; if (xx < 0 || xx >= w) continue; s += g[yy * w + xx].toInt() and 255; n++ }
        }
        out[y * w + x] = Math.floor(s.toDouble() / n + 0.5).toInt()
    }
    return out
}

/** Otsu: Schwelle mit der größten Varianz zwischen den Klassen, dazu der Abstand der beiden Klassenmittel. */
private fun otsu(g: IntArray): Pair<Int, Double> {
    val hist = DoubleArray(256)
    for (v in g) hist[v]++
    val total = g.size.toDouble()
    var sumAll = 0.0; for (i in 0 until 256) sumAll += i * hist[i]
    var n0 = 0.0; var sum0 = 0.0; var best = -1.0; var thr = 0; var gap = 0.0
    for (t in 0 until 255) {
        n0 += hist[t]; sum0 += t * hist[t]
        val n1 = total - n0
        if (n0 == 0.0 || n1 == 0.0) continue
        val m0 = sum0 / n0; val m1 = (sumAll - sum0) / n1; val v = n0 * n1 * (m1 - m0) * (m1 - m0)
        if (v > best) { best = v; thr = t; gap = m1 - m0 }
    }
    return thr to gap
}

/** Viereck TL, TR, BR, BL in 0..1 des Bildes, oder null, wenn kein klares Blatt da ist. */
fun findDocument(gray: ByteArray, w: Int, h: Int): DoubleArray? {
    if (w < 8 || h < 8 || gray.size < w * h) return null
    val g = blur3(gray, w, h)
    val (thr, gap) = otsu(g)
    if (gap < MIN_CONTRAST) return null
    val n = w * h
    val label = IntArray(n) { -1 }; val stack = IntArray(n)
    var bestLabel = -1; var bestSize = 0; var next = 0
    for (start in 0 until n) {
        if (g[start] <= thr || label[start] >= 0) continue
        var sp = 0; var size = 0
        stack[sp++] = start; label[start] = next
        while (sp > 0) {
            val i = stack[--sp]; val x = i % w; size++
            for (j in intArrayOf(if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1, i - w, i + w)) {
                if (j in 0 until n && label[j] < 0 && g[j] > thr) { label[j] = next; stack[sp++] = j }
            }
        }
        if (size > bestSize) { bestSize = size; bestLabel = next }
        next++
    }
    val area = bestSize.toDouble() / n
    if (area < MIN_AREA || area > MAX_AREA) return null
    var top = 0; var bottom = 0; var left = 0; var right = 0
    for (x in 0 until w) { if (label[x] == bestLabel) top++; if (label[(h - 1) * w + x] == bestLabel) bottom++ }
    for (y in 0 until h) { if (label[y * w] == bestLabel) left++; if (label[y * w + w - 1] == bestLabel) right++ }
    if (max(top, bottom) >= MAX_EDGE * w || max(left, right) >= MAX_EDGE * h) return null
    if ((top > 0 && bottom > 0) || (left > 0 && right > 0)) return null
    var tl = Double.POSITIVE_INFINITY; var br = Double.NEGATIVE_INFINITY
    var tr = Double.NEGATIVE_INFINITY; var bl = Double.POSITIVE_INFINITY
    val c = DoubleArray(8)
    for (i in 0 until n) {
        if (label[i] != bestLabel) continue
        val x = (i % w) + 0.5; val y = (i / w) + 0.5
        if (x + y < tl) { tl = x + y; c[0] = x; c[1] = y }
        if (x - y > tr) { tr = x - y; c[2] = x; c[3] = y }
        if (x + y > br) { br = x + y; c[4] = x; c[5] = y }
        if (x - y < bl) { bl = x - y; c[6] = x; c[7] = y }
    }
    return DoubleArray(8) { c[it] / (if (it % 2 == 1) h else w) }
}

/** Breite / Höhe des Blatts in Pixeln: Mittel der zwei Breiten durch Mittel der zwei Höhen. */
fun docAspect(quad: DoubleArray, w: Int, h: Int): Double {
    fun px(k: Int) = quad[k * 2] * w to quad[k * 2 + 1] * h
    fun d(a: Pair<Double, Double>, b: Pair<Double, Double>) = hypot(a.first - b.first, a.second - b.second)
    val tl = px(0); val tr = px(1); val br = px(2); val bl = px(3)
    return (d(tl, tr) + d(bl, br)) / max(1e-9, d(tl, bl) + d(tr, br))
}

/** A corner was moved. A found document (it has a shape) keeps the shape of the moved sheet; a free perspective fix stays free. */
fun moveQuad(r: Recipe, quad: List<Double>, w: Int, h: Int): Recipe =
    Recipe.parse(r.copy(geo = r.geo.copy(persp = quad, aspect = r.geo.aspect?.let { docAspect(quad.toDoubleArray(), w, h) })).toJson())
