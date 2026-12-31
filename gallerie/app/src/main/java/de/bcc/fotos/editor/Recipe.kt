package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * Editor recipe (version 1) and the numbers the renderer needs. Pure functions.
 * Same formulas as bcc-platform/web/apps/nas/src/photos/editor/recipe.ts; RecipeTest checks both against
 * vectors/recipe-vectors.json. Change a formula there first, regenerate the vectors, then port it here.
 */

data class Geo(
    val rot: Int = 0,
    val straighten: Double = 0.0,
    val flipH: Boolean = false,
    val crop: List<Double> = listOf(0.0, 0.0, 1.0, 1.0),
    val persp: List<Double>? = null,
    /** width/height of the frame after the perspective step (set by "Dokument"), null = the picture's own */
    val aspect: Double? = null,
)

/** Drawing on the photo. Points are in the frame (0..1 of the turned, straightened, perspective-corrected picture, before crop). */
sealed class Mark {
    abstract val c: Int
    /** t = "pen" or "hl" (Textmarker) */
    data class Line(val t: String, override val c: Int, val w: Int, val pts: List<Double>) : Mark()
    data class Text(override val c: Int, val s: Int, val x: Double, val y: Double, val text: String) : Mark()
}

/** Draw commands in output pixels (see markupOps). Text (x, y) is the centre of the text. */
sealed class MarkOp {
    class Line(val color: Int, val alpha: Float, val width: Float, val pts: FloatArray) : MarkOp()
    class Text(val color: Int, val size: Float, val x: Float, val y: Float, val text: String) : MarkOp()
}

data class Tone(
    val bright: Double = 0.0, val contrast: Double = 0.0, val highlights: Double = 0.0,
    val shadows: Double = 0.0, val white: Double = 0.0, val black: Double = 0.0,
) {
    operator fun get(k: String): Double = when (k) {
        "bright" -> bright; "contrast" -> contrast; "highlights" -> highlights
        "shadows" -> shadows; "white" -> white; "black" -> black; else -> 0.0
    }
    fun with(k: String, v: Double): Tone = when (k) {
        "bright" -> copy(bright = v); "contrast" -> copy(contrast = v); "highlights" -> copy(highlights = v)
        "shadows" -> copy(shadows = v); "white" -> copy(white = v); "black" -> copy(black = v); else -> this
    }
}

data class Color(
    val sat: Double = 0.0, val warmth: Double = 0.0, val tint: Double = 0.0, val skin: Double = 0.0, val blue: Double = 0.0,
    val pop: Double = 0.0, val vignette: Double = 0.0, val sharpen: Double = 0.0, val denoise: Double = 0.0,
) {
    operator fun get(k: String): Double = when (k) {
        "sat" -> sat; "warmth" -> warmth; "tint" -> tint; "skin" -> skin; "blue" -> blue
        "pop" -> pop; "vignette" -> vignette; "sharpen" -> sharpen; "denoise" -> denoise; else -> 0.0
    }
    fun with(k: String, v: Double): Color = when (k) {
        "sat" -> copy(sat = v); "warmth" -> copy(warmth = v); "tint" -> copy(tint = v); "skin" -> copy(skin = v)
        "blue" -> copy(blue = v); "pop" -> copy(pop = v); "vignette" -> copy(vignette = v)
        "sharpen" -> copy(sharpen = v); "denoise" -> copy(denoise = v); else -> this
    }
}

data class FilterChoice(val name: String, val amount: Double)

