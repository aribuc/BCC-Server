package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/*
 * KI tools (Stufe 4), the pure part: recipe list, erase mask, sizes, blur and compositing. No Android, no ONNX.
 * Same code as bcc-platform/web/apps/nas/src/photos/editor/ai.ts; AiTest checks both against vectors/ai-vectors.json.
 * Coordinates are 0..1 of the upright original (EXIF turn applied, before any turn, crop or perspective).
 * Pixels here are ARGB ints (Bitmap.getPixels); masks and alpha are bytes (0..255 as unsigned).
 */
data class EraseStroke(val w: Int, val pts: List<Double>)

sealed class AiStep {
    data class Erase(val strokes: List<EraseStroke>) : AiStep()
    data class Sky(val look: String, val amount: Int) : AiStep()
    data class Blur(val amount: Int) : AiStep()
    /** [at] = where it falls (x, y in 0..1), null = on the head. */
    data class Light(val amount: Int, val at: List<Double>? = null) : AiStep()
}

/** Brush diameter as part of the shorter picture side. */
val ERASE_W = doubleArrayOf(0.02, 0.05, 0.1)
private const val MAX_STROKES = 200
private const val MAX_POINTS = 2000

private fun clamp(x: Double, lo: Double, hi: Double) = min(hi, max(lo, x))
private fun num(x: Any?, d: Double = 0.0): Double = if (x is Number && x.toDouble().isFinite()) x.toDouble() else d
private fun jsRound(x: Double) = floor(x + 0.5)
private fun r4(x: Double) = jsRound(x * 1e4) / 1e4 + 0.0

private fun parseStroke(x: Any?): EraseStroke? {
    val o = x as? JSONObject ?: return null
    val w = o.opt("w"); val p = o.optJSONArray("pts")
    val wi = if (w is Number && w.toDouble() in listOf(0.0, 1.0, 2.0)) w.toInt() else return null
    if (p == null || p.length() < 2 || p.length() % 2 != 0 || p.length() > MAX_POINTS * 2) return null
    return EraseStroke(wi, List(p.length()) { r4(clamp(num(p.opt(it)), 0.0, 1.0)) })
}

private fun percent(x: Any?): Int = jsRound(clamp(num(x), 0.0, 100.0)).toInt()

private fun parseStep(o: JSONObject): AiStep? = when (o.opt("tool")) {
    "erase" -> o.optJSONArray("strokes")?.let { k -> AiStep.Erase((0 until k.length()).mapNotNull { parseStroke(k.opt(it)) }.take(MAX_STROKES)) }
    "blur" -> AiStep.Blur(percent(o.opt("amount")))
    "sky" -> (o.opt("look") as? String)?.takeIf { it in SKIES }?.let { AiStep.Sky(it, percent(o.opt("amount"))) }
    "light" -> AiStep.Light(percent(o.opt("amount")), o.optJSONArray("at")?.takeIf { it.length() == 2 }?.let { p -> List(2) { r4(clamp(num(p.opt(it)), 0.0, 1.0)) } })
    else -> null
}

/** The order the steps run in. */
private fun rank(s: AiStep) = when (s) { is AiStep.Erase -> 0; is AiStep.Sky -> 1; is AiStep.Blur -> 2; is AiStep.Light -> 3 }
private fun used(s: AiStep) = when (s) {
    is AiStep.Erase -> s.strokes.isNotEmpty()
    is AiStep.Sky -> s.amount > 0
    is AiStep.Blur -> s.amount > 0
    is AiStep.Light -> s.amount > 0
}

/** Recipe field `ai`: each tool at most once, in the order of [rank]; empty ones are left out. */
fun parseAi(x: Any?): List<AiStep> {
    val a = x as? JSONArray ?: return emptyList()
    return (0 until a.length()).mapNotNull { i -> (a.opt(i) as? JSONObject)?.let(::parseStep) }.distinctBy(::rank).filter(::used).sortedBy(::rank)
}

fun strokesJson(s: List<EraseStroke>): JSONArray = JSONArray().apply { for (k in s) put(JSONObject().put("w", k.w).put("pts", JSONArray(k.pts))) }

