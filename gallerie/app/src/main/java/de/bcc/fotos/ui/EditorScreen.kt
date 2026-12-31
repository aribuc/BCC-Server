package de.bcc.fotos.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLSurfaceView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.Brightness7
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.outlined.Brightness4
import androidx.compose.material.icons.outlined.Brightness1
import androidx.compose.material.icons.outlined.ColorLens
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Gradient
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.Vignette
import androidx.compose.material.icons.outlined.Details
import androidx.compose.material.icons.outlined.Grain
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.outlined.Flare
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.AutoFixNormal
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.WbIncandescent
import androidx.compose.material.icons.outlined.WbTwilight
import androidx.compose.material.icons.outlined.BorderColor
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Draw
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.Flip
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import de.bcc.fotos.data.Photo
import de.bcc.fotos.editor.AiState
import de.bcc.fotos.editor.AiStep
import de.bcc.fotos.editor.ERASE_W
import de.bcc.fotos.editor.EraseStroke
import de.bcc.fotos.editor.FILTERS
import de.bcc.fotos.editor.ModelStore
import de.bcc.fotos.editor.aiJson
import de.bcc.fotos.editor.applyAi
import de.bcc.fotos.editor.blurOf
import de.bcc.fotos.editor.eraseOf
import de.bcc.fotos.editor.parseAi
import de.bcc.fotos.editor.strokesJson
import de.bcc.fotos.editor.uprightBitmap
import de.bcc.fotos.editor.lightOf
import de.bcc.fotos.editor.skyOf
import de.bcc.fotos.editor.withBlur
import de.bcc.fotos.editor.withStep
import de.bcc.fotos.editor.withErase
import de.bcc.fotos.editor.FilterChoice
import de.bcc.fotos.editor.Geo
import de.bcc.fotos.editor.GlRenderer
import de.bcc.fotos.editor.MARK_COLORS
import de.bcc.fotos.editor.Mark
import de.bcc.fotos.editor.Recipe
import de.bcc.fotos.editor.autoEnhance
import de.bcc.fotos.editor.copyable
import de.bcc.fotos.editor.docAspect
import de.bcc.fotos.editor.drawMarkup
import de.bcc.fotos.editor.findDocument
import de.bcc.fotos.editor.hitText
import de.bcc.fotos.editor.markupOps
import de.bcc.fotos.editor.pasteRecipe
import de.bcc.fotos.editor.turnRecipe

import de.bcc.fotos.editor.markupFits

import de.bcc.fotos.editor.moveQuad

import de.bcc.fotos.editor.simplifyPts
import de.bcc.fotos.editor.exifOrientation
import de.bcc.fotos.editor.geometry
import de.bcc.fotos.editor.histogramOf
import de.bcc.fotos.editor.renderThumbs
import de.bcc.fotos.editor.suggestions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Formats the own editor opens (others: "Mit anderer App bearbeiten"). */
val EDITABLE_MIMES = de.bcc.fotos.data.EDIT_MIMES

private enum class EdTab(val label: String, val icon: ImageVector) {
    SUGGEST("Vorschläge", Icons.Outlined.AutoAwesome),
    CROP("Zuschneiden", Icons.Outlined.Crop),
    ADJUST("Anpassen", Icons.Outlined.Tune),
    FILTER("Filter", Icons.Outlined.Palette),
    MARKUP("Markieren", Icons.Outlined.Draw),
    AI("KI", Icons.Outlined.AutoFixHigh),
}

/** KI preview: computed on an upright copy with at most this long side (saving computes at full size). */
private const val AI_PREVIEW = 1536
private val MODEL_MB = mapOf("modnet" to 26, "sky" to 88, "lama" to 198)
private val AI_RUNS = mapOf("erase" to "Wird entfernt …", "blur" to "Hintergrund wird unscharf …", "sky" to "Der Himmel wird ausgetauscht …", "light" to "Das Licht wird gesetzt …")
private val SKY_LOOKS = listOf("blue" to "Blau", "sunset" to "Sonnenuntergang")
/** Pending erase strokes are drawn like this until "Entfernen". */
private val ERASE_INK = Color(0x80E53935)

/** Markieren: tool key ("pen", "hl", "text"), label, icon */
private val TOOLS: List<Triple<String, String, ImageVector>> = listOf(
    Triple("pen", "Stift", Icons.Outlined.Draw), Triple("hl", "Textmarker", Icons.Outlined.BorderColor), Triple("text", "Text", Icons.Outlined.TextFields),
)
private val WIDTHS = listOf("Dünn", "Mittel", "Dick")
private val COLOR_NAMES = listOf("Weiß", "Schwarz", "Rot", "Orange", "Gelb", "Grün", "Blau", "Lila")

/** Text dialog: i = index of the text being changed, null = new text at (x, y) in the frame. */
private data class TextDlg(val i: Int?, val x: Double, val y: Double, val text: String)

private class EdSlider(val tone: Boolean, val key: String, val label: String, val min: Float)

private val SLIDERS = listOf(
    EdSlider(true, "bright", "Helligkeit", -100f), EdSlider(true, "contrast", "Kontrast", -100f),
    EdSlider(true, "white", "Weißpunkt", -100f), EdSlider(true, "highlights", "Lichter", -100f),
    EdSlider(true, "shadows", "Schatten", -100f), EdSlider(true, "black", "Schwarzpunkt", -100f),
    EdSlider(false, "sat", "Sättigung", -100f), EdSlider(false, "warmth", "Wärme", -100f),
    EdSlider(false, "tint", "Farbton", -100f), EdSlider(false, "skin", "Hautton", -100f),
    EdSlider(false, "blue", "Blautöne", -100f), EdSlider(false, "pop", "Pop", -100f),
    EdSlider(false, "vignette", "Vignette", -100f), EdSlider(false, "sharpen", "Schärfen", 0f),
    EdSlider(false, "denoise", "Entrauschen", 0f),
)

/** label to ratio (w/h); null = free, -1 = like the picture */
private val ASPECTS: List<Pair<String, Double?>> = listOf(
    "Frei" to null, "Original" to -1.0, "1:1" to 1.0, "4:3" to 4 / 3.0, "3:4" to 3 / 4.0, "16:9" to 16 / 9.0, "9:16" to 9 / 16.0,
)

private const val MIN_CROP = 0.05
private val RecipeSaver = Saver<Recipe, String>(save = { it.toJson().toString() }, restore = { Recipe.parse(org.json.JSONObject(it)) })
private val ID = Recipe()
private fun clampD(x: Double, lo: Double, hi: Double) = min(hi, max(lo, x))

