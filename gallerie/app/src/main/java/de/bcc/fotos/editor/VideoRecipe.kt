package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Video recipe (stage 3), is in x.edit of an edited video with "t":"video". As on the website
 * (platform/web/apps/nas/src/photos/editor/videoRecipe.ts); VideoRecipeTest checks the same cases.
 * trim in seconds of the source, crop 0..1 of the turned picture, speed 0.25..2. Sound only at speed 1 and not muted.
 * stab = stabilising (stage 3b, only in the app, see Stabilize.kt).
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

/** 90° clockwise; the crop turns along ((x, y) -> (1 - y, x)). */
fun turnVideo(r: VideoRecipe): VideoRecipe {
    val (x0, y0, x1, y1) = r.crop
    return r.copy(rot = (r.rot + 90) % 360, crop = listOf(r4(1 - y1), x0, r4(1 - y0), x1))
}

/** Size of the output in pixels: source as shown (rotation from the container already in it), turned, cropped, even. */
fun videoOut(r: VideoRecipe, srcW: Int, srcH: Int): Pair<Int, Int> {
    val (w, h) = if (r.rot % 180 != 0) srcH to srcW else srcW to srcH
    fun even(x: Int) = max(2, x / 2 * 2)
    return even(floor(w * (r.crop[2] - r.crop[0]) + 1e-6).toInt()) to even(floor(h * (r.crop[3] - r.crop[1]) + 1e-6).toInt())
}

/** Length of the result in seconds. */
fun videoDuration(r: VideoRecipe, dur: Double): Double = (r.trim?.let { it[1] - it[0] } ?: dur) / r.speed

fun hasSound(r: VideoRecipe) = !r.mute && r.speed == 1.0
