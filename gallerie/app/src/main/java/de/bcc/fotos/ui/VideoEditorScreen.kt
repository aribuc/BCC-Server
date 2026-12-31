package de.bcc.fotos.ui

import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import de.bcc.fotos.avi.videoPlayer
import de.bcc.fotos.App
import de.bcc.fotos.data.Photo
import de.bcc.fotos.e2e.StoreApi
import de.bcc.fotos.editor.VIDEO_SPEEDS
import de.bcc.fotos.editor.VideoRecipe
import de.bcc.fotos.editor.turnVideo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

private val VideoRecipeSaver = Saver<VideoRecipe, String>({ it.toJson().toString() }, { VideoRecipe.parse(JSONObject(it)) })
private const val MIN_TRIM = 0.5
private const val MIN_CROP = 0.05

private fun secs(t: Double): String { val s = t.toInt(); return "%d:%02d".format(s / 60, s % 60) }
private fun speedLabel(s: Double) = (if (s == s.toInt().toDouble()) s.toInt().toString() else s.toString().replace('.', ',')) + "×"

/**
 * Video-Editor wie auf der Website: Vorschau (gedreht), Zuschnitt-Rahmen, Kürzen, Tempo, Ton aus, Standbild.
 * Dazu nur in der App: Stabilisieren (wirkt erst beim Speichern, die Vorschau bleibt unruhig).
 * `stillOnly`: nur Standbild (z. B. nicht bearbeitbares Format). Speichern fragt draußen „Wie speichern?“ (`onSave`),
 * der Fortschritt kommt von dort (`progress`, null = läuft nicht), `onCancelSave` bricht ab.
 */
