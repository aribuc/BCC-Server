package de.bcc.fotos.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import de.bcc.fotos.data.ColorCache
import de.bcc.fotos.data.NasMedia

/** Farbe einer Kachel, solange die Vorschau lädt: Fotofarbe (gespeichert oder gemerkt), halb durchsichtig; sonst [fallback]. */
fun tileColor(media: NasMedia?, cached: Int?, fallback: Color): Color {
    val rgb = media?.color ?: cached ?: return fallback
    return Color(0xFF000000.toInt() or rgb).copy(alpha = 0.55f)
}

/** Hintergrund der Ansicht: dunkler Ton des Fotos, ohne Farbe Schwarz. */
fun viewerBackground(color: Int?): Color =
    if (color == null) Color.Black else Color(0xFF000000.toInt() or PhotoColor.backdrop(color, true))

/** Fotos, deren Farbe gerade gerechnet wird – jedes nur einmal in der Schlange. */
class LearnQueue {
    private val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun claim(key: String): Boolean = busy.add(key)
    fun done(key: String) { busy.remove(key) }
}

/** Fotofarbe aus einem kleinen Software-Bitmap (nie aus einem GPU-Bitmap: das Zurücklesen bremst das Zeichnen). */
internal fun learnColor(colors: ColorCache, key: String, soft: Bitmap) {
    if (colors.get(key) != null || soft.config == Bitmap.Config.HARDWARE) return
    try {
        val small = if (soft.width == 32 && soft.height == 32) soft else Bitmap.createScaledBitmap(soft, 32, 32, true)
        val px = IntArray(32 * 32).also { small.getPixels(it, 0, 32, 0, 0, 32, 32) }
        if (small !== soft) small.recycle()
        colors.put(key, PhotoColor.of(px))
    } catch (e: Throwable) { /* ohne Farbe */ }
}
