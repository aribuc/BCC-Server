package de.bcc.fotos.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import de.bcc.fotos.App
import de.bcc.fotos.data.Photo
import java.time.LocalTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** "Guten Morgen/Tag/Abend, <first name>"; morning 5–10, day 11–17, evening 18–4. Same rules as the website (greeting.ts). */
fun greeting(hour: Int, displayName: String?): String {
    val g = when (hour) { in 5..10 -> "Good morning"; in 11..17 -> "Good afternoon"; else -> "Good evening" }
    val first = displayName?.trim()?.split(Regex("\\s+"))?.firstOrNull().orEmpty()
    return if (first.isEmpty()) g else "$g, ${first.replaceFirstChar { it.uppercaseChar() }}"
}

private fun fits(p: Photo): Boolean {
    if (p.video || p.nas?.space?.startsWith("locked:") == true) return false
    return !p.name.contains("screenshot", ignoreCase = true) && p.nas?.path?.contains("screenshot", ignoreCase = true) != true &&
        p.local?.folder?.contains("screenshot", ignoreCase = true) != true
}

/** One photo for today, the same all day: "today X years ago" first, then favourites, then all. */
fun photoOfDay(photos: List<Photo>, today: LocalDate, zone: ZoneId): Photo? {
    val ok = photos.filter(::fits)
    val sameDay = ok.filter {
        val d = Instant.ofEpochSecond(it.time).atZone(zone).toLocalDate()
        d.monthValue == today.monthValue && d.dayOfMonth == today.dayOfMonth && d.year < today.year
    }
    val pool = sameDay.ifEmpty { ok.filter { it.nas?.favorite == true }.ifEmpty { ok } }
    if (pool.isEmpty()) return null
    val sorted = pool.sortedBy { it.key }
    return sorted[Math.floorMod(today.toEpochDay(), sorted.size.toLong()).toInt()]
}

/**
 * Header of the photos page: greeting and photo of the day. The background takes on the tone of the photo (soft transition);
 * without a colour it stays warm and neutral. Tapping opens the photo.
 */
@Composable
fun GreetingHeader(photos: List<Photo>, thumbUrl: (Long, Int) -> String, onOpen: (Int) -> Unit) {
    val app = LocalContext.current.applicationContext as App
    val text = remember { greeting(LocalTime.now().hour, app.prefs.user) }
    val today = remember { LocalDate.now() }
    // look through 100,000 photos: not on the main thread
    // remembered per list: after closing the view the header has the same height at once (the grid does not jump)
    val pod by produceState(PodMemo.peek(photos, today), photos, today) {
        value = PodMemo.peek(photos, today) ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            photoOfDay(photos, today, ZoneId.systemDefault())
        }.also { PodMemo.keep(photos, today, it) }
    }
    val learnedVer by app.colors.version.collectAsState()       // Colour learned → the header fades over
    val dark = isSystemInDarkTheme()
    val neutral = MaterialTheme.colorScheme.surfaceContainer
    val rgb = pod?.let { it.nas?.color ?: app.colors.get(it.key).also { learnedVer } }
    val bg by animateColorAsState(
        if (rgb == null) neutral else Color(0xFF000000.toInt() or PhotoColor.backdrop(rgb, dark)),
        tween(400), label = "greeting",
    )
    val fg = if (rgb == null) MaterialTheme.colorScheme.onSurface else Color(0xFF000000.toInt() or PhotoColor.onColor(PhotoColor.backdrop(rgb, dark)))
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clip(MaterialTheme.shapes.extraLarge).background(bg).padding(16.dp)) {
        Text(text, style = MaterialTheme.typography.headlineSmall, color = fg)
        val p = pod
        if (p != null) {
            Text("Photo of the day", style = MaterialTheme.typography.labelLarge, color = fg.copy(alpha = 0.8f), modifier = Modifier.padding(top = 2.dp, bottom = 12.dp))
            Thumb(
                p, 1024, thumbUrl,
                Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(MaterialTheme.shapes.large)
                    .clickable { photos.indexOfFirst { it.key == p.key }.takeIf { it >= 0 }?.let(onOpen) },
                learn = true,
            )
        }
    }
}

/** Photo of the day remembered per list (same list = same object) and day, like GridMemo. */
internal object PodMemo {
    private var photos: List<Photo>? = null
    private var day: LocalDate? = null
    private var pod: Photo? = null
    @Synchronized fun peek(list: List<Photo>, today: LocalDate): Photo? = if (list === photos && today == day) pod else null
    @Synchronized fun keep(list: List<Photo>, today: LocalDate, p: Photo?) { photos = list; day = today; pod = p }
}