@Composable
fun VideoEditorScreen(
    photo: Photo,
    start: VideoRecipe,
    stillOnly: Boolean,
    load: suspend () -> StoreApi.VideoSource,
    progress: Float?,
    onSave: (VideoRecipe) -> Unit,
    onFrame: suspend (VideoRecipe, Double) -> Boolean,
    onCancelSave: () -> Unit,
    onDone: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var r by rememberSaveable(stateSaver = VideoRecipeSaver) { mutableStateOf(start) }
    var src by remember { mutableStateOf<StoreApi.VideoSource?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var ask by remember { mutableStateOf(false) }
    var lockAspect by rememberSaveable { mutableStateOf(false) }
    var pos by remember { mutableDoubleStateOf(0.0) }
    var framing by remember { mutableStateOf(false) }
    // the person's play/pause; the preview never plays while a video or a still is being saved
    var playing by remember { mutableStateOf(true) }
    val quiet by rememberUpdatedState(progress != null || framing)
    val dirty = r != start

    LaunchedEffect(photo.key) {
        try { src = load() } catch (e: Exception) { error = e.message ?: "Das Video lässt sich nicht öffnen." }
    }
    val s = src
    val dur = s?.dur ?: 0.0
    val trim = r.trim ?: listOf(0.0, dur)

    val player = remember(s?.url) {
        s?.let {
            val app = ctx.applicationContext as App
            val data = DefaultDataSource.Factory(ctx, OkHttpDataSource.Factory(app.authed))
            videoPlayer(ctx, data).apply {
                setMediaItem(MediaItem.fromUri(it.url))
                repeatMode = Player.REPEAT_MODE_OFF
                prepare()
                playWhenReady = true
            }
        }
    }
    DisposableEffect(player) { onDispose { player?.release() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { playing = false; player?.pause() }       // App verlassen: nicht im Hintergrund weiterspielen
    LaunchedEffect(player, r.speed, r.mute) {
        player?.playbackParameters = PlaybackParameters(r.speed.toFloat())
        player?.volume = if (r.mute || r.speed != 1.0) 0f else 1f
    }
    // within the trimmed part only, round and round
    LaunchedEffect(player, trim[0], trim[1]) {
        val p = player ?: return@LaunchedEffect
        if (p.currentPosition / 1000.0 !in trim[0]..trim[1]) p.seekTo((trim[0] * 1000).toLong())
        while (true) {
            val t = p.currentPosition / 1000.0
            pos = t
            when (previewStep(t, trim, p.playbackState == Player.STATE_ENDED, playing, quiet)) {
                PreviewStep.PAUSE -> if (p.playWhenReady) p.pause()
                PreviewStep.RESTART -> { p.seekTo((trim[0] * 1000).toLong()); p.play() }
                PreviewStep.PLAY -> if (!p.playWhenReady) p.play()
            }
            delay(80)
        }
    }

    val busy = progress != null
    val cancel = { if (dirty) ask = true else onDone(false) }
    BackHandler(enabled = !busy) { if (ask) ask = false else cancel() }

    Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = cancel, enabled = !busy) { Icon(Icons.Outlined.Close, "Schließen", tint = Color.White) }
            Text(if (stillOnly) "Standbild" else "Video bearbeiten", color = Color.White, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            if (!stillOnly) {
                TextButton(onClick = { r = VideoRecipe(); lockAspect = false }, enabled = !busy && r != VideoRecipe()) { Text("Zurücksetzen") }
                Button(onClick = { onSave(r) }, enabled = !busy && s != null && !r.isIdentity()) { Text("Speichern") }
            }
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            if (s == null) {
                if (error != null) Text(error!!, color = Color.White) else CircularProgressIndicator()
            } else {
                // box of the turned picture, fitted; the video view itself is unturned and rotated on screen
                val turnedW = if (r.rot % 180 != 0) s.h else s.w
                val turnedH = if (r.rot % 180 != 0) s.w else s.h
                val k = min(constraints.maxWidth.toFloat() / turnedW, constraints.maxHeight.toFloat() / turnedH)
                val d = LocalDensity.current
                val bw = with(d) { (turnedW * k).toDp() }
                val bh = with(d) { (turnedH * k).toDp() }
                val vw = if (r.rot % 180 != 0) bh else bw
                val vh = if (r.rot % 180 != 0) bw else bh
                Box(Modifier.size(bw, bh), contentAlignment = Alignment.Center) {
                    AndroidView({ c -> TextureView(c).also { player?.setVideoTextureView(it) } },
                        Modifier.requiredSize(vw, vh).graphicsLayer { rotationZ = r.rot.toFloat() })
                    if (!stillOnly) CropFrame(r.crop, lockAspect, enabled = !busy) { r = r.copy(crop = it) }
                }
            }
        }

        if (s != null) Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            // play/pause and the play head (inside the trimmed part): choose the still, look at one spot
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { playing = !playing }, enabled = !busy) {
                    Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, if (playing) "Anhalten" else "Abspielen", tint = Color.White)
                }
                Slider(
                    value = pos.toFloat().coerceIn(trim[0].toFloat(), trim[1].toFloat()),
                    onValueChange = { v -> playing = false; pos = v.toDouble(); player?.seekTo((v * 1000).toLong()) },
                    valueRange = trim[0].toFloat()..max(trim[1].toFloat(), trim[0].toFloat() + 0.01f),
                    enabled = !busy,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(secs(pos), color = Color.White, style = MaterialTheme.typography.labelMedium)
                RangeSlider(
                    value = trim[0].toFloat()..trim[1].toFloat(),
                    onValueChange = { v ->
                        if (stillOnly) return@RangeSlider
                        var a = v.start.toDouble(); var b = v.endInclusive.toDouble()
                        if (b - a < MIN_TRIM) { if (a != trim[0]) a = b - MIN_TRIM else b = a + MIN_TRIM }
                        a = max(0.0, a); b = min(dur, b)
                        if (b - a >= MIN_TRIM) {
                            val moved = if (a != trim[0]) a else b
                            r = r.copy(trim = if (a <= 0.0 && b >= dur) null else listOf(a, b))
                            player?.seekTo((moved * 1000).toLong())
                        }
                    },
                    valueRange = 0f..max(dur.toFloat(), 0.01f),
                    enabled = !busy && !stillOnly && dur > MIN_TRIM,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text(secs(dur), color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (!stillOnly) {
                    TextButton(onClick = { r = turnVideo(r) }, enabled = !busy) {
                        Icon(Icons.AutoMirrored.Outlined.RotateRight, null); Text(" Drehen")
                    }
                    TextButton(onClick = { r = r.copy(mute = !r.mute) }, enabled = !busy && r.speed == 1.0) {
                        Icon(if (r.mute) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp, null)
                        Text(if (r.mute) " Ton aus" else " Ton an")
                    }
                    FilterChip(r.stab, { r = r.copy(stab = !r.stab) }, { Text("Stabilisieren") }, enabled = !busy)
                    FilterChip(!lockAspect, { lockAspect = false }, { Text("Frei") }, enabled = !busy)
                    FilterChip(lockAspect, {
                        lockAspect = true
                        val c = r.crop
                        val f = min(c[2] - c[0], c[3] - c[1])
                        r = r.copy(crop = listOf(c[0], c[1], c[0] + f, c[1] + f))
                    }, { Text("Original") }, enabled = !busy)
                }
                TextButton(onClick = {
                    if (!framing) scope.launch {
                        framing = true
                        val ok = onFrame(r, pos)
                        framing = false
                        if (ok) Toast.makeText(ctx, "Standbild gespeichert", Toast.LENGTH_SHORT).show()
                    }
                }, enabled = !busy && !framing) {
                    Icon(Icons.Outlined.CameraAlt, null); Text(" Standbild speichern")
                }
            }
            if (!stillOnly) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    for (sp in VIDEO_SPEEDS) FilterChip(r.speed == sp, { r = r.copy(speed = sp) }, { Text(speedLabel(sp)) }, enabled = !busy)
                }
                if (r.speed != 1.0) Text("Bei anderem Tempo ohne Ton", color = Color(0xFFAAAAAA), style = MaterialTheme.typography.labelSmall)
                if (r.stab) Text("Stabilisieren wirkt beim Speichern (Bild etwas größer)", color = Color(0xFFAAAAAA),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }

    if (busy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Video wird gespeichert") },
            text = { LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = onCancelSave) { Text("Abbrechen") } },
        )
    }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text("Änderungen verwerfen?") },
            text = { Text("Deine Bearbeitung geht verloren.") },
            confirmButton = { TextButton(onClick = { ask = false; onDone(false) }) { Text("Verwerfen") } },
            dismissButton = { TextButton(onClick = { ask = false }) { Text("Weiter bearbeiten") } },
        )
    }
}