/** Largest crop of pixel ratio `a` inside the frame W x H, centred on the current crop (as on the website). */
private fun fitAspect(crop: List<Double>, a: Double, W: Double, H: Double): List<Double> {
    val cx = (crop[0] + crop[2]) / 2; val cy = (crop[1] + crop[3]) / 2
    var w = (crop[2] - crop[0]) * W; var h = w / a
    if (h > (crop[3] - crop[1]) * H) { h = (crop[3] - crop[1]) * H; w = h * a }
    if (w > W) { w = W; h = w / a }
    if (h > H) { h = H; w = h * a }
    val nw = w / W; val nh = h / H
    val nx = clampD(cx - nw / 2, 0.0, 1 - nw); val ny = clampD(cy - nh / 2, 0.0, 1 - nh)
    return listOf(nx, ny, nx + nw, ny + nh)
}

/** Two-finger zoom in "Zuschneiden": a smaller crop around its centre (ratio kept). */
private fun scaleCrop(crop: List<Double>, f: Double): List<Double> {
    val w0 = crop[2] - crop[0]; val h0 = crop[3] - crop[1]
    var k = f
    k = max(k, MIN_CROP / min(w0, h0))
    k = min(k, 1.0 / max(w0, h0))
    val w = w0 * k; val h = h0 * k
    val cx = (crop[0] + crop[2]) / 2; val cy = (crop[1] + crop[3]) / 2
    val x = clampD(cx - w / 2, 0.0, 1 - w); val y = clampD(cy - h / 2, 0.0, 1 - h)
    return listOf(x, y, x + w, y + h)
}

/** Decoded preview (stored orientation, at most about 2048 px) + its EXIF orientation. */
private fun decodePreview(bytes: ByteArray): Pair<Bitmap, Int> {
    val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
    if (b.outWidth <= 0) throw IllegalArgumentException("Bild lässt sich nicht lesen.")
    var s = 1
    while (max(b.outWidth, b.outHeight) / s > 2048) s *= 2
    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
        ?: throw IllegalArgumentException("Bild lässt sich nicht lesen.")
    return bmp to exifOrientation(bytes)
}

/**
 * Own photo editor (like Google Fotos): Vorschläge, Zuschneiden, Anpassen, Filter, Markieren. Same recipe and shaders as
 * the website. Hold the picture to see the original; two fingers zoom the crop; Back asks before throwing changes away.
 * `load` gives the bytes the recipe applies to; `save` writes the result (true = saved). Without it Speichern closes.
 * `onCopy` gets tone, colour and filter for "Bearbeitung kopieren" (null = no copy button).
 */