data class Recipe(
    val geo: Geo = Geo(),
    val tone: Tone = Tone(),
    val color: Color = Color(),
    val filter: FilterChoice? = null,
    val markup: List<Mark> = emptyList(),
    /** KI steps on the upright original before everything else (see Ai.kt). */
    val ai: List<AiStep> = emptyList(),
) {
    fun isIdentity(): Boolean =
        geo.rot == 0 && geo.straighten == 0.0 && !geo.flipH && geo.persp == null && geo.aspect == null && geo.crop == IDENTITY_CROP &&
            markup.isEmpty() && ai.isEmpty() &&
            TONE_KEYS.all { tone[it] == 0.0 } && COLOR_KEYS.all { color[it] == 0.0 } && (filter == null || filter.amount == 0.0)

    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 1)
        put("geo", JSONObject().apply {
            put("rot", geo.rot); put("straighten", geo.straighten); put("flipH", geo.flipH)
            put("crop", JSONArray(geo.crop))
            if (geo.persp != null) put("persp", JSONArray(geo.persp))
            if (geo.aspect != null) put("aspect", geo.aspect)
        })
        put("tone", JSONObject().apply { for (k in TONE_KEYS) put(k, tone[k]) })
        put("color", JSONObject().apply { for (k in COLOR_KEYS) put(k, color[k]) })
        put("filter", filter?.let { JSONObject().put("name", it.name).put("amount", it.amount) } ?: JSONObject.NULL)
        put("markup", JSONArray().apply {
            for (m in markup) put(when (m) {
                is Mark.Line -> JSONObject().put("t", m.t).put("c", m.c).put("w", m.w).put("pts", JSONArray(m.pts))
                is Mark.Text -> JSONObject().put("t", "text").put("c", m.c).put("s", m.s).put("x", m.x).put("y", m.y).put("text", m.text)
            })
        })
        put("ai", aiJson(ai))
    }

    companion object {
        fun parse(o: JSONObject?): Recipe {
            val g = o?.optJSONObject("geo"); val t = o?.optJSONObject("tone"); val c = o?.optJSONObject("color"); val f = o?.optJSONObject("filter")
            val rot = num(g?.opt("rot"))
            val ca = g?.optJSONArray("crop")
            val crop = if (ca != null && ca.length() == 4) List(4) { clamp(num(ca.opt(it)), 0.0, 1.0) } else IDENTITY_CROP
            val (x0, x1) = if (crop[0] < crop[2]) crop[0] to crop[2] else 0.0 to 1.0
            val (y0, y1) = if (crop[1] < crop[3]) crop[1] to crop[3] else 0.0 to 1.0
            val pa = g?.optJSONArray("persp")
            val persp = if (pa != null && pa.length() == 8) List(8) { clamp(num(pa.opt(it)), 0.0, 1.0) } else null
            var tone = Tone(); var color = Color()
            for (k in TONE_KEYS) tone = tone.with(k, clamp(num(t?.opt(k)), -100.0, 100.0))
            for (k in COLOR_KEYS) color = color.with(k, clamp(num(c?.opt(k)), if (k in POSITIVE_ONLY) 0.0 else -100.0, 100.0))
            val fname = f?.opt("name")
            val fdef = FILTER_DEFS.firstOrNull { it.name == fname }
            val aspect = num(g?.opt("aspect"), Double.NaN)
            val ma = o?.optJSONArray("markup")
            val markup = if (ma == null) emptyList() else (0 until ma.length()).mapNotNull { parseMark(ma.opt(it)) }.take(MAX_MARKS)
            return Recipe(
                geo = Geo(
                    rot = if (rot == 90.0 || rot == 180.0 || rot == 270.0) rot.toInt() else 0,
                    straighten = clamp(num(g?.opt("straighten")), -45.0, 45.0),
                    flipH = g?.opt("flipH") == true,
                    crop = listOf(x0, y0, x1, y1),
                    persp = if (persp != null && persp != IDENTITY_QUAD) persp else null,
                    aspect = if (aspect >= 0.2 && aspect <= 5.0) aspect else null,
                ),
                tone = tone, color = color,
                filter = fdef?.let { FilterChoice(it.name, clamp(num(f?.opt("amount"), 100.0), 0.0, 100.0)) },
                markup = markup,
                ai = parseAi(o?.opt("ai")),
            )
        }
    }
}

class Hist(val r: IntArray, val g: IntArray, val b: IntArray, val l: IntArray)

data class Effects(
    val shadows: Float, val highlights: Float, val pop: Float, val vignette: Float,
    val sharpen: Float, val denoise: Float, val skin: Float, val blue: Float,
)

class Geometry(val outW: Int, val outH: Int, val m: FloatArray)

data class Filter(val name: String, val label: String)

private val TONE_KEYS = listOf("bright", "contrast", "highlights", "shadows", "white", "black")
private val COLOR_KEYS = listOf("sat", "warmth", "tint", "skin", "blue", "pop", "vignette", "sharpen", "denoise")
private val POSITIVE_ONLY = setOf("sharpen", "denoise")
private val IDENTITY_CROP = listOf(0.0, 0.0, 1.0, 1.0)
private val IDENTITY_QUAD = listOf(0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0)

private class FilterDef(val name: String, val label: String, val m: DoubleArray, val tone: Map<String, Double>, val sat: Double = 0.0)