/** Zuschnitt-Rahmen über der Vorschau: Ecken ziehen ändert die Größe, innen ziehen verschiebt. Werte 0..1 des gedrehten Bildes. */
@Composable
private fun CropFrame(crop: List<Double>, lockAspect: Boolean, enabled: Boolean, onChange: (List<Double>) -> Unit) {
    var c by remember { mutableStateOf(crop) }
    c = crop
    // corners sit near the screen edge: keep the system back swipe away from the frame
    Canvas(Modifier.fillMaxSize().systemGestureExclusion().pointerInput(enabled, lockAspect) {
        if (!enabled) return@pointerInput
        var grab = -1   // 0..3 corner (tl, tr, br, bl), 4 = move
        detectDragGestures(
            onDragStart = { o ->
                val w = size.width.toFloat(); val h = size.height.toFloat()
                val pts = listOf(Offset((c[0] * w).toFloat(), (c[1] * h).toFloat()), Offset((c[2] * w).toFloat(), (c[1] * h).toFloat()),
                    Offset((c[2] * w).toFloat(), (c[3] * h).toFloat()), Offset((c[0] * w).toFloat(), (c[3] * h).toFloat()))
                val near = pts.indices.minBy { (pts[it] - o).getDistance() }
                grab = if ((pts[near] - o).getDistance() < 48.dp.toPx()) near
                else if (o.x / w in c[0]..c[2] && o.y / h in c[1]..c[3]) 4 else -1
            },
            onDrag = { ch, dv ->
                if (grab < 0) return@detectDragGestures
                ch.consume()
                val dx = dv.x / size.width; val dy = dv.y / size.height
                var (x0, y0, x1, y1) = c
                when (grab) {
                    4 -> {
                        val mx = dx.toDouble().coerceIn(-x0, 1 - x1); val my = dy.toDouble().coerceIn(-y0, 1 - y1)
                        x0 += mx; x1 += mx; y0 += my; y1 += my
                    }
                    else -> {
                        val left = grab == 0 || grab == 3; val top = grab == 0 || grab == 1
                        if (left) x0 = (x0 + dx).coerceIn(0.0, x1 - MIN_CROP) else x1 = (x1 + dx).coerceIn(x0 + MIN_CROP, 1.0)
                        if (top) y0 = (y0 + dy).coerceIn(0.0, y1 - MIN_CROP) else y1 = (y1 + dy).coerceIn(y0 + MIN_CROP, 1.0)
                        if (lockAspect) {   // same share of width and height = the picture's own shape
                            val f = min(x1 - x0, y1 - y0)
                            if (left) x0 = x1 - f else x1 = x0 + f
                            if (top) y0 = y1 - f else y1 = y0 + f
                        }
                    }
                }
                val r4 = { v: Double -> Math.round(v * 1e4) / 1e4 }
                c = listOf(r4(x0), r4(y0), r4(x1), r4(y1))
                onChange(c)
            },
        )
    }) {
        val w = size.width; val h = size.height
        val l = (c[0] * w).toFloat(); val t = (c[1] * h).toFloat(); val rr = (c[2] * w).toFloat(); val b = (c[3] * h).toFloat()
        val shade = Color.Black.copy(alpha = 0.55f)
        drawRect(shade, Offset(0f, 0f), Size(w, t))
        drawRect(shade, Offset(0f, b), Size(w, h - b))
        drawRect(shade, Offset(0f, t), Size(l, b - t))
        drawRect(shade, Offset(rr, t), Size(w - rr, b - t))
        drawRect(Color.White, Offset(l, t), Size(rr - l, b - t), style = Stroke(2.dp.toPx()))
        val k = 18.dp.toPx(); val sw = 4.dp.toPx()
        for ((x, y) in listOf(l to t, rr to t, rr to b, l to b)) {
            val sx = if (x == l) 1 else -1; val sy = if (y == t) 1 else -1
            drawLine(Color.White, Offset(x, y), Offset(x + sx * k, y), sw)
            drawLine(Color.White, Offset(x, y), Offset(x, y + sy * k), sw)
        }
    }
}

/** What the preview player does now. */
internal enum class PreviewStep { PAUSE, PLAY, RESTART }

/** Plays only when the person wants it and nothing is saved; at the end of the trimmed part it starts over only while playing. */
internal fun previewStep(t: Double, trim: List<Double>, ended: Boolean, playing: Boolean, busy: Boolean): PreviewStep = when {
    !playing || busy -> PreviewStep.PAUSE
    t >= trim[1] - 0.03 || ended -> PreviewStep.RESTART
    else -> PreviewStep.PLAY
}