@Composable
fun EditorScreen(
    photo: Photo,
    start: Recipe?,
    load: suspend () -> ByteArray,
    save: (suspend (Recipe, ByteArray, (AiState) -> Unit) -> Boolean)?,
    onDone: (Boolean) -> Unit,
    onCopy: ((Recipe) -> Unit)? = null,
    models: ModelStore? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val startR = remember(start) { start ?: ID }
    // survives turning the phone (activity is rebuilt): recipe as JSON
    var r by rememberSaveable(stateSaver = RecipeSaver) { mutableStateOf(startR) }
    var tab by rememberSaveable { mutableStateOf(EdTab.SUGGEST) }
    var adj by rememberSaveable { mutableStateOf(0) }                 // "Anpassen": the one tool whose slider is shown
    var aiMode by rememberSaveable { mutableStateOf<String?>(null) }  // "KI": null = choose, "erase", "blur", "light", "sky"
    var menu by remember { mutableStateOf(false) }
    var aspect by remember { mutableStateOf<Double?>(null) }
    var persp by remember { mutableStateOf(false) }
    var before by remember { mutableStateOf(false) }
    // zoom (not while cropping): two fingers zoom and move, one finger keeps drawing; double tap or "1:1" goes back
    var zoom by remember { mutableStateOf(ZoomView()) }
    var ask by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var src by remember { mutableStateOf<ByteArray?>(null) }
    var preview by remember { mutableStateOf<Pair<Bitmap, Int>?>(null) }
    var renderer by remember { mutableStateOf<GlRenderer?>(null) }
    val thumbs = remember { mutableStateMapOf<String, ImageBitmap>() }
    var tool by rememberSaveable { mutableStateOf("pen") }
    var mColor by rememberSaveable { mutableStateOf(2) }
    var mWidth by rememberSaveable { mutableStateOf(1) }
    var live by remember { mutableStateOf<Mark.Line?>(null) }
    var textDlg by remember { mutableStateOf<TextDlg?>(null) }
    // KI: pending strokes (not yet "Entfernen"), brush, the KI picture shown instead of the preview, progress
    var pend by remember { mutableStateOf<List<EraseStroke>>(emptyList()) }
    var livePts by remember { mutableStateOf<List<Double>?>(null) }
    var eraseW by rememberSaveable { mutableStateOf(1) }
    var aiSrc by remember { mutableStateOf<Pair<Bitmap, Int>?>(null) }
    var aiState by remember { mutableStateOf<AiState?>(null) }
    var aiBase by remember { mutableStateOf<Bitmap?>(null) }
    var askEraser by remember { mutableStateOf(false) }
    var loadEraser by remember { mutableStateOf(false) }      // the person allowed the download
    val aiCache = remember { LinkedHashMap<String, Bitmap>() }
    val dirty = r != startR

    LaunchedEffect(photo.key) {
        try {
            val bytes = load()
            val p = withContext(Dispatchers.Default) { decodePreview(bytes) }
            src = bytes
            preview = p
            val (bmp, o) = p
            val k = 160f / max(bmp.width, bmp.height)
            val small = withContext(Dispatchers.Default) {
                Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * k).roundToInt()), max(1, (bmp.height * k).roundToInt()), true)
            }
            val h = histogramOf(bmp)
            val list = buildList {
                add("f:none" to ID); add("auto" to autoEnhance(h))
                suggestions(h).forEach { add("s:" + it.first to it.second) }
                FILTERS.forEach { add("f:" + it.name to Recipe(filter = FilterChoice(it.name, 100.0))) }
            }
            val out = renderThumbs(ctx, small, o, list.map { it.second })
            list.forEachIndexed { i, (key, _) -> thumbs[key] = out[i].asImageBitmap() }
        } catch (e: Exception) {
            error = e.message ?: "Das Foto lässt sich nicht öffnen."
        }
    }
    // the KI picture is upright (orientation 1) and smaller; recipe coordinates are the same on both
    val view = aiSrc ?: preview
    LaunchedEffect(renderer, view) { val p = view; val rd = renderer; if (p != null && rd != null) rd.setSource(p.first, p.second) }
    val zoomOn = tab != EdTab.CROP
    LaunchedEffect(zoomOn) { if (!zoomOn) zoom = ZoomView() }
    LaunchedEffect(renderer, zoom) { renderer?.zoom = zoom }
    val aiKey = if (before) "" else aiJson(r.ai).toString()
    LaunchedEffect(preview, aiKey, loadEraser) {
        val p = preview ?: return@LaunchedEffect
        val steps = r.ai
        if (aiKey.isEmpty() || steps.isEmpty()) { aiSrc = null; return@LaunchedEffect }
        aiCache[aiKey]?.let { aiSrc = it to 1; return@LaunchedEffect }
        delay(300)
        val store = models
        if (store == null) { Toast.makeText(ctx, "KI geht nur mit dem NAS.", Toast.LENGTH_SHORT).show(); return@LaunchedEffect }
        try {
            val base = aiBase ?: withContext(Dispatchers.Default) {
                val up = uprightBitmap(p.first, p.second)
                val k = min(1f, AI_PREVIEW.toFloat() / max(up.width, up.height))
                if (k >= 1f) (if (up === p.first) up.copy(Bitmap.Config.ARGB_8888, false) else up)
                else Bitmap.createScaledBitmap(up, max(1, (up.width * k).roundToInt()), max(1, (up.height * k).roundToInt()), true)
                    .also { if (up !== p.first && it !== up) up.recycle() }
            }.also { aiBase = it }
            val work = withContext(Dispatchers.Default) { base.copy(Bitmap.Config.ARGB_8888, true) }
            val out = applyAi(work, steps, store, loadEraser) { s ->
                scope.launch {
                    if (s is AiState.Missing) Toast.makeText(ctx, s.text, Toast.LENGTH_SHORT).show()
                    else if (s !is AiState.Slow) aiState = s      // the text for the running step stays
                }
            }
            aiCache[aiKey] = out
            while (aiCache.size > 4) aiCache.remove(aiCache.keys.first())
            aiSrc = out to 1
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: de.bcc.fotos.editor.NeedModel) {
            askEraser = true
        } catch (e: Exception) {
            Toast.makeText(ctx, e.message ?: "KI ging nicht.", Toast.LENGTH_LONG).show()
            if (loadEraser && store.kept("lama") == null) loadEraser = false      // download broke off: ask again
        } catch (e: OutOfMemoryError) {
            Toast.makeText(ctx, "Zu wenig Speicher für die KI.", Toast.LENGTH_LONG).show()
        } finally {
            aiState = null
        }
    }

    // what is shown: in "Zuschneiden" the whole frame (crop drawn on top), while fixing perspective also without it
    val shown = when {
        before -> ID
        tab == EdTab.AI -> r.copy(geo = Geo(), markup = emptyList())     // KI works on the whole upright picture
        tab != EdTab.CROP -> r
        else -> r.copy(geo = r.geo.copy(crop = listOf(0.0, 0.0, 1.0, 1.0), persp = if (persp) null else r.geo.persp, aspect = if (persp) null else r.geo.aspect))
    }
    LaunchedEffect(renderer, shown) { renderer?.recipe = shown }

    val cancel = { if (dirty) ask = true else onDone(false) }
    BackHandler(enabled = !busy) { if (ask) ask = false else cancel() }
    // "Dokument": find the sheet on a small grey copy of the turned picture, then straighten it to its own shape
    val findDoc: () -> Unit = {
        val p = preview
        if (p != null && !busy) scope.launch {
            val (bmp, o) = p
            val base = Recipe(geo = Geo(rot = r.geo.rot, flipH = r.geo.flipH))
            val found = try {
                withContext(Dispatchers.Default) {
                    val k = min(1f, 256f / max(bmp.width, bmp.height))
                    val small = Bitmap.createScaledBitmap(bmp, max(8, (bmp.width * k).roundToInt()), max(8, (bmp.height * k).roundToInt()), true)
                    val out = renderThumbs(ctx, small, o, listOf(base))[0]
                    val w = out.width; val h = out.height
                    val px = IntArray(w * h)
                    out.getPixels(px, 0, w, 0, 0, w, h)
                    val gray = ByteArray(w * h) { i ->
                        val c = px[i]
                        (0.2126 * ((c shr 16) and 255) + 0.7152 * ((c shr 8) and 255) + 0.0722 * (c and 255)).roundToInt().toByte()
                    }
                    findDocument(gray, w, h)?.let { it to geometry(base, bmp.width, bmp.height, o) }
                }
            } catch (e: Exception) { null }
            aspect = null
            if (found == null) {
                Toast.makeText(ctx, "Kein Dokument gefunden", Toast.LENGTH_SHORT).show()
                persp = true
                r = r.copy(geo = r.geo.copy(aspect = null))   // fix by hand: free shape
            } else {
                val (q, f) = found
                persp = false
                r = r.copy(geo = r.geo.copy(straighten = 0.0, persp = q.toList(), aspect = docAspect(q, f.outW, f.outH), crop = listOf(0.0, 0.0, 1.0, 1.0)))
            }
        }
    }
    val textOk: (TextDlg) -> Unit = { dl ->
        textDlg = null
        val text = dl.text.trim().take(200)
        if (text.isNotEmpty()) {
            val m = if (dl.i == null) r.markup + Mark.Text(mColor, mWidth, dl.x, dl.y, text)
            else r.markup.mapIndexed { k, x -> if (k == dl.i && x is Mark.Text) x.copy(text = text) else x }
            if (markupFits(m, eraseOf(r))) r = Recipe.parse(r.copy(markup = m).toJson())
            else Toast.makeText(ctx, "Zu viele Striche. Lösche erst etwas.", Toast.LENGTH_SHORT).show()
        }
    }
    val frame: () -> Pair<Double, Double> = {
        preview?.let { (b, o) -> geometry(r.copy(geo = r.geo.copy(crop = listOf(0.0, 0.0, 1.0, 1.0))), b.width, b.height, o).let { it.outW.toDouble() to it.outH.toDouble() } }
            ?: (1.0 to 1.0)
    }
    val doSave: () -> Unit = {
        val bytes = src
        if (bytes != null && !busy) {
            if (save == null) onDone(false) else {
                busy = true
                scope.launch {
                    val onAi: (AiState) -> Unit = { s ->
                        scope.launch {
                            when (s) {
                                is AiState.Slow -> Toast.makeText(ctx, "Dauert etwas – bitte warten", Toast.LENGTH_SHORT).show()
                                is AiState.Missing -> Toast.makeText(ctx, s.text, Toast.LENGTH_SHORT).show()
                                else -> aiState = s
                            }
                        }
                    }
                    try { if (save(r, bytes, onAi)) onDone(true) }
                    catch (e: Exception) { Toast.makeText(ctx, e.message ?: "Speichern ging nicht.", Toast.LENGTH_LONG).show() }
                    finally { busy = false; aiState = null }
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF111111))) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = cancel, enabled = !busy) { Icon(Icons.Outlined.Close, "Abbrechen", tint = Color.White) }
            Text("Bearbeiten", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Box {
                IconButton(onClick = { menu = true }, enabled = !busy) { Icon(Icons.Outlined.MoreVert, "Mehr", tint = Color.White) }
                DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(16.dp)) {
                    DropdownMenuItem(text = { Text("Zurücksetzen") }, leadingIcon = { Icon(Icons.Outlined.RestartAlt, null) }, enabled = r != ID,
                        onClick = { menu = false; r = ID; aspect = null; persp = false; pend = emptyList() })
                    if (onCopy != null) DropdownMenuItem(text = { Text("Bearbeitung kopieren") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                        enabled = !copyable(r).isIdentity(),
                        onClick = { menu = false; onCopy(copyable(r)); Toast.makeText(ctx, "Bearbeitung kopiert", Toast.LENGTH_SHORT).show() })
                }
            }
            Spacer(Modifier.width(4.dp))
            Button(onClick = doSave, enabled = dirty && src != null && !busy) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Speichern")
            }
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val p = view
            val err = error
            if (err != null) {
                Text(err, color = Color(0xFFFF8888), modifier = Modifier.padding(16.dp))
            } else if (p == null) {
                CircularProgressIndicator()
            }
            if (p != null && err == null) {
                val g = geometry(shown, p.first.width, p.first.height, p.second)
                val pad = if (tab == EdTab.CROP) 28.dp else 8.dp
                val density = LocalDensity.current
                val availW = with(density) { (maxWidth - pad * 2).toPx() }
                val availH = with(density) { (maxHeight - pad * 2).toPx() }
                val scale = min(min(availW / g.outW, availH / g.outH), 4f * density.density)
                val wDp = with(density) { max(1f, g.outW * scale).toDp() }
                val hDp = with(density) { max(1f, g.outH * scale).toDp() }
                LaunchedEffect(wDp, hDp) { zoom = ZoomView() }
                Box(Modifier.size(wDp, hDp).clipToBounds().pointerInput(zoomOn) {
                    if (!zoomOn) return@pointerInput
                    // looks first (Initial pass): with two fingers down the gesture is a pinch, the drawing below gets nothing
                    awaitEachGesture {
                        var prev: Pair<Float, Offset>? = null
                        do {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            val down = ev.changes.filter { it.pressed }
                            if (down.size >= 2) {
                                val a = down[0].position; val b = down[1].position
                                val d = max(1f, (a - b).getDistance()); val c = (a + b) / 2f
                                val W = size.width.toFloat(); val H = size.height.toFloat()
                                prev?.let { (pd, pc) -> zoom = zoom.zoomAt(d / pd, pc.x, pc.y, W, H).pan(c.x - pc.x, c.y - pc.y, W, H) }
                                prev = d to c
                            }
                            if (prev != null) ev.changes.forEach { it.consume() }
                        } while (ev.changes.any { it.pressed })
                    }
                }) {
                    AndroidView(
                        factory = { c ->
                            GLSurfaceView(c).apply {
                                setEGLContextClientVersion(3)
                                preserveEGLContextOnPause = true
                                val rd = GlRenderer(c, this)
                                setRenderer(rd)
                                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                                renderer = rd
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    GlLifecycle(renderer)
                    // everything over the picture zooms with it; touches inside arrive in unzoomed box pixels
                    Box(Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom.s; scaleY = zoom.s; translationX = zoom.x; translationY = zoom.y
                        transformOrigin = TransformOrigin(0f, 0f)
                    }) {
                    // markup on top (not while comparing, not while moving the perspective corners)
                    val lv = live
                    if (!before && !(tab == EdTab.CROP && persp) && (shown.markup.isNotEmpty() || lv != null)) {
                        Canvas(Modifier.fillMaxSize().clipToBounds()) {      // marks outside the crop stay hidden, as in the saved JPEG
                            val ops = markupOps(if (lv != null) shown.markup + lv else shown.markup, shown.geo.crop, size.width.roundToInt(), size.height.roundToInt())
                            drawIntoCanvas { drawMarkup(it.nativeCanvas, ops) }
                        }
                    }
                    if (tab == EdTab.CROP) {
                        CropOverlay(r, persp, aspect, frame, onChange = { r = it }, onQuad = { q ->
                            val p = preview
                            r = if (p == null) r.copy(geo = r.geo.copy(persp = q))
                            else geometry(Recipe(geo = Geo(rot = r.geo.rot, flipH = r.geo.flipH)), p.first.width, p.first.height, p.second)
                                .let { f -> moveQuad(r, q, f.outW, f.outH) }
                        })
                    } else if (tab == EdTab.AI && aiMode == "erase") {
                        // red strokes over what should go; "Entfernen" then fills them
                        val lp = livePts
                        if (pend.isNotEmpty() || lp != null) {
                            Canvas(Modifier.fillMaxSize().clipToBounds()) {
                                val side = min(size.width, size.height)
                                fun ink(s: EraseStroke) {
                                    val sw = (ERASE_W[s.w] * side).toFloat()
                                    if (s.pts.size == 2) drawCircle(ERASE_INK, sw / 2, Offset((s.pts[0] * size.width).toFloat(), (s.pts[1] * size.height).toFloat()))
                                    else drawPath(Path().apply {
                                        moveTo((s.pts[0] * size.width).toFloat(), (s.pts[1] * size.height).toFloat())
                                        for (i in 1 until s.pts.size / 2) lineTo((s.pts[2 * i] * size.width).toFloat(), (s.pts[2 * i + 1] * size.height).toFloat())
                                    }, ERASE_INK, style = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                                }
                                for (s in pend) ink(s)
                                if (lp != null) ink(EraseStroke(eraseW, lp))
                            }
                        }
                        Box(Modifier.fillMaxSize().systemGestureExclusion().pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                down.consume()
                                if (aiState != null) return@awaitEachGesture
                                val W = size.width.toDouble(); val H = size.height.toDouble()
                                fun uv(o: Offset) = listOf(clampD(o.x / W, 0.0, 1.0), clampD(o.y / H, 0.0, 1.0))
                                val pts = uv(down.position).toMutableList()
                                var last = down.position
                                livePts = pts.toList()
                                var pinched = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (ch.isConsumed) { pinched = true; break }      // a second finger: zoom, not erase
                                    if (!ch.pressed) break
                                    ch.consume()
                                    if ((ch.position - last).getDistance() < 2f || pts.size >= 4000) continue
                                    last = ch.position
                                    pts += uv(ch.position)
                                    livePts = pts.toList()
                                }
                                livePts = null
                                if (!pinched) pend = pend + EraseStroke(eraseW, simplifyPts(pts))
                            }
                        })
                    } else if (tab == EdTab.AI && aiMode == "light" && lightOf(r) != null) {
                        // the lamp goes where the finger lets go
                        lightOf(r)?.at?.let { (x, y) ->
                            Canvas(Modifier.fillMaxSize()) {
                                val c = Offset((x * size.width).toFloat(), (y * size.height).toFloat())
                                drawCircle(Color.Black.copy(alpha = 0.4f), 13.dp.toPx(), c, style = Stroke(4.dp.toPx()))
                                drawCircle(Color.White, 13.dp.toPx(), c, style = Stroke(2.dp.toPx()))
                            }
                        }
                        Box(Modifier.fillMaxSize().pointerInput(Unit) {
                            fun put(o: Offset) { lightOf(r)?.let { r = withStep(r, it.copy(at = listOf(clampD(o.x / size.width.toDouble(), 0.0, 1.0), clampD(o.y / size.height.toDouble(), 0.0, 1.0)))) } }
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                down.consume()
                                var last = down.position
                                while (true) {
                                    val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    if (ch.isConsumed) return@awaitEachGesture      // a second finger: zoom
                                    last = ch.position
                                    if (!ch.pressed) break
                                    ch.consume()
                                }
                                put(last)
                            }
                        })
                    } else if (tab == EdTab.MARKUP) {
                        // drawing: points go into the frame (0..1 before crop); Text: tap = new text, tap a text = change, drag = move
                        // systemGestureExclusion: a stroke from the screen edge draws instead of going "back"
                        Box(Modifier.fillMaxSize().systemGestureExclusion().pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                down.consume()
                                val W = size.width.toDouble(); val H = size.height.toDouble()
                                fun toFrame(o: Offset): Pair<Double, Double> {
                                    val c = r.geo.crop
                                    val u = clampD(o.x / W, 0.0, 1.0); val v = clampD(o.y / H, 0.0, 1.0)
                                    return (c[0] + u * (c[2] - c[0])) to (c[1] + v * (c[3] - c[1]))
                                }
                                if (tool == "text") {
                                    val i = hitText(markupOps(r.markup, r.geo.crop, size.width, size.height), down.position.x, down.position.y)
                                    if (i < 0) {
                                        val (x, y) = toFrame(down.position)
                                        textDlg = TextDlg(null, x, y, "")
                                        return@awaitEachGesture
                                    }
                                    var moved = false
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) break
                                        if (!moved && (ch.position - down.position).getDistance() < 12f) continue
                                        moved = true
                                        ch.consume()
                                        val (x, y) = toFrame(ch.position)
                                        r = r.copy(markup = r.markup.mapIndexed { k, m -> if (k == i && m is Mark.Text) m.copy(x = x, y = y) else m })
                                    }
                                    if (moved) r = Recipe.parse(r.toJson())                      // rounds the new place
                                    else (r.markup.getOrNull(i) as? Mark.Text)?.let { textDlg = TextDlg(i, it.x, it.y, it.text) }
                                    return@awaitEachGesture
                                }
                                val (x0, y0) = toFrame(down.position)
                                val pts = mutableListOf(x0, y0)
                                var last = down.position
                                live = Mark.Line(tool, mColor, mWidth, pts.toList())
                                var pinched = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (ch.isConsumed) { pinched = true; break }      // a second finger: zoom, not draw
                                    if (!ch.pressed) break
                                    ch.consume()
                                    if ((ch.position - last).getDistance() < 2f || pts.size >= 4000) continue
                                    last = ch.position
                                    val (x, y) = toFrame(ch.position)
                                    pts += x; pts += y
                                    live = Mark.Line(tool, mColor, mWidth, pts.toList())
                                }
                                val line = live
                                live = null
                                if (!pinched && line is Mark.Line) {
                                    val m = r.markup + line.copy(pts = simplifyPts(line.pts))
                                    if (markupFits(m, eraseOf(r))) r = Recipe.parse(r.copy(markup = m).toJson())
                                    else Toast.makeText(ctx, "Zu viele Striche. Lösche erst etwas.", Toast.LENGTH_SHORT).show()
                                }
                            }
                        })
                    } else {
                        // hold to compare with the original
                        Box(Modifier.fillMaxSize().pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = { zoom = ZoomView() }, onPress = {
                                val job: Job = scope.launch { delay(120); before = true }
                                tryAwaitRelease()
                                job.cancel(); before = false
                            })
                        })
                    }
                    }
                    if (zoom.s > 1f) {
                        Text("1:1", color = Color.White, style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                                .pointerInput(Unit) { detectTapGestures { zoom = ZoomView() } }
                                .padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                    if (before) {
                        Text("Original", color = Color.White, style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 4.dp))
                    }
                }
            }
        }
        DisposableEffect(Unit) { onDispose { renderer?.release() } }

        Box(Modifier.fillMaxWidth().heightIn(min = 112.dp, max = 300.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
            when (tab) {
                EdTab.SUGGEST -> LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // suggestions change only tone, colour and filter: crop, turn and drawing stay
                    item { Thumb("Original", thumbs["f:none"], copyable(r).isIdentity()) { r = pasteRecipe(r, ID) } }
                    item { Thumb("Verbessern", thumbs["auto"], false) { renderer?.let { r = pasteRecipe(r, autoEnhance(it.histogram())) } } }
                    val h = renderer?.histogram()
                    if (h != null) items(suggestions(h)) { (label, rec) -> Thumb(label, thumbs["s:$label"], copyable(r) == copyable(rec)) { r = pasteRecipe(r, rec) } }
                }
                EdTab.CROP -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(ASPECTS) { (label, a) ->
                            FilterChip(selected = aspect == a, onClick = {
                                aspect = a
                                if (a != null) {
                                    val (W, H) = frame()
                                    r = r.copy(geo = r.geo.copy(crop = fitAspect(r.geo.crop, if (a < 0) W / H else a, W, H)))
                                }
                            }, label = { Text(label) })
                        }
                    }
                    EdSliderRow("Begradigen", "%.1f°".format(r.geo.straighten), r.geo.straighten.toFloat(), -45f..45f, onReset = {
                        r = r.copy(geo = r.geo.copy(straighten = 0.0))
                    }) { r = r.copy(geo = r.geo.copy(straighten = (it * 2).roundToInt() / 2.0)) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        ToolButton(Icons.AutoMirrored.Outlined.RotateRight, "Drehen", false) { r = turnRecipe(r, "rot") }
                        ToolButton(Icons.Outlined.Flip, "Spiegeln", false) { r = turnRecipe(r, "flip") }
                        ToolButton(Icons.Outlined.GridOn, "Perspektive", persp) { persp = !persp }
                        ToolButton(Icons.Outlined.DocumentScanner, "Dokument", false) { findDoc() }
                    }
                }
                EdTab.ADJUST -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    fun valueOf(x: EdSlider) = if (x.tone) r.tone[x.key] else r.color[x.key]
                    val s = SLIDERS[adj.coerceIn(0, SLIDERS.lastIndex)]
                    val v = valueOf(s)
                    val set = { x: Double -> r = if (s.tone) r.copy(tone = r.tone.with(s.key, x)) else r.copy(color = r.color.with(s.key, x)) }
                    EdSliderRow(s.label, v.roundToInt().toString(), v.toFloat(), s.min..100f, onReset = { set(0.0) }) { set(it.roundToInt().toDouble()) }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(SLIDERS.size) { i ->
                            val x = SLIDERS[i]
                            ToolButton(ADJUST_ICONS[x.key] ?: Icons.Outlined.Tune, x.label, i == adj, dot = valueOf(x) != 0.0) { adj = i }
                        }
                    }
                }
                EdTab.FILTER -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val name = r.filter?.name
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        item { Thumb("Keiner", thumbs["f:none"], name == null) { r = r.copy(filter = null) } }
                        items(FILTERS) { f ->
                            Thumb(f.label, thumbs["f:" + f.name], name == f.name) {
                                r = r.copy(filter = FilterChoice(f.name, if (r.filter?.name == f.name) r.filter!!.amount else 100.0))
                            }
                        }
                    }
                    r.filter?.let { fc ->
                        EdSliderRow("Stärke", fc.amount.roundToInt().toString(), fc.amount.toFloat(), 0f..100f, onReset = null) {
                            r = r.copy(filter = fc.copy(amount = it.roundToInt().toDouble()))
                        }
                    }
                }
                EdTab.AI -> {
                    val aiBusy = aiState != null || busy
                    val blur = blurOf(r)
                    val light = lightOf(r); val sky = skyOf(r)
                    val applyErase = {
                        // same rounding as a saved recipe (4 decimals), so the preview is what gets saved
                        val all = org.json.JSONArray().put(org.json.JSONObject().put("tool", "erase").put("strokes", strokesJson(eraseOf(r) + pend)))
                        val next = (parseAi(all).firstOrNull() as? AiStep.Erase)?.strokes ?: emptyList()
                        if (markupFits(r.markup, next)) { r = withErase(r, next); pend = emptyList() }
                        else Toast.makeText(ctx, "Zu viele Striche. Lösche erst etwas.", Toast.LENGTH_SHORT).show()
                    }
                    val msg = when (val s = aiState) {
                        is AiState.Load -> "KI-Modell wird vom NAS geladen (${MODEL_MB[s.model]} MB) – ${(s.progress * 100).roundToInt()} %"
                        is AiState.Run -> if (s.phone) "Wird auf dem Handy entfernt, das dauert etwa 20 Sekunden …"
                            else AI_RUNS[s.tool]
                        else -> null
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AiCard(Icons.Outlined.AutoFixNormal, "Wegradieren", "Störendes übermalen", aiMode == "erase", !busy, Modifier.weight(1f).fillMaxHeight()) { aiMode = "erase" }
                            AiCard(Icons.Outlined.BlurOn, "Hintergrund unscharf", if (blur > 0) "An" else "Person bleibt scharf", blur > 0, !busy, Modifier.weight(1f).fillMaxHeight()) {
                                aiMode = "blur"; if (blur == 0) r = withBlur(r, 50)
                            }
                        }
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AiCard(Icons.Outlined.WbIncandescent, "Porträtlicht", if (light != null) "An" else "Person aufhellen", light != null, !busy, Modifier.weight(1f).fillMaxHeight()) {
                                aiMode = "light"; if (light == null) r = withStep(r, AiStep.Light(50))
                            }
                            AiCard(Icons.Outlined.WbTwilight, "Himmel", if (sky != null) "An" else "Blau oder Sonnenuntergang", sky != null, !busy, Modifier.weight(1f).fillMaxHeight()) {
                                aiMode = "sky"; if (sky == null) r = withStep(r, AiStep.Sky("blue", 80))
                            }
                        }
                        when (aiMode) {
                            "erase" -> Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = {
                                    if (pend.isNotEmpty()) pend = pend.dropLast(1) else r = withErase(r, eraseOf(r).dropLast(1))
                                }, enabled = !aiBusy && (pend.isNotEmpty() || eraseOf(r).isNotEmpty())) { Icon(Icons.AutoMirrored.Outlined.Undo, "Rückgängig", tint = Color.White) }
                                WidthDots(eraseW) { eraseW = it }
                                Spacer(Modifier.weight(1f))
                                FilledTonalButton(onClick = applyErase, enabled = !aiBusy && pend.isNotEmpty()) { Text("Entfernen") }
                            }
                            "blur" -> if (blur > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { EdSliderRow("Stärke", "$blur", blur.toFloat(), 1f..100f, null) { r = withBlur(r, it.roundToInt()) } }
                                TextButton(onClick = { r = withBlur(r, 0) }, enabled = !busy) { Text("Aus") }
                            }
                            "light" -> if (light != null) Column {
                                Text("Tippe dorthin, wo das Licht hinsoll.", color = Color(0xFFAAAAAA), style = MaterialTheme.typography.bodySmall)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) { EdSliderRow("Stärke", "${light.amount}", light.amount.toFloat(), 1f..100f, null) { r = withStep(r, light.copy(amount = it.roundToInt())) } }
                                    TextButton(onClick = { r = withStep(r, light.copy(amount = 0)) }, enabled = !busy) { Text("Aus") }
                                }
                            }
                            "sky" -> if (sky != null) Column {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for ((look, label) in SKY_LOOKS) FilterChip(sky.look == look, { r = withStep(r, sky.copy(look = look)) }, { Text(label) }, enabled = !busy,
                                        colors = FilterChipDefaults.filterChipColors(labelColor = Color.White))
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) { EdSliderRow("Stärke", "${sky.amount}", sky.amount.toFloat(), 1f..100f, null) { r = withStep(r, sky.copy(amount = it.roundToInt())) } }
                                    TextButton(onClick = { r = withStep(r, sky.copy(amount = 0)) }, enabled = !busy) { Text("Aus") }
                                }
                            }
                            else -> Text("Wähle ein Werkzeug.", color = Color(0xFFAAAAAA), style = MaterialTheme.typography.bodySmall)
                        }
                        if (msg != null) Text(msg, color = Color.White, style = MaterialTheme.typography.bodySmall)
                    }
                }
                EdTab.MARKUP -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        for ((t, label, icon) in TOOLS) ToolButton(icon, label, tool == t) { tool = t }
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { r = r.copy(markup = r.markup.dropLast(1)) }, enabled = r.markup.isNotEmpty()) {
                            Icon(Icons.AutoMirrored.Outlined.Undo, "Rückgängig", tint = if (r.markup.isNotEmpty()) Color.White else Color.White.copy(alpha = 0.35f))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MARK_COLORS.forEachIndexed { i, c ->
                                Box(Modifier.size(32.dp).clip(CircleShape).background(Color(c))
                                    .border(if (mColor == i) 3.dp else 1.dp, if (mColor == i) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.4f), CircleShape)
                                    .clickable(onClickLabel = COLOR_NAMES[i]) { mColor = i })
                            }
                        }
                        if (tool != "text") WidthDots(mWidth) { mWidth = it }
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (t in EdTab.entries) {
                val on = t == tab
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(if (on) Color.White.copy(alpha = 0.12f) else Color.Transparent)
                        .clickable { tab = t }.padding(horizontal = 2.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(t.icon, null, tint = if (on) Color.White else Color(0xFFAAAAAA))
                    Text(t.label, color = if (on) Color.White else Color(0xFFAAAAAA), maxLines = 1, softWrap = false,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, letterSpacing = 0.sp))
                }
            }
        }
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
    if (askEraser) {
        // without the model nothing is erased: the strokes go back to "not applied yet"
        val no = { askEraser = false; pend = eraseOf(r) + pend; r = withErase(r, emptyList()) }
        AlertDialog(
            onDismissRequest = no,
            title = { Text("Auf dem Handy radieren?") },
            text = { Text("Dein Server kann gerade nicht radieren. Dein Handy kann es selbst, braucht dafür aber einmal ein KI-Modell (${MODEL_MB["lama"]} MB, am besten im WLAN). Danach dauert jedes Radieren etwa 20 Sekunden.") },
            confirmButton = { TextButton(onClick = { askEraser = false; loadEraser = true }) { Text("Laden") } },
            dismissButton = { TextButton(onClick = no) { Text("Abbrechen") } },
        )
    }
    textDlg?.let { dl ->
        AlertDialog(
            onDismissRequest = { textDlg = null },
            title = { Text(if (dl.i == null) "Text" else "Text ändern") },
            text = { OutlinedTextField(dl.text, { textDlg = dl.copy(text = it.take(200)) }, singleLine = true, label = { Text("Text") }) },
            confirmButton = { TextButton(onClick = { textOk(dl) }, enabled = dl.text.isNotBlank()) { Text("OK") } },
            dismissButton = {
                Row {
                    if (dl.i != null) TextButton(onClick = {
                        textDlg = null
                        r = r.copy(markup = r.markup.filterIndexed { k, _ -> k != dl.i })
                    }) { Text("Löschen") }
                    TextButton(onClick = { textDlg = null }) { Text("Abbrechen") }
                }
            },
        )
    }
}

