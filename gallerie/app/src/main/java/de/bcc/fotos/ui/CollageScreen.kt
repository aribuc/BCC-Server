package de.bcc.fotos.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import de.bcc.fotos.data.Photo
import de.bcc.fotos.editor.COLLAGE_LAYOUTS
import de.bcc.fotos.editor.Cell
import de.bcc.fotos.editor.cellRects
import de.bcc.fotos.editor.cellSource
import de.bcc.fotos.editor.exifOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 3000 x 3000 px, JPEG 92 (same as the website). */
private const val COLLAGE_SIZE = 3000

private data class CellView(val zoom: Double = 1.0, val cx: Double = 0.5, val cy: Double = 0.5)

/** Upright bitmap (EXIF orientation applied), longest side at most `limit` px. */
private fun decodeUpright(bytes: ByteArray, limit: Int): Bitmap {
    val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
    if (b.outWidth <= 0) throw IllegalArgumentException("Ein Foto lässt sich nicht öffnen.")
    var s = 1
    while (max(b.outWidth, b.outHeight) / (s * 2) >= limit) s *= 2
    var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
        ?: throw IllegalArgumentException("Ein Foto lässt sich nicht öffnen.")
    val k = limit.toFloat() / max(bmp.width, bmp.height)
    val m = Matrix()
    if (k < 1f) m.postScale(k, k)
    when (exifOrientation(bytes)) {
        2 -> m.postScale(-1f, 1f)
        3 -> m.postRotate(180f)
        4 -> m.postScale(1f, -1f)
        5 -> { m.postRotate(90f); m.postScale(-1f, 1f) }
        6 -> m.postRotate(90f)
        7 -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        8 -> m.postRotate(270f)
    }
    if (!m.isIdentity) {
        val o = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (o !== bmp) bmp.recycle()
        bmp = o
    }
    return bmp
}

private fun drawCollage(c: android.graphics.Canvas, size: Int, layout: List<Cell>, border: Boolean, bmps: List<Bitmap>, views: List<CellView>) {
    c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), Paint().apply { color = android.graphics.Color.WHITE })   // not drawColor: the preview canvas is not clipped
    val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    cellRects(layout, size, border).forEachIndexed { i, q ->
        val b = bmps.getOrNull(i) ?: return@forEachIndexed
        val v = views[i]
        if (q[2] <= 0 || q[3] <= 0) return@forEachIndexed
        val s = cellSource(b.width, b.height, q[2].toDouble(), q[3].toDouble(), v.zoom, v.cx, v.cy)
        val src = Rect(s[0].roundToInt(), s[1].roundToInt(), (s[0] + s[2]).roundToInt(), (s[1] + s[3]).roundToInt())
        c.drawBitmap(b, src, RectF(q[0].toFloat(), q[1].toFloat(), (q[0] + q[2]).toFloat(), (q[1] + q[3]).toFloat()), paint)
    }
}

/**
 * Collage of 2..9 photos: pick a layout, white border on/off, drag a photo in its cell to move it, two fingers to zoom.
 * Saved as one 3000 x 3000 JPEG (quality 92). [load] gives the bytes of a photo, [save] stores the JPEG (true = saved).
 */