fun aiJson(a: List<AiStep>): JSONArray = JSONArray().apply {
    for (s in a) put(when (s) {
        is AiStep.Erase -> JSONObject().put("tool", "erase").put("strokes", strokesJson(s.strokes))
        is AiStep.Sky -> JSONObject().put("tool", "sky").put("look", s.look).put("amount", s.amount)
        is AiStep.Blur -> JSONObject().put("tool", "blur").put("amount", s.amount)
        is AiStep.Light -> JSONObject().put("tool", "light").put("amount", s.amount).also { o -> s.at?.let { o.put("at", JSONArray(it)) } }
    })
}

fun eraseOf(r: Recipe): List<EraseStroke> = r.ai.filterIsInstance<AiStep.Erase>().firstOrNull()?.strokes ?: emptyList()
fun blurOf(r: Recipe): Int = r.ai.filterIsInstance<AiStep.Blur>().firstOrNull()?.amount ?: 0
fun skyOf(r: Recipe): AiStep.Sky? = r.ai.filterIsInstance<AiStep.Sky>().firstOrNull()
fun lightOf(r: Recipe): AiStep.Light? = r.ai.filterIsInstance<AiStep.Light>().firstOrNull()
/** Sets one tool; amount 0 (or no strokes) takes it out. */
fun withStep(r: Recipe, s: AiStep): Recipe = r.copy(ai = (r.ai.filter { rank(it) != rank(s) } + s).filter(::used).sortedBy(::rank))
fun withErase(r: Recipe, strokes: List<EraseStroke>): Recipe = withStep(r, AiStep.Erase(strokes))
fun withBlur(r: Recipe, amount: Int): Recipe = withStep(r, AiStep.Blur(amount.coerceIn(0, 100)))

/** Erase mask at w x h: 255 = keep, 0 = fill. Round brush; pixel centres at (i + 0.5). */
fun strokeMask(strokes: List<EraseStroke>, w: Int, h: Int): ByteArray {
    val m = ByteArray(w * h) { -1 }
    val side = min(w, h).toDouble()
    for (s in strokes) {
        val r = (ERASE_W[s.w] * side) / 2; val r2 = r * r
        val n = s.pts.size / 2
        for (i in 0 until max(1, n - 1)) {
            val ax = s.pts[2 * i] * w; val ay = s.pts[2 * i + 1] * h
            val j = min(i + 1, n - 1)
            val bx = s.pts[2 * j] * w; val by = s.pts[2 * j + 1] * h
            val dx = bx - ax; val dy = by - ay; val len2 = dx * dx + dy * dy
            val x0 = max(0, floor(min(ax, bx) - r).toInt()); val x1 = min(w - 1, Math.ceil(max(ax, bx) + r).toInt())
            val y0 = max(0, floor(min(ay, by) - r).toInt()); val y1 = min(h - 1, Math.ceil(max(ay, by) + r).toInt())
            for (y in y0..y1) {
                val py = y + 0.5
                for (x in x0..x1) {
                    val px = x + 0.5
                    val t = if (len2 > 0) clamp(((px - ax) * dx + (py - ay) * dy) / len2, 0.0, 1.0) else 0.0
                    val ex = px - (ax + t * dx); val ey = py - (ay + t * dy)
                    if (ex * ex + ey * ey <= r2) m[y * w + x] = 0
                }
            }
        }
    }
    return m
}

/** Part of the picture MI-GAN sees, and the size it is scaled to (long side at most 512). */
data class EraseCrop(val x: Int, val y: Int, val w: Int, val h: Int, val sw: Int, val sh: Int)

/**
 * Crop around the hole: twice the hole's longer side (at least 512), inside the picture. The model's own crop adds
 * only 256 px, which leaves too little around big holes in big photos (it then fills with made-up colours).
 */
fun eraseCrop(mask: ByteArray, w: Int, h: Int): EraseCrop? {
    var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
    for (y in 0 until h) {
        val row = y * w
        for (x in 0 until w) if (mask[row + x] == 0.toByte()) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; y1 = y }
    }
    if (x1 < 0) return null
    val side = max(2 * max(x1 - x0 + 1, y1 - y0 + 1), 512)
    val cw = min(w, side); val ch = min(h, side)
    val x = jsRound((x0 + x1 + 1) / 2.0 - cw / 2.0).toInt().coerceIn(0, w - cw)
    val y = jsRound((y0 + y1 + 1) / 2.0 - ch / 2.0).toInt().coerceIn(0, h - ch)
    val k = min(1.0, 512.0 / max(cw, ch))
    return EraseCrop(x, y, cw, ch, max(1, jsRound(cw * k).toInt()), max(1, jsRound(ch * k).toInt()))
}