@Composable
private fun Thumb(label: String, img: ImageBitmap?, on: Boolean, onClick: () -> Unit) {
    Column(Modifier.width(76.dp).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.08f))
                .border(2.dp, if (on) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Outlined.AutoAwesome, null, tint = Color(0xFFAAAAAA))
        }
        Text(label, color = if (on) Color.White else Color(0xFFDDDDDD), style = MaterialTheme.typography.labelSmall,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
    }
}

private val ADJUST_ICONS = mapOf(
    "bright" to Icons.Outlined.LightMode, "contrast" to Icons.Outlined.Contrast, "white" to Icons.Outlined.Brightness7,
    "highlights" to Icons.Outlined.Flare, "shadows" to Icons.Outlined.Brightness4, "black" to Icons.Outlined.Brightness1,
    "sat" to Icons.Outlined.ColorLens, "warmth" to Icons.Outlined.Thermostat, "tint" to Icons.Outlined.Gradient,
    "skin" to Icons.Outlined.Face, "blue" to Icons.Outlined.WaterDrop, "pop" to Icons.Outlined.AutoAwesome,
    "vignette" to Icons.Outlined.Vignette, "sharpen" to Icons.Outlined.Details, "denoise" to Icons.Outlined.Grain,
)

/** Round tool button with its name below (Google Fotos style); [dot] = this tool changed the picture. */
@Composable
private fun ToolButton(icon: ImageVector, label: String, on: Boolean, enabled: Boolean = true, dot: Boolean = false, onClick: () -> Unit) {
    val bg by androidx.compose.animation.animateColorAsState(if (on) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.10f), label = "tool")
    Column(Modifier.width(68.dp).clip(RoundedCornerShape(16.dp)).clickable(enabled = enabled, onClickLabel = label, onClick = onClick).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box {
            Box(Modifier.size(48.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = if (on) MaterialTheme.colorScheme.onPrimary else if (enabled) Color.White else Color.White.copy(alpha = 0.35f))
            }
            if (dot) Box(Modifier.align(Alignment.TopEnd).size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary)
                .border(2.dp, Color(0xFF111111), CircleShape))
        }
        Spacer(Modifier.size(4.dp))
        Text(label, color = if (on) Color.White else Color(0xFFBBBBBB), style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/** Line width as three dots of growing size. */
@Composable
private fun WidthDots(sel: Int, onSel: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        WIDTHS.forEachIndexed { i, label ->
            Box(Modifier.size(40.dp).clip(CircleShape).background(if (sel == i) Color.White.copy(alpha = 0.18f) else Color.Transparent)
                .clickable(onClickLabel = label) { onSel(i) }, contentAlignment = Alignment.Center) {
                Box(Modifier.size((6 + i * 6).dp).clip(CircleShape).background(Color.White))
            }
        }
    }
}

