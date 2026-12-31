package de.bcc.fotos.ui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Fotofarbe: eine ruhige Farbe pro Foto (Platzhalter, Ansicht, Begrüßung). Gleicher Ablauf wie die Website
 * (web/packages/ui/src/photoColor.ts) – beide gleich halten. Farben sind 0xRRGGBB ohne Alpha.
 */
object PhotoColor {
    const val WARM_GREY = 0x8A7A6A

    /** [Farbton 0-360, Sättigung 0-1, Helligkeit 0-1] */
    fun hsl(rgb: Int): DoubleArray {
        val r = (rgb shr 16 and 255) / 255.0; val g = (rgb shr 8 and 255) / 255.0; val b = (rgb and 255) / 255.0
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val l = (mx + mn) / 2; val d = mx - mn
        if (d == 0.0) return doubleArrayOf(0.0, 0.0, l)
        val s = d / (1 - abs(2 * l - 1))
        var h = when (mx) { r -> ((g - b) / d) % 6; g -> (b - r) / d + 2; else -> (r - g) / d + 4 } * 60
        if (h < 0) h += 360
        return doubleArrayOf(h, min(1.0, s), l)
    }

    fun fromHsl(h: Double, s: Double, l: Double): Int {
        val c = (1 - abs(2 * l - 1)) * s; val x = c * (1 - abs((h / 60) % 2 - 1)); val m = l - c / 2
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0); h < 120 -> Triple(x, c, 0.0); h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c); h < 300 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
        }
        fun to(v: Double) = ((v + m) * 255).roundToInt().coerceIn(0, 255)
        return (to(r) shl 16) or (to(g) shl 8) or to(b)
    }

    private fun mute(rgb: Int): Int {
        val (h, s, l) = hsl(rgb)
        return fromHsl(h, min(s, 0.45), l.coerceIn(0.35, 0.6))
    }

    /** Am stärksten vertretener farbiger Ton, gedämpft; Schwarz/Weiß zählen nicht. [argb] = Bitmap-Pixel. */
    fun of(argb: IntArray): Int {
        if (argb.isEmpty()) return WARM_GREY
        val weight = DoubleArray(12); val sum = Array(12) { LongArray(4) }
        val all = LongArray(4); val kept = LongArray(4)
        for (p in argb) {
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            all[0] += r.toLong(); all[1] += g.toLong(); all[2] += b.toLong(); all[3]++
            val (h, s, l) = hsl((r shl 16) or (g shl 8) or b)
            if (l < 0.08 || l > 0.92) continue
            kept[0] += r.toLong(); kept[1] += g.toLong(); kept[2] += b.toLong(); kept[3]++
            val k = floor(h / 30).toInt() % 12
            weight[k] += s
            val t = sum[k]; t[0] += r.toLong(); t[1] += g.toLong(); t[2] += b.toLong(); t[3]++
        }
        var best = 0
        for (k in 1 until 12) if (weight[k] > weight[best]) best = k
        val pick = if (kept[3] == 0L) all else if (weight[best] > 0) sum[best] else kept
        fun avg(i: Int) = (pick[i].toDouble() / pick[3]).roundToInt()
        return mute((avg(0) shl 16) or (avg(1) shl 8) or avg(2))
    }

    /** Hintergrund im Ton des Fotos: dunkel = Ansicht/Dunkelmodus, hell = heller Modus. Text bleibt lesbar. */
    fun backdrop(rgb: Int, dark: Boolean): Int {
        val (h, s) = hsl(rgb)
        return if (dark) fromHsl(h, min(s, 0.35), 0.14) else fromHsl(h, min(s, 0.3), 0.92)
    }

    private fun lum(rgb: Int): Double {
        fun ch(v: Int): Double { val c = v / 255.0; return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * ch(rgb shr 16 and 255) + 0.7152 * ch(rgb shr 8 and 255) + 0.0722 * ch(rgb and 255)
    }

    /** WCAG-Kontrast (1–21). */
    fun contrast(a: Int, b: Int): Double {
        val x = lum(a); val y = lum(b)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }

    /** Weiß oder warmes Fast-Schwarz, je nachdem was auf [rgb] besser lesbar ist. */
    fun onColor(rgb: Int): Int = if (contrast(rgb, 0xFFFFFF) >= contrast(rgb, 0x1F1A17)) 0xFFFFFF else 0x1F1A17
}