private val I5 = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)
private val LUMA = doubleArrayOf(0.2126, 0.7152, 0.0722)
private val GREY = doubleArrayOf(
    LUMA[0], LUMA[1], LUMA[2], 0.0, 0.0, LUMA[0], LUMA[1], LUMA[2], 0.0, 0.0,
    LUMA[0], LUMA[1], LUMA[2], 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0,
)
private val FILTER_DEFS = listOf(
    FilterDef("vivid", "Lebhaft", I5, mapOf("contrast" to 20.0), sat = 40.0),
    FilterDef("warm", "Warm", doubleArrayOf(1.08, 0.0, 0.0, 0.0, 0.02, 0.0, 1.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.88, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0), mapOf("bright" to 5.0)),
    FilterDef("cool", "Kühl", doubleArrayOf(0.9, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.01, 0.0, 0.0, 1.1, 0.0, 0.03, 0.0, 0.0, 0.0, 1.0, 0.0), emptyMap()),
    FilterDef("film", "Film", doubleArrayOf(0.95, 0.05, 0.0, 0.0, 0.03, 0.0, 0.95, 0.05, 0.0, 0.02, 0.05, 0.0, 0.9, 0.0, 0.04, 0.0, 0.0, 0.0, 1.0, 0.0), mapOf("black" to -40.0, "contrast" to -15.0), sat = -25.0),
    FilterDef("bw", "Schwarzweiß", GREY, mapOf("contrast" to 15.0)),
    FilterDef("sepia", "Sepia", doubleArrayOf(0.393, 0.769, 0.189, 0.0, 0.0, 0.349, 0.686, 0.168, 0.0, 0.0, 0.272, 0.534, 0.131, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0), emptyMap()),
    FilterDef("drama", "Dramatisch", I5, mapOf("contrast" to 45.0, "black" to 20.0, "bright" to -10.0), sat = -15.0),
    FilterDef("fade", "Verblasst", I5, mapOf("black" to -60.0, "white" to -20.0), sat = -35.0),
)
val FILTERS: List<Filter> = FILTER_DEFS.map { Filter(it.name, it.label) }

private fun clamp(x: Double, lo: Double, hi: Double) = min(hi, max(lo, x))
private fun num(x: Any?, d: Double = 0.0): Double = if (x is Number && x.toDouble().isFinite()) x.toDouble() else d
/** JavaScript's Math.round (halves go up), so both platforms round alike. */
private fun jsRound(x: Double) = Math.floor(x + 0.5)

/** Only tone, colour and filter: what "Bearbeitung auf andere Fotos übertragen" carries over. */
fun copyable(r: Recipe): Recipe = Recipe(tone = r.tone, color = r.color, filter = r.filter)

/** "Bearbeitung einfügen": the target keeps its own crop, turn and drawing; tone, colour and filter come from the clip. */
fun pasteRecipe(target: Recipe, clip: Recipe): Recipe = target.copy(tone = clip.tone, color = clip.color, filter = clip.filter)

// ---------------------------------------------------------------- markup
val MARK_COLORS = intArrayOf(
    0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt(),
    0xFFFDD835.toInt(), 0xFF43A047.toInt(), 0xFF1E88E5.toInt(), 0xFF8E24AA.toInt(),
)
private const val MAX_MARKS = 200
private const val MAX_POINTS = 2000
private const val MAX_TEXT = 200
private val PEN_W = doubleArrayOf(0.006, 0.012, 0.024)
private val TEXT_S = doubleArrayOf(0.04, 0.07, 0.11)
private const val HL_ALPHA = 0.4f
private const val HL_WIDTH = 3.0

private fun r4(x: Double) = jsRound(x * 1e4) / 1e4 + 0.0
private fun idx(x: Any?, max: Int): Int {
    if (x !is Number) return -1
    val d = x.toDouble()
    return if (d == Math.floor(d) && d >= 0 && d <= max) d.toInt() else -1
}