/** Big choice card in "KI". */
@Composable
private fun AiCard(icon: ImageVector, title: String, sub: String, on: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val bg by androidx.compose.animation.animateColorAsState(if (on) MaterialTheme.colorScheme.primaryContainer else Color.White.copy(alpha = 0.08f), label = "ai")
    Row(modifier.clip(RoundedCornerShape(20.dp)).background(bg).clickable(enabled = enabled, onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (on) MaterialTheme.colorScheme.onPrimaryContainer else Color.White)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, color = if (on) MaterialTheme.colorScheme.onPrimaryContainer else Color.White, style = MaterialTheme.typography.titleSmall)
            Text(sub, color = if (on) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f) else Color(0xFFAAAAAA), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun EdSliderRow(label: String, value: String, v: Float, range: ClosedFloatingPointRange<Float>, onReset: (() -> Unit)?, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().then(if (onReset != null) Modifier.pointerInput(Unit) { detectTapGestures(onDoubleTap = { onReset() }) } else Modifier)) {
            Text(label, color = Color(0xFFEEEEEE), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(value, color = Color(0xFFAAAAAA), style = MaterialTheme.typography.bodyMedium)
        }
        Slider(v, onChange, valueRange = range, colors = SliderDefaults.colors(inactiveTrackColor = Color.White.copy(alpha = 0.2f)))
    }
}