/** The mask inside the crop at sw x sh (nearest pixel centre). */
fun cropMask(mask: ByteArray, w: Int, c: EraseCrop): ByteArray {
    val out = ByteArray(c.sw * c.sh)
    for (j in 0 until c.sh) {
        val row = (c.y + floor(((j + 0.5) * c.h) / c.sh).toInt()) * w + c.x
        for (i in 0 until c.sw) out[j * c.sw + i] = mask[row + floor(((i + 0.5) * c.w) / c.sw).toInt()]
    }
    return out
}

/**
 * Mixes the fill into one strip of `cur`: `cur`, `fill` and `grey` (the soft edge, scaled up) hold crop rows y0 until
 * y0 + rows (c.w wide); `mask` is the whole picture (w wide, 0 = hole). The hole itself always gets the full fill.
 */
fun blendHole(cur: IntArray, fill: IntArray, grey: IntArray, mask: ByteArray, w: Int, c: EraseCrop, y0: Int, rows: Int) {
    for (y in 0 until rows) {
        val row = (c.y + y0 + y) * w + c.x
        for (x in 0 until c.w) {
            val i = y * c.w + x
            val a = if (mask[row + x] == 0.toByte()) 255 else grey[i] and 255
            if (a == 0) continue
            val o = cur[i]; val f = fill[i]
            fun ch(sh: Int) = (((o shr sh) and 255) * (255 - a) + ((f shr sh) and 255) * a + 127) / 255
            cur[i] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}

/** Eraser edge in model pixels: the hole grows by ERASE_GROW, then fades out over ERASE_FEATHER (no hard seam). */
const val ERASE_GROW = 8
const val ERASE_FEATHER = 8

/** `mask` 1 = the model fills it (hole, grown, soft edge); `alpha` 0..255 = how much of the fill goes into the picture. */
class EraseEdge(val mask: ByteArray, val alpha: ByteArray)

/** For the model's hole mask (w x h, 0 = hole). Distance is the 3-4 chamfer (units of 1/3 px), same as the website. */
fun eraseEdge(hole: ByteArray, w: Int, h: Int): EraseEdge {
    val inf = 1 shl 29
    val d = IntArray(w * h) { if (hole[it] == 0.toByte()) 0 else inf }
    fun at(x: Int, y: Int) = if (x < 0 || y < 0 || x >= w || y >= h) inf else d[y * w + x]
    for (y in 0 until h) for (x in 0 until w) {
        val i = y * w + x
        d[i] = minOf(d[i], at(x - 1, y) + 3, at(x - 1, y - 1) + 4, minOf(at(x, y - 1) + 3, at(x + 1, y - 1) + 4))
    }
    for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
        val i = y * w + x
        d[i] = minOf(d[i], at(x + 1, y) + 3, at(x + 1, y + 1) + 4, minOf(at(x, y + 1) + 3, at(x - 1, y + 1) + 4))
    }
    val g = 3 * ERASE_GROW; val f = 3 * ERASE_FEATHER
    val alpha = ByteArray(w * h); val mask = ByteArray(w * h)
    for (i in d.indices) {
        val a = if (d[i] <= g) 255 else if (d[i] >= g + f) 0 else ((g + f - d[i]) * 255 + (f shr 1)) / f
        alpha[i] = a.toByte(); mask[i] = if (a > 0) 1 else 0
    }
    return EraseEdge(mask, alpha)
}

/** MODNet input size: long side 512, both sides multiples of 32 (at least 32). */
fun modnetSize(w: Int, h: Int): Pair<Int, Int> {
    val s = 512.0 / max(w, h)
    fun f(x: Int) = max(32, jsRound((x * s) / 32).toInt() * 32)
    return if (w >= h) 512 to f(h) else f(w) to 512
}

/** Box radius for "Hintergrund unscharf": up to 2 % of the long side, at least 1. */
fun blurRadius(amount: Int, w: Int, h: Int): Int = max(1, jsRound((amount / 100.0) * 0.02 * max(w, h)).toInt())

/** MODNet found someone (or the sky model a sky) when the mean alpha is above 2 %. */
fun hasPerson(alpha: ByteArray): Boolean {
    var s = 0L
    for (a in alpha) s += a.toInt() and 255
    return s > 0.02 * 255 * alpha.size
}

/** Person (alpha) over the blurred background, ARGB in and out. */
fun composite(orig: IntArray, blurred: IntArray, alpha: ByteArray): IntArray = IntArray(alpha.size) { i ->
    val a = alpha[i].toInt() and 255; val o = orig[i]; val b = blurred[i]
    fun ch(sh: Int) = (a * ((o shr sh) and 255) + (255 - a) * ((b shr sh) and 255) + 127) / 255
    (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/** Three box passes in x and y (close to a Gauss blur), edges clamped, integer rounding the same as the website. */
fun boxBlur3(px: IntArray, w: Int, h: Int, r: Int): IntArray {
    var a = px.copyOf(); var b = IntArray(px.size)
    val win = 2 * r + 1
    fun line(src: IntArray, dst: IntArray, start: Int, step: Int, n: Int) {
        for (i in 0 until n) dst[start + i * step] = src[start + i * step] and 0xFF000000.toInt()
        for (sh in intArrayOf(16, 8, 0)) {
            var s = 0
            for (k in -r..r) s += (src[start + k.coerceIn(0, n - 1) * step] shr sh) and 255
            for (i in 0 until n) {
                dst[start + i * step] = dst[start + i * step] or (((2 * s + win) / (2 * win)) shl sh)
                s += ((src[start + min(i + r + 1, n - 1) * step] shr sh) and 255) - ((src[start + max(i - r, 0) * step] shr sh) and 255)
            }
        }
    }
    repeat(3) {
        for (y in 0 until h) line(a, b, y * w, 1, w)
        a = b.also { b = a }
        for (x in 0 until w) line(a, b, x, w, h)
        a = b.also { b = a }
    }
    return a
}

/** Eraser job for the server (bcc-inpaint): 512 x 512 RGB rows, then the mask (1 = fill). Same layout as ai.ts. */
const val ERASE_SIDE = 512
const val ERASE_REQ = ERASE_SIDE * ERASE_SIDE * 4
const val ERASE_OUT = ERASE_SIDE * ERASE_SIDE * 3

fun packErase(px: IntArray, mask: ByteArray): ByteArray {
    val n = ERASE_SIDE * ERASE_SIDE
    require(px.size == n && mask.size == n) { "Falscher Bildausschnitt" }
    val b = ByteArray(ERASE_REQ)
    for (i in 0 until n) {
        val p = px[i]
        b[3 * i] = (p shr 16).toByte(); b[3 * i + 1] = (p shr 8).toByte(); b[3 * i + 2] = p.toByte()
        b[3 * n + i] = if (mask[i].toInt() != 0) 1 else 0
    }
    return b
}

/** The server's answer (RGB) as opaque ARGB pixels. */
fun unpackErase(rgb: ByteArray): IntArray {
    require(rgb.size == ERASE_OUT) { "Falsche Antwort des Radierers" }
    return IntArray(ERASE_SIDE * ERASE_SIDE) { i ->
        (0xFF shl 24) or ((rgb[3 * i].toInt() and 255) shl 16) or ((rgb[3 * i + 1].toInt() and 255) shl 8) or (rgb[3 * i + 2].toInt() and 255)
    }
}

/** The sky model's input is SKY_SIDE x SKY_SIDE, its answer too. */
const val SKY_SIDE = 320
private fun lum(c: Int) = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
private fun u(b: Byte) = b.toInt() and 255

/** [base] = how bright the sky is (60th percentile, 1..255), [end] = where it ends (0..1 of the height). */
data class SkyInfo(val base: Int, val end: Double)

/** From the small picture and its mask. */
fun skyInfo(px: IntArray, mask: ByteArray, w: Int, h: Int): SkyInfo {
    val hist = IntArray(256)
    var n = 0; var end = 0
    for (i in 0 until w * h) {
        if (u(mask[i]) > 127) end = i / w + 1
        if (u(mask[i]) > 204) { hist[lum(px[i]).toInt()]++; n++ }
    }
    var base = 0; var seen = 0
    while (base < 255 && seen + hist[base] < 0.6 * n) seen += hist[base++]
    return SkyInfo(max(1, base), max(1, end).toDouble() / h)
}

/** The mask grown by 5 and softened by 2: how far to look for gaps between branches that the model missed. */
fun growSky(mask: ByteArray, w: Int, h: Int): ByteArray {
    fun window(src: ByteArray, r: Int, mean: Boolean) = ByteArray(w * h) { p ->
        val x = p % w; val y = p / w
        var v = 0; var n = 0
        for (j in max(0, y - r)..min(h - 1, y + r)) for (i in max(0, x - r)..min(w - 1, x + r)) {
            val m = u(src[j * w + i]); v = if (mean) v + m else max(v, m); n++
        }
        (if (mean) v / n else v).toByte()
    }
    return window(window(mask, 5, false), 2, true)
}

/** Per look: colour at the top, at the horizon, of bright clouds, and the light on everything below. */
private val SKIES = mapOf(
    "blue" to arrayOf(doubleArrayOf(52.0, 112.0, 190.0), doubleArrayOf(150.0, 196.0, 232.0), doubleArrayOf(255.0, 250.0, 244.0), doubleArrayOf(1.0, 1.0, 1.0)),
    "sunset" to arrayOf(doubleArrayOf(88.0, 74.0, 132.0), doubleArrayOf(255.0, 158.0, 84.0), doubleArrayOf(255.0, 214.0, 170.0), doubleArrayOf(1.0, 0.86, 0.74)),
)

/**
 * New sky for the rows from [y0] on, in place ([px] has mask.size used pixels). The old sky's light and dark stay (clouds, and
 * dark twigs inside the mask); pale grey next to the sky counts as sky too, that is what shines through branches.
 */
fun skyMix(px: IntArray, mask: ByteArray, wide: ByteArray, w: Int, h: Int, y0: Int, look: String, amount: Int, info: SkyInfo) {
    val (top, low, cloud, ground) = SKIES.getValue(look)
    val k = amount / 100.0
    for (p in mask.indices) {
        val v = px[p]
        val r = (v shr 16) and 255; val g = (v shr 8) and 255; val b = v and 255
        val rel = lum(v) / info.base
        val gap = u(wide[p]) / 255.0 * clamp((rel - 0.62) / 0.2, 0.0, 1.0) * (1 - min(1.0, (max(r, max(g, b)) - min(r, min(g, b))) / 60.0))
        val m = max(u(mask[p]) / 255.0, gap)
        val t = min(1.0, (y0 + p / w) / (info.end * h))
        val c = clamp((rel - 1) * 2.2, 0.0, 1.0); val d = min(1.0, rel).pow(1.25) * (1 - c)
        fun ch(o: Int, j: Int): Int {
            val sky = (top[j] * (1 - t) + low[j] * t) * d + cloud[j] * c
            return (o + (o * ground[j] * (1 - m) + sky * m - o) * k + 0.5).toInt().coerceIn(0, 255)
        }
        px[p] = (0xFF shl 24) or (ch(r, 0) shl 16) or (ch(g, 1) shl 8) or ch(b, 2)
    }
}

/** Where the head probably is (0..1): the middle of the top 18 % of the person. */
fun headOf(alpha: ByteArray, w: Int, h: Int): List<Double> {
    val rows = (0 until h).filter { y -> (0 until w).count { u(alpha[y * w + it]) > 127 } > 0.02 * w }
    if (rows.isEmpty()) return listOf(0.5, 0.5)
    val y0 = rows.first(); val band = 0.18 * (rows.last() - y0)
    var sum = 0.0; var n = 0
    for (y in y0..floor(y0 + band).toInt()) for (x in 0 until w) if (u(alpha[y * w + x]) > 127) { sum += x + 0.5; n++ }
    return listOf(sum / n / w, (y0 + 0.6 * band) / h)
}

/** Portrait light on the rows from [y0] on, in place: a soft round lamp at [at] that only falls on the person. Black stays black. */
fun lightMix(px: IntArray, alpha: ByteArray, w: Int, h: Int, y0: Int, amount: Int, at: List<Double>) {
    val r = 0.5 * min(w, h); val r2 = r * r
    for (p in alpha.indices) {
        if (alpha[p] == 0.toByte()) continue
        val dx = p % w + 0.5 - at[0] * w; val dy = y0 + p / w + 0.5 - at[1] * h
        val f = 1 - (dx * dx + dy * dy) / r2
        if (f <= 0) continue
        val v = px[p]; val l = lum(v) / 255
        val g = amount / 100.0 * f * f * (u(alpha[p]) / 255.0) * clamp((l - 0.02) / 0.15, 0.0, 1.0)
        if (g == 0.0) continue
        val s = (1 - (1 - min(1.0, l)).pow(1 + 1.6 * g)) / l
        fun ch(sh: Int) = (min(255.0, ((v shr sh) and 255) * s) + 0.5).toInt() shl sh
        px[p] = (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }
}
