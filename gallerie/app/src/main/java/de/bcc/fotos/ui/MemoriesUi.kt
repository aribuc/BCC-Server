package de.bcc.fotos.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import de.bcc.fotos.R
import de.bcc.fotos.data.Memory
import de.bcc.fotos.data.Photo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Ein Rückblick mit seinen Fotos (in Reihenfolge) und dem Titelbild. */
data class MemoryCard(val memory: Memory, val photos: List<Photo>, val cover: Photo)

private const val SLIDE_MS = 4000L

/** Rückblicke oben in der Zeitleiste: runde Bilder mit Titel, wie auf der Website. */
@Composable
fun MemoriesRow(memories: List<MemoryCard>, thumbUrl: (Long, Int) -> String, onOpen: (MemoryCard) -> Unit) {
    if (memories.isEmpty()) return
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(memories, key = { it.memory.kind + it.memory.title }) { card ->
            Column(
                Modifier.width(96.dp).clip(RoundedCornerShape(12.dp)).clickable { onOpen(card) }.enterAnim(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.padding(top = 4.dp).size(84.dp)
                        .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape).padding(4.dp).clip(CircleShape),
                ) { Thumb(card.cover, 256, thumbUrl, Modifier.fillMaxSize()) }
                Text(
                    card.memory.title, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
                )
                Text(
                    pluralStringResource(R.plurals.memory_count, card.photos.size, card.photos.size),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}

/** Diashow eines Rückblicks: 4 s je Foto, wischen blättert, Tippen hält an, Zurück schließt. */
@Composable
fun MemorySlideshow(card: MemoryCard, thumbUrl: (Long, Int) -> String, onClose: () -> Unit) {
    val photos = card.photos
    val last = photos.size - 1
    var i by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(true) }
    var progress by remember { mutableFloatStateOf(0f) }
    BackHandler(onBack = onClose)
    LaunchedEffect(i, playing) {
        progress = 0f
        if (!playing) return@LaunchedEffect
        val start = withFrameMillis { it }
        while (true) {
            val t = withFrameMillis { it } - start
            progress = (t.toFloat() / SLIDE_MS).coerceAtMost(1f)
            if (t >= SLIDE_MS) break
        }
        if (i < last) i++ else playing = false
    }
    val day = remember { DateTimeFormatter.ofPattern("d. MMMM yyyy", Locale.GERMAN) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(
            Modifier.fillMaxSize().background(Color.Black)
                .pointerInput(last) { detectTapGestures { playing = !playing } }
                .pointerInput(last) {
                    var dx = 0f
                    detectHorizontalDragGestures(onDragStart = { dx = 0f }, onDragEnd = {
                        if (dx < -80 && i < last) i++ else if (dx > 80 && i > 0) i--
                    }) { _, d -> dx += d }
                },
        ) {
            val context = androidx.compose.ui.platform.LocalContext.current
            LaunchedEffect(i) { photos.getOrNull(i + 1)?.let { coil3.SingletonImageLoader.get(context).enqueue(previewRequest(context, it, 1024, thumbUrl).build()) } }
            AnimatedContent(i, transitionSpec = { fadeIn(tween(400)) togetherWith fadeOut(tween(400)) }, label = "dia", modifier = Modifier.fillMaxSize()) { k ->
                val p = photos[k]
                var sharp by remember(p.key) { mutableStateOf(false) }
                if (!sharp) Thumb(p, 1024, thumbUrl, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Fit)
                if (!p.video && p.nas != null && p.onPhone == null) {
                    FullPicture(p, thumbUrl, false, Modifier.fillMaxSize(), androidx.compose.ui.layout.ContentScale.Fit, retry = k == i) { sharp = true }
                }
            }
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    photos.indices.forEach { k ->
                        LinearProgressIndicator(
                            progress = { if (k < i) 1f else if (k == i) progress else 0f },
                            modifier = Modifier.weight(1f).height(3.dp).clip(RoundedCornerShape(2.dp)),
                            color = Color.White, trackColor = Color.White.copy(alpha = 0.3f), drawStopIndicator = {}, gapSize = 0.dp,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(card.memory.title, color = Color.White, style = MaterialTheme.typography.titleMedium)
                        Text(day.format(Instant.ofEpochSecond(photos[i].time).atZone(ZoneId.systemDefault())), color = Color.White,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { playing = !playing }) {
                        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            stringResource(if (playing) R.string.mem_pause else R.string.play), tint = Color.White)
                    }
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.mem_close), tint = Color.White) }
                }
            }
        }
    }
}