/**
 * Crop box with handles over the whole frame (or the perspective quad). One finger drags a handle or the box,
 * two fingers zoom the crop. Coordinates are 0..1 of the shown frame, like on the website.
 */
@Composable
private fun CropOverlay(r: Recipe, persp: Boolean, aspect: Double?, frame: () -> Pair<Double, Double>, onChange: (Recipe) -> Unit, onQuad: (List<Double>) -> Unit) {
    val cur by rememberUpdatedState(r)
    val setQuad by rememberUpdatedState(onQuad)
    val asp by rememberUpdatedState(aspect)
    val fr by rememberUpdatedState(frame)
    val set by rememberUpdatedState(onChange)
    val handleR = with(LocalDensity.current) { 28.dp.toPx() }
    val stroke = with(LocalDensity.current) { 1.5.dp.toPx() }
    val dot = with(LocalDensity.current) { 7.dp.toPx() }
    Canvas(
        Modifier.fillMaxSize().systemGestureExclusion().pointerInput(persp) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val W = size.width.toDouble(); val H = size.height.toDouble()
                val startCrop = cur.geo.crop
                val startQuad = cur.geo.persp ?: listOf(0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0)
                val px = down.position.x / W; val py = down.position.y / H
                // which handle: quad corner, crop handle, or the box itself
                var kind: String? = null
                var corner = -1
                if (persp) {
                    var best = Double.MAX_VALUE
                    for (i in 0 until 4) {
                        val d = Math.hypot((startQuad[i * 2] - px) * W, (startQuad[i * 2 + 1] - py) * H)
                        if (d < handleR * 1.5 && d < best) { best = d; corner = i }
                    }
                } else {
                    val (x0, y0, x1, y1) = startCrop
                    val pts = mapOf("nw" to (x0 to y0), "n" to ((x0 + x1) / 2 to y0), "ne" to (x1 to y0), "e" to (x1 to (y0 + y1) / 2),
                        "se" to (x1 to y1), "s" to ((x0 + x1) / 2 to y1), "sw" to (x0 to y1), "w" to (x0 to (y0 + y1) / 2))
                    var best = Double.MAX_VALUE
                    for ((k, v) in pts) {
                        val d = Math.hypot((v.first - px) * W, (v.second - py) * H)
                        if (d < handleR && d < best) { best = d; kind = k }
                    }
                    if (kind == null && px in x0..x1 && py in y0..y1) kind = "move"
                }
                var pinched = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    if (pressed.size >= 2) {
                        if (!persp) {
                            val z = ev.calculateZoom()
                            if (z != 1f && z > 0f) set(cur.copy(geo = cur.geo.copy(crop = scaleCrop(cur.geo.crop, 1.0 / z))))
                        }
                        pinched = true
                        ev.changes.forEach { it.consume() }
                        continue
                    }
                    if (pinched) continue          // one finger left after a pinch: no jump
                    val ch = pressed.first()
                    val dx = (ch.position.x - down.position.x) / W; val dy = (ch.position.y - down.position.y) / H
                    ch.consume()
                    if (persp) {
                        if (corner < 0) continue
                        val q = startQuad.toMutableList()
                        q[corner * 2] = clampD(startQuad[corner * 2] + dx, 0.0, 1.0)
                        q[corner * 2 + 1] = clampD(startQuad[corner * 2 + 1] + dy, 0.0, 1.0)
                        setQuad(q)
                        continue
                    }
                    val k = kind ?: continue
                    var (x0, y0, x1, y1) = startCrop
                    if (k == "move") {
                        val w = x1 - x0; val h = y1 - y0
                        x0 = clampD(x0 + dx, 0.0, 1 - w); y0 = clampD(y0 + dy, 0.0, 1 - h); x1 = x0 + w; y1 = y0 + h
                    } else {
                        if ('w' in k) x0 = clampD(x0 + dx, 0.0, x1 - MIN_CROP)
                        if ('e' in k) x1 = clampD(x1 + dx, x0 + MIN_CROP, 1.0)
                        if ('n' in k) y0 = clampD(y0 + dy, 0.0, y1 - MIN_CROP)
                        if ('s' in k) y1 = clampD(y1 + dy, y0 + MIN_CROP, 1.0)
                        val a0 = asp
                        if (a0 != null) {
                            val (FW, FH) = fr()
                            val a = if (a0 < 0) FW / FH else a0
                            if (k == "n" || k == "s") { val w = (y1 - y0) * FH * a / FW; val cx = (x0 + x1) / 2; x0 = cx - w / 2; x1 = cx + w / 2 }
                            else {
                                val h = (x1 - x0) * FW / a / FH
                                if ('n' in k) y0 = y1 - h else if ('s' in k) y1 = y0 + h else { val cy = (y0 + y1) / 2; y0 = cy - h / 2; y1 = cy + h / 2 }
                            }
                            if (x0 < 0 || y0 < 0 || x1 > 1 || y1 > 1) continue      // would leave the picture
                        }
                    }
                    set(cur.copy(geo = cur.geo.copy(crop = listOf(x0, y0, x1, y1))))
                }
            }
        },
    ) {
        val W = size.width; val H = size.height
        if (persp) {
            val q = r.geo.persp ?: listOf(0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0)
            val path = Path().apply {
                moveTo((q[0] * W).toFloat(), (q[1] * H).toFloat())
                for (i in 1 until 4) lineTo((q[i * 2] * W).toFloat(), (q[i * 2 + 1] * H).toFloat())
                close()
            }
            drawPath(path, Color(0x264B8DF8))
            drawPath(path, Color.White, style = Stroke(stroke))
            for (i in 0 until 4) {
                val c = Offset((q[i * 2] * W).toFloat(), (q[i * 2 + 1] * H).toFloat())
                drawCircle(Color.White, dot + 2, c); drawCircle(Color(0xFF4B8DF8), dot, c)
            }
        } else {
            val (x0, y0, x1, y1) = r.geo.crop.map { it.toFloat() }
            val tl = Offset(x0 * W, y0 * H); val sz = Size((x1 - x0) * W, (y1 - y0) * H)
            clipRect(tl.x, tl.y, tl.x + sz.width, tl.y + sz.height, clipOp = ClipOp.Difference) { drawRect(Color.Black.copy(alpha = 0.55f)) }
            drawRect(Color.White.copy(alpha = 0.9f), tl, sz, style = Stroke(stroke))
            for (i in 1..2) {
                drawLine(Color.White.copy(alpha = 0.25f), Offset(tl.x + sz.width * i / 3, tl.y), Offset(tl.x + sz.width * i / 3, tl.y + sz.height))
                drawLine(Color.White.copy(alpha = 0.25f), Offset(tl.x, tl.y + sz.height * i / 3), Offset(tl.x + sz.width, tl.y + sz.height * i / 3))
            }
            for ((hx, hy) in listOf(x0 to y0, (x0 + x1) / 2 to y0, x1 to y0, x1 to (y0 + y1) / 2, x1 to y1, (x0 + x1) / 2 to y1, x0 to y1, x0 to (y0 + y1) / 2)) {
                drawCircle(Color.White, dot, Offset(hx * W, hy * H))
            }
        }
    }
}

/** „Wie speichern?“ wie auf der Website: Ersetzen (Original bleibt versteckt) oder als Kopie. */
@Composable
fun SaveEditDialog(onReplace: () -> Unit, onCopy: () -> Unit, onDismiss: () -> Unit, videos: Boolean = false) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wie speichern?") },
        text = { Text("Ersetzen: Das Original bleibt versteckt und lässt sich wiederherstellen. Als Kopie: Beide ${if (videos) "Videos" else "Fotos"} bleiben.") },
        confirmButton = { TextButton(onClick = onReplace) { Text("Ersetzen") } },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Abbrechen") }
                TextButton(onClick = onCopy) { Text("Als Kopie") }
            }
        },
    )
}

/** GLSurfaceView pauses with the app (GL thread stops) and resumes with it. */
@Composable
private fun GlLifecycle(renderer: GlRenderer?) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner, renderer) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> renderer?.view?.onPause()
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> renderer?.view?.onResume()
                else -> {}
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
}