@Composable
fun CollageScreen(photos: List<Photo>, load: suspend (Photo) -> ByteArray, save: suspend (ByteArray) -> Boolean, onDone: (Boolean) -> Unit) {
    val n = photos.size.coerceIn(2, 9)
    var li by remember { mutableStateOf(0) }
    var border by remember { mutableStateOf(true) }
    var bmps by remember { mutableStateOf<List<Bitmap>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val views = remember { mutableStateListOf<CellView>().apply { repeat(photos.size) { add(CellView()) } } }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val layout = COLLAGE_LAYOUTS.getValue(n)[li]

    LaunchedEffect(photos) {
        val limit = if (photos.size <= 4) 2400 else 1600
        try {
            bmps = withContext(Dispatchers.IO) { photos.map { decodeUpright(load(it), limit) } }
        } catch (e: Exception) {
            error = "Ein Foto lässt sich nicht öffnen."
        } catch (e: OutOfMemoryError) {
            error = "Zu wenig Speicher für diese Fotos."
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { bmps?.forEach { it.recycle() } } }
    BackHandler(!busy) { onDone(false) }

    val doSave: () -> Unit = {
        val b = bmps
        if (b != null && !busy) {
            busy = true
            scope.launch {
                val ok = try {
                    val jpeg = withContext(Dispatchers.Default) {
                        val out = Bitmap.createBitmap(COLLAGE_SIZE, COLLAGE_SIZE, Bitmap.Config.ARGB_8888)
                        drawCollage(android.graphics.Canvas(out), COLLAGE_SIZE, layout, border, b, views.toList())
                        val bytes = ByteArrayOutputStream().use { o -> out.compress(Bitmap.CompressFormat.JPEG, 92, o); o.toByteArray() }
                        out.recycle()
                        bytes
                    }
                    save(jpeg)
                } catch (e: OutOfMemoryError) { false }
                busy = false
                if (ok) onDone(true)
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF111111))) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onDone(false) }, enabled = !busy) { Icon(Icons.Outlined.Close, "Abbrechen", tint = Color.White) }
            Text("Collage", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Button(onClick = doSave, enabled = bmps != null && !busy) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Speichern")
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            val sideDp = min(maxWidth.value, maxHeight.value).dp
            val sidePx = with(LocalDensity.current) { sideDp.toPx() }.roundToInt().coerceAtLeast(1)
            val b = bmps
            when {
                error != null -> Text(error!!, color = Color(0xFFFF8888), modifier = Modifier.padding(16.dp))
                b == null -> CircularProgressIndicator()
                else -> Canvas(
                    Modifier.size(sideDp).pointerInput(b, layout, border, sidePx) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val rects = cellRects(layout, sidePx, border)
                            val cell = rects.indexOfFirst { q -> down.position.x >= q[0] && down.position.x < q[0] + q[2] && down.position.y >= q[1] && down.position.y < q[1] + q[3] }
                            if (cell < 0) return@awaitEachGesture
                            val q = rects[cell]
                            val bm = b[cell]
                            while (true) {
                                val ev = awaitPointerEvent()
                                if (ev.changes.none { it.pressed }) break
                                val zoom = ev.calculateZoom()
                                val pan: Offset = ev.calculatePan()
                                val v = views[cell]
                                val z = min(4.0, max(1.0, v.zoom * zoom))
                                val s = cellSource(bm.width, bm.height, q[2].toDouble(), q[3].toDouble(), z, v.cx, v.cy)
                                val hx = s[2] / 2 / bm.width; val hy = s[3] / 2 / bm.height
                                fun clamp(x: Double, half: Double) = min(1 - half, max(half, x))
                                views[cell] = CellView(z, clamp(v.cx - pan.x * s[2] / q[2] / bm.width, hx), clamp(v.cy - pan.y * s[3] / q[3] / bm.height, hy))
                                ev.changes.forEach { it.consume() }
                            }
                        }
                    },
                ) {
                    drawIntoCanvas { drawCollage(it.nativeCanvas, sidePx, layout, border, b, views.toList()) }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().horizontalScroll(rememberScrollState()).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            COLLAGE_LAYOUTS.getValue(n).forEachIndexed { i, l ->
                Box(
                    Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF2A2A2A))
                        .border(2.dp, if (i == li) Color.White else Color.Transparent, RoundedCornerShape(12.dp))
                        .clickable { li = i }.padding(6.dp),
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val px = size.minDimension.roundToInt()
                        cellRects(l, px, true).forEach { q ->
                            drawRect(Color(0xB3FFFFFF), Offset(q[0].toFloat(), q[1].toFloat()), androidx.compose.ui.geometry.Size(q[2].toFloat(), q[3].toFloat()))
                        }
                    }
                }
            }
            FilterChip(selected = border, onClick = { border = !border }, label = { Text("Rand") })
        }
    }
}