private fun parseMark(x: Any?): Mark? {
    val o = x as? JSONObject ?: return null
    val c = idx(o.opt("c"), 7); if (c < 0) return null
    val t = o.opt("t")
    if (t == "pen" || t == "hl") {
        val w = idx(o.opt("w"), 2); val p = o.optJSONArray("pts")
        if (w < 0 || p == null || p.length() < 2 || p.length() % 2 != 0 || p.length() > MAX_POINTS * 2) return null
        return Mark.Line(t as String, c, w, List(p.length()) { r4(clamp(num(p.opt(it)), 0.0, 1.0)) })
    }
    if (t == "text") {
        val s = idx(o.opt("s"), 2); val text = o.opt("text")
        if (s < 0 || text !is String || text.isEmpty() || text.length > MAX_TEXT) return null
        return Mark.Text(c, s, r4(clamp(num(o.opt("x")), 0.0, 1.0)), r4(clamp(num(o.opt("y")), 0.0, 1.0)), text)
    }
    return null
}

/** Marks follow a 90° clockwise turn ((x,y) -> (1-y, x)) or a mirror ((x,y) -> (1-x, y)) of the frame. */
fun turnMarkup(m: List<Mark>, how: String): List<Mark> {
    val f: (Double, Double) -> Pair<Double, Double> =
        if (how == "rot") { x, y -> r4(1 - y) to r4(x) } else { x, y -> r4(1 - x) to y }
    return m.map { k ->
        when (k) {
            is Mark.Text -> f(k.x, k.y).let { (x, y) -> k.copy(x = x, y = y) }
            is Mark.Line -> k.copy(pts = k.pts.chunked(2).flatMap { (x, y) -> f(x, y).toList() })
        }
    }
}

/** Turn (90° clockwise) or mirror the whole edit: the document corners and marks move with the picture. */
fun turnRecipe(r: Recipe, how: String): Recipe {
    val g = r.geo
    val rot = how == "rot"
    val f: (Double, Double) -> List<Double> = if (rot) { x, y -> listOf(r4(1 - y), r4(x)) } else { x, y -> listOf(r4(1 - x), y) }
    val persp = g.persp?.let { q -> (if (rot) listOf(3, 0, 1, 2) else listOf(1, 0, 3, 2)).flatMap { i -> f(q[2 * i], q[2 * i + 1]) } }
    val geo = if (rot) g.copy(rot = (g.rot + 90) % 360, crop = IDENTITY_CROP, persp = persp, aspect = g.aspect?.let { r4(1 / it) })
    else g.copy(flipH = !g.flipH, crop = listOf(r4(1 - g.crop[2]), g.crop[1], r4(1 - g.crop[0]), g.crop[3]), persp = persp)
    return r.copy(geo = geo, markup = turnMarkup(r.markup, how))
}

/** Saved marks (and erase strokes) travel inside the photo's encrypted meta, which the server caps; this many JSON chars leaves room for the rest. */
const val MARKUP_BUDGET = 9000
fun markupFits(m: List<Mark>, erase: List<EraseStroke> = emptyList()): Boolean =
    Recipe(markup = m).toJson().getJSONArray("markup").toString().length + (if (erase.isEmpty()) 0 else strokesJson(erase).toString().length) <= MARKUP_BUDGET
fun recipeFits(r: Recipe): Boolean = markupFits(r.markup, eraseOf(r))

/** Fewer points for a hand-drawn line (Ramer–Douglas–Peucker); the ends always stay. */
fun simplifyPts(pts: List<Double>, tol: Double = 0.0015): List<Double> {
    val n = pts.size / 2
    if (n <= 2) return pts.toList()
    val keep = BooleanArray(n); keep[0] = true; keep[n - 1] = true
    val stack = ArrayDeque<Pair<Int, Int>>(); stack.add(0 to n - 1)
    while (stack.isNotEmpty()) {
        val (a, b) = stack.removeLast()
        val ax = pts[2 * a]; val ay = pts[2 * a + 1]; val dx = pts[2 * b] - ax; val dy = pts[2 * b + 1] - ay
        val len = kotlin.math.hypot(dx, dy)
        var far = -1; var best = tol
        for (i in a + 1 until b) {
            val px = pts[2 * i] - ax; val py = pts[2 * i + 1] - ay
            val d = if (len > 0) abs(px * dy - py * dx) / len else kotlin.math.hypot(px, py)
            if (d > best) { best = d; far = i }
        }
        if (far >= 0) { keep[far] = true; stack.add(a to far); stack.add(far to b) }
    }
    return (0 until n).filter { keep[it] }.flatMap { listOf(pts[2 * it], pts[2 * it + 1]) }
}

/**
 * Draw commands in output pixels. Widths and text sizes follow the frame's shorter side (not the crop),
 * so cropping does not make the lines thinner on the picture.
 */
