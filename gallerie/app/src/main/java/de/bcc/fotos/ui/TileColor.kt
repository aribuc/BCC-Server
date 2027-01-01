package de.bcc.fotos.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import de.bcc.fotos.data.ColorCache
import de.bcc.fotos.data.NasMedia

/** Colour of a tile while the preview loads: photo colour (stored or remembered), half transparent; otherwise [fallback]. */
fun tileColor(media: NasMedia?, cached: Int?, fallback: Color): Color {
    val rgb = media?.color ?: cached ?: return fallback
    return Color(0xFF000000.toInt() or rgb).copy(alpha = 0.55f)
}

/** Background of the view: dark tone of the photo, black without a colour. */
fun viewerBackground(color: Int?): Color =
    if (color == null) Color.Black else Color(0xFF000000.toInt() or PhotoColor.backdrop(color, true))

/** Photos whose colour is being computed at the moment – each only once in the queue. */
class LearnQueue {
    private val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun claim(key: String): Boolean = busy.add(key)
    fun done(key: String) { busy.remove(key) }
}

/** Photo colour from a small software bitmap (never from a GPU bitmap: reading it back slows down drawing). */
internal fun learnColor(colors: ColorCache, key: String, soft: Bitmap) {
    if (colors.get(key) != null || soft.config == Bitmap.Config.HARDWARE) return
    try {
        val small = if (soft.width == 32 && soft.height == 32) soft else Bitmap.createScaledBitmap(soft, 32, 32, true)
        val px = IntArray(32 * 32).also { small.getPixels(it, 0, 32, 0, 0, 32, 32) }
        if (small !== soft) small.recycle()
        colors.put(key, PhotoColor.of(px))
    } catch (e: Throwable) { /* without a colour */ }
}
