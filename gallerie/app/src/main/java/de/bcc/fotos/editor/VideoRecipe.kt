package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Video-Rezept (Stufe 3), steht in x.edit eines bearbeiteten Videos mit "t":"video". Wie auf der Website
 * (bcc-platform web/apps/nas/src/photos/editor/videoRecipe.ts); VideoRecipeTest prüft dieselben Fälle.
 * trim in Sekunden der Quelle, crop 0..1 des gedrehten Bildes, Tempo 0,25..2. Ton nur bei Tempo 1 und nicht stumm.
 * stab = Stabilisieren (Stufe 3b, nur in der App, siehe Stabilize.kt).
 */
data class VideoRecipe(
    val trim: List<Double>? = null,
    val mute: Boolean = false,
    val rot: Int = 0,
    val crop: List<Double> = FULL_CROP,
    val speed: Double = 1.0,
    val stab: Boolean = false,
) {
    fun isIdentity() = trim == null && !mute && rot == 0 && speed == 1.0 && crop == FULL_CROP && !stab

    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 1)
        put("t", "video")
        put("trim", trim?.let { JSONArray(it) } ?: JSONObject.NULL)
        put("mute", mute)
        put("rot", rot)
        put("crop", JSONArray(crop))
        put("speed", speed)
        put("stab", stab)
    }

    companion object {
        fun parse(o: JSONObject?, dur: Double? = null): VideoRecipe {
            if (o == null) return VideoRecipe()
            var trim: List<Double>? = null
            o.optJSONArray("trim")?.takeIf { it.length() == 2 }?.let { a ->
                val s = num(a.opt(0)); val e = num(a.opt(1))
                val lo = r4(max(0.0, s)); val hi = r4(if (dur != null) min(dur, e) else e)
                if (lo.isFinite() && hi.isFinite() && hi - lo >= MIN_TRIM) trim = listOf(lo, hi)
            }
            var crop = FULL_CROP
            o.optJSONArray("crop")?.takeIf { it.length() == 4 }?.let { a ->
                val c = (0 until 4).map { r4(num(a.opt(it)).coerceIn(0.0, 1.0)) }
                if (c.all { it.isFinite() } && c[2] - c[0] >= MIN_CROP && c[3] - c[1] >= MIN_CROP) crop = c
            }
            val rot = num(o.opt("rot"))
            val speed = num(o.opt("speed"))
            return VideoRecipe(
                trim = trim,
                mute = o.opt("mute") == true,
                rot = if (rot == 90.0 || rot == 180.0 || rot == 270.0) rot.toInt() else 0,
                crop = crop,
                speed = if (speed in VIDEO_SPEEDS) speed else 1.0,
                stab = o.opt("stab") == true,
            )
        }
    }
}

val VIDEO_SPEEDS = listOf(0.25, 0.5, 1.0, 1.5, 2.0)
private val FULL_CROP = listOf(0.0, 0.0, 1.0, 1.0)
private const val MIN_TRIM = 0.5
private const val MIN_CROP = 0.05

private fun r4(x: Double): Double = if (x.isFinite()) (x * 1e4).roundToLong() / 1e4 + 0.0 else x
private fun num(x: Any?): Double = (x as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: Double.NaN

/** 90° im Uhrzeigersinn; der Ausschnitt dreht mit ((x, y) -> (1 - y, x)). */
fun turnVideo(r: VideoRecipe): VideoRecipe {
    val (x0, y0, x1, y1) = r.crop
    return r.copy(rot = (r.rot + 90) % 360, crop = listOf(r4(1 - y1), x0, r4(1 - y0), x1))
}

/** Ausgabegröße in Pixeln: Quelle wie angezeigt (Drehung aus dem Container schon drin), gedreht, zugeschnitten, gerade. */
fun videoOut(r: VideoRecipe, srcW: Int, srcH: Int): Pair<Int, Int> {
    val (w, h) = if (r.rot % 180 != 0) srcH to srcW else srcW to srcH
    fun even(x: Int) = max(2, x / 2 * 2)
    return even(floor(w * (r.crop[2] - r.crop[0]) + 1e-6).toInt()) to even(floor(h * (r.crop[3] - r.crop[1]) + 1e-6).toInt())
}

/** Länge des Ergebnisses in Sekunden. */
fun videoDuration(r: VideoRecipe, dur: Double): Double = (r.trim?.let { it[1] - it[0] } ?: dur) / r.speed

fun hasSound(r: VideoRecipe) = !r.mute && r.speed == 1.0