fun markupOps(m: List<Mark>, crop: List<Double>, outW: Int, outH: Int): List<MarkOp> {
    val (x0, y0, x1, y1) = crop
    val sx = outW / (x1 - x0); val sy = outH / (y1 - y0); val side = min(sx, sy)
    return m.map { k ->
        when (k) {
            is Mark.Text -> MarkOp.Text(MARK_COLORS[k.c], (TEXT_S[k.s] * side).toFloat(), ((k.x - x0) * sx).toFloat(), ((k.y - y0) * sy).toFloat(), k.text)
            is Mark.Line -> {
                val hl = k.t == "hl"
                MarkOp.Line(MARK_COLORS[k.c], if (hl) HL_ALPHA else 1f, (PEN_W[k.w] * side * (if (hl) HL_WIDTH else 1.0)).toFloat(),
                    FloatArray(k.pts.size) { if (it % 2 == 0) ((k.pts[it] - x0) * sx).toFloat() else ((k.pts[it] - y0) * sy).toFloat() })
            }
        }
    }
}

// ---------------------------------------------------------------- geometry
private fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
    val o = DoubleArray(9)
    for (i in 0 until 3) for (j in 0 until 3) for (k in 0 until 3) o[i * 3 + j] += a[i * 3 + k] * b[k * 3 + j]
    return o
}
private fun tr(x: Double, y: Double) = doubleArrayOf(1.0, 0.0, x, 0.0, 1.0, y, 0.0, 0.0, 1.0)
private fun sc(x: Double, y: Double) = doubleArrayOf(x, 0.0, 0.0, 0.0, y, 0.0, 0.0, 0.0, 1.0)
private fun rotM(a: Double) = doubleArrayOf(cos(a), -sin(a), 0.0, sin(a), cos(a), 0.0, 0.0, 0.0, 1.0)
/** shown (u,v) -> stored (u,v) for EXIF orientations 1..8 */
private val EXIF = mapOf(
    1 to doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0),
    2 to doubleArrayOf(-1.0, 0.0, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0),
    3 to doubleArrayOf(-1.0, 0.0, 1.0, 0.0, -1.0, 1.0, 0.0, 0.0, 1.0),
    4 to doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 1.0, 0.0, 0.0, 1.0),
    5 to doubleArrayOf(0.0, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0),
    6 to doubleArrayOf(0.0, 1.0, 0.0, -1.0, 0.0, 1.0, 0.0, 0.0, 1.0),
    7 to doubleArrayOf(0.0, -1.0, 1.0, -1.0, 0.0, 1.0, 0.0, 0.0, 1.0),
    8 to doubleArrayOf(0.0, -1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0),
)
private val ROT90 = doubleArrayOf(0.0, 1.0, 0.0, -1.0, 0.0, 1.0, 0.0, 0.0, 1.0)
private val FLIP = doubleArrayOf(-1.0, 0.0, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

/** Unit square -> quad (TL, TR, BR, BL) as a projective 3x3 (Heckbert). */
private fun squareToQuad(q: List<Double>): DoubleArray {
    val (x0, y0, x1, y1) = q
    val x2 = q[4]; val y2 = q[5]; val x3 = q[6]; val y3 = q[7]
    val sx = x0 - x1 + x2 - x3; val sy = y0 - y1 + y2 - y3
    if (abs(sx) < 1e-12 && abs(sy) < 1e-12) return doubleArrayOf(x1 - x0, x3 - x0, x0, y1 - y0, y3 - y0, y0, 0.0, 0.0, 1.0)
    val dx1 = x1 - x2; val dx2 = x3 - x2; val dy1 = y1 - y2; val dy2 = y3 - y2; val den = dx1 * dy2 - dx2 * dy1
    val g = (sx * dy2 - dx2 * sy) / den; val h = (dx1 * sy - sx * dy1) / den
    return doubleArrayOf(x1 - x0 + g * x1, x3 - x0 + h * x3, x0, y1 - y0 + g * y1, y3 - y0 + h * y3, y0, g, h, 1.0)
}

/**
 * Output size and the projective matrix from output (u,v) in 0..1 to the stored picture's (u,v).
 * Order seen by the person: EXIF upright -> turn by `rot` -> mirror -> straighten (zoomed so no corners are empty)
 * -> perspective (the chosen quad fills the frame) -> crop.
 */
fun geometry(r: Recipe, srcW: Int, srcH: Int, exifOrientation: Int): Geometry {
    val o = if (EXIF.containsKey(exifOrientation)) exifOrientation else 1
    val quarter = (if (o >= 5) 1 else 0) + r.geo.rot / 90
    val w = (if (quarter % 2 == 1) srcH else srcW).toDouble()
    val h = (if (quarter % 2 == 1) srcW else srcH).toDouble()
    val fa = r.geo.aspect                                   // frame size (same area)
    val fw = if (fa != null) Math.sqrt(w * h * fa) else w
    val fh = if (fa != null) fw / fa else h
    var dihedral = EXIF.getValue(o)
    repeat(r.geo.rot / 90) { dihedral = mul(dihedral, ROT90) }
    if (r.geo.flipH) dihedral = mul(dihedral, FLIP)
    val a = r.geo.straighten * Math.PI / 180; val ca = abs(cos(a)); val sa = abs(sin(a))
    val s = max((w * ca + h * sa) / w, (w * sa + h * ca) / h)
    val straight = mul(mul(mul(tr(w / 2, h / 2), rotM(-a)), sc(1 / s, 1 / s)), tr(-w / 2, -h / 2))
    val persp = r.geo.persp?.let { mul(mul(sc(w, h), squareToQuad(it)), sc(1 / w, 1 / h)) } ?: tr(0.0, 0.0)
    val (x0, y0, x1, y1) = r.geo.crop
    val crop = doubleArrayOf((x1 - x0) * w, 0.0, x0 * w, 0.0, (y1 - y0) * h, y0 * h, 0.0, 0.0, 1.0)
    val m0 = mul(dihedral, mul(sc(1 / w, 1 / h), mul(straight, mul(persp, crop))))
    val m = FloatArray(9) { val x = m0[it] / m0[8]; if (abs(x) < 1e-12) 0f else x.toFloat() }
    return Geometry(max(1, jsRound((x1 - x0) * fw).toInt()), max(1, jsRound((y1 - y0) * fh).toInt()), m)
}

// ---------------------------------------------------------------- tone + colour
private class Applied(val def: FilterDef, val k: Double)

private fun filterOf(r: Recipe): Applied? {
    val f = r.filter ?: return null
    if (f.amount == 0.0) return null
    val def = FILTER_DEFS.firstOrNull { it.name == f.name } ?: return null
    return Applied(def, f.amount / 100)
}

private fun effectiveTone(r: Recipe): Tone {
    val f = filterOf(r) ?: return r.tone
    var t = r.tone
    for (k in TONE_KEYS) t = t.with(k, clamp(t[k] + (f.def.tone[k] ?: 0.0) * f.k, -100.0, 100.0))
    return t
}

/** Contrast at +/-100 is half the full S-curve (same as recipe.ts): the full curve crushed shadows and highlights. */
private const val CONTRAST_K = 0.5

/** Per-channel curve: black/white point, brightness (gamma), contrast (S-curve). */
fun toneLut(r: Recipe): ByteArray {
    val t = effectiveTone(r); val out = ByteArray(256)
    val b = (t.black / 100) * 0.25; val w = (t.white / 100) * 0.25; val gamma = Math.pow(2.0, -t.bright / 100); val k = (t.contrast / 100) * CONTRAST_K
    val den = max(0.05, 1 - w - b)
    for (i in 0 until 256) {
        var x = clamp((i / 255.0 - b) / den, 0.0, 1.0)
        x = Math.pow(x, gamma)
        if (k > 0) x += (x * x * (3 - 2 * x) - x) * k
        else if (k < 0) x += (0.25 + 0.5 * x - x) * -k
        out[i] = jsRound(clamp(x, 0.0, 1.0) * 255).toInt().toByte()
    }
    return out
}

/** 4x5 colour matrices, a after b */
private fun mul45(a: DoubleArray, b: DoubleArray): DoubleArray {
    val o = DoubleArray(20)
    for (i in 0 until 4) {
        for (j in 0 until 4) { var s = 0.0; for (k in 0 until 4) s += a[i * 5 + k] * b[k * 5 + j]; o[i * 5 + j] = s }
        var off = a[i * 5 + 4]; for (k in 0 until 4) off += a[i * 5 + k] * b[k * 5 + 4]; o[i * 5 + 4] = off
    }
    return o
}
private fun satM(s: Double) = doubleArrayOf(
    LUMA[0] * (1 - s) + s, LUMA[1] * (1 - s), LUMA[2] * (1 - s), 0.0, 0.0,
    LUMA[0] * (1 - s), LUMA[1] * (1 - s) + s, LUMA[2] * (1 - s), 0.0, 0.0,
    LUMA[0] * (1 - s), LUMA[1] * (1 - s), LUMA[2] * (1 - s) + s, 0.0, 0.0,
    0.0, 0.0, 0.0, 1.0, 0.0,
)

/** 4x5 row-major colour matrix (RGBA in 0..1, last column = offset): saturation, warmth, tint, then the filter. */
fun colorMatrix(r: Recipe): FloatArray {
    val f = filterOf(r)
    val sat = 1 + r.color.sat / 100 + (f?.def?.sat ?: 0.0) / 100 * (f?.k ?: 0.0)
    val t = (r.color.warmth / 100) * 0.12; val g = (r.color.tint / 100) * 0.1
    val warm = doubleArrayOf(1 + t, 0.0, 0.0, 0.0, 0.0, 0.0, 1 - g, 0.0, 0.0, 0.0, 0.0, 0.0, 1 - t, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)
    var m = mul45(warm, satM(max(0.0, sat)))
    if (f != null) m = mul45(DoubleArray(20) { I5[it] + (f.def.m[it] - I5[it]) * f.k }, m)
    return FloatArray(20) { if (abs(m[it]) < 1e-12) 0f else m[it].toFloat() }
}

fun effects(r: Recipe): Effects {
    val t = r.tone; val c = r.color
    return Effects(
        (t.shadows / 100).toFloat(), (t.highlights / 100).toFloat(), (c.pop / 100).toFloat(), (c.vignette / 100).toFloat(),
        (c.sharpen / 100).toFloat(), (c.denoise / 100).toFloat(), (c.skin / 100).toFloat(), (c.blue / 100).toFloat(),
    )
}

// ---------------------------------------------------------------- auto-enhance
private fun percentile(h: IntArray, p: Double): Int {
    var total = 0.0; for (x in h) total += x
    if (total == 0.0) return if (p < 0.5) 0 else 255
    var acc = 0.0
    for (i in 0 until 256) { acc += h[i]; if (acc >= total * p) return i }
    return 255
}
private fun mean(h: IntArray): Double {
    var n = 0.0; var s = 0.0
    for (i in 0 until 256) { n += h[i]; s += h[i].toDouble() * i }
    return if (n > 0) s / n / 255 else 0.5
}
private fun dead(x: Double, d: Double) = if (abs(x) < d) 0.0 else jsRound(x)

/** One tap "Verbessern": black/white point from the 0.5/99.5 % luminance, brightness towards a 45 % mean, grey-world warmth. */
fun autoEnhance(h: Hist): Recipe {
    val lo = percentile(h.l, 0.005) / 255.0; val hi = percentile(h.l, 0.995) / 255.0
    val black = dead(clamp((lo / 0.25) * 100, 0.0, 40.0), 8.0)
    val white = dead(clamp(((1 - hi) / 0.25) * 100, 0.0, 40.0), 8.0)
    val b = (black / 100) * 0.25; val w = (white / 100) * 0.25
    val m = clamp((mean(h.l) - b) / max(0.05, 1 - w - b), 0.02, 0.98)
    val bright = if (abs(m - 0.45) < 0.06) 0.0 else dead(clamp(-log2(ln(0.45) / ln(m)) * 100, -60.0, 60.0), 5.0)
    val mr = mean(h.r); val mb = mean(h.b)
    val warmth = dead(clamp(((mb - mr) / max(0.05, mr + mb)) * 250, -40.0, 40.0), 6.0)
    return Recipe(tone = Tone(bright = bright, white = white, black = black), color = Color(warmth = warmth))
}

fun suggestions(h: Hist): List<Pair<String, Recipe>> {
    val base = autoEnhance(h)
    fun tweak(f: (Recipe) -> Recipe) = Recipe.parse(f(base).toJson())   // parse again = clamp
    return listOf(
        "Dynamisch" to tweak { it.copy(tone = it.tone.copy(contrast = it.tone.contrast + 25), color = it.color.copy(sat = it.color.sat + 25, pop = it.color.pop + 20)) },
        "Warm" to tweak { it.copy(color = it.color.copy(warmth = it.color.warmth + 35)) },
        "Kühl" to tweak { it.copy(color = it.color.copy(warmth = it.color.warmth - 35)) },
    )
}
