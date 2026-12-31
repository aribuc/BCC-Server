package de.bcc.fotos.editor

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Matrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * KI steps on a picture: erase with LaMa on the NAS (only the 512 x 512 cut-out goes there, see [InpaintApi]) or, when
 * the NAS cannot, with the same model on the phone. On the phone (onnxruntime-android, CPU) also background blur and
 * portrait light (MODNet finds the person) and a new sky (sky model).
 * Input and output are upright ARGB bitmaps of the same size; the GPU renderer then does the rest of the recipe.
 * Same steps as bcc-platform/web/apps/nas/src/photos/editor/aiRun.ts. Sessions are opened per run and closed after it.
 */
sealed class AiState {
    data class Load(val model: String, val progress: Float) : AiState()
    data class Run(val tool: String, val phone: Boolean = false) : AiState()
    data object Slow : AiState()
    /** The tool found nothing to work on: [text] says what. */
    data class Missing(val text: String) : AiState()
}

/** The background is blurred on a copy with at most this long side, then scaled up (a blur has no fine detail to lose). */
private const val BLUR_SIDE = 2048
/** Rows per strip when mixing person and background (keeps the extra memory small on big photos). */
private const val STRIP = 256

/** Telemetry off: onnxruntime would otherwise report to Microsoft (its start provider is removed in the manifest too). */
private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment().also { runCatching { it.setTelemetry(false) } } }

private inline fun <T> session(file: java.io.File, f: (OrtSession) -> T): T =
    OrtSession.SessionOptions().use { o ->
        o.setIntraOpNumThreads(max(1, min(4, Runtime.getRuntime().availableProcessors())))
        env.createSession(file.path, o).use(f)
    }

/** Upright (EXIF orientation applied), mutable ARGB. Returns `bmp` itself when it already is that; else a new bitmap. */
fun uprightBitmap(bmp: Bitmap, orientation: Int): Bitmap {
    val m = Matrix()
    when (orientation) {
        2 -> m.setScale(-1f, 1f)
        3 -> m.setRotate(180f)
        4 -> m.setScale(1f, -1f)
        5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
        6 -> m.setRotate(90f)
        7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
        8 -> m.setRotate(-90f)
    }
    val out = if (m.isIdentity) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    return if (out.isMutable && out.config == Bitmap.Config.ARGB_8888) out
    else out.copy(Bitmap.Config.ARGB_8888, true).also { if (out !== bmp) out.recycle() }
}

/** The NAS eraser (POST /api/edit/erase): [ERASE_REQ] bytes in, [ERASE_OUT] bytes RGB out. Throws IOException without network. */
fun interface InpaintApi { fun erase(req: ByteArray): ByteArray }

/**
 * One eraser call at a time from this phone, and the same job again (blur moved, "Original" held) gets the kept answer
 * instead of a new server call. Keeps the last `n` answers; failures are not kept. Key: SHA-256 of the job, never sent.
 */
class EraseMemo(private val api: InpaintApi, private val n: Int = 4) : InpaintApi {
    private val kept = object : LinkedHashMap<String, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > n
    }

    @Synchronized override fun erase(req: ByteArray): ByteArray {
        val k = java.security.MessageDigest.getInstance("SHA-256").digest(req).joinToString("") { "%02x".format(it) }
        return kept[k] ?: api.erase(req).also { kept[k] = it }
    }
}

/** LaMa takes exactly 512 x 512. */
private const val LAMA = ERASE_SIDE

private fun erase(bmp: Bitmap, strokes: List<EraseStroke>, inpaint: InpaintApi) {
    val w = bmp.width; val h = bmp.height
    val full = strokeMask(strokes, w, h)
    val c = eraseCrop(full, w, h)?.copy(sw = LAMA, sh = LAMA) ?: return
    // the server sees only the crop around the hole, scaled to 512 x 512; the hole grows a little and gets a soft edge
    val part = Bitmap.createBitmap(bmp, c.x, c.y, c.w, c.h)
    val small = Bitmap.createScaledBitmap(part, LAMA, LAMA, true)
    val n = LAMA * LAMA
    val px = IntArray(n).also { small.getPixels(it, 0, LAMA, 0, 0, LAMA, LAMA) }
    if (small !== part) small.recycle()
    part.recycle()
    val edge = eraseEdge(cropMask(full, w, c), LAMA, LAMA)
    val res = unpackErase(inpaint.erase(packErase(px, edge.mask)))
    // back to crop size, the soft edge as a grey picture scaled the same way
    val grey = IntArray(n) { i -> val a = edge.alpha[i].toInt() and 255; (0xFF shl 24) or (a shl 16) or (a shl 8) or a }
    val rs = Bitmap.createBitmap(res, LAMA, LAMA, Bitmap.Config.ARGB_8888)
    val gs = Bitmap.createBitmap(grey, LAMA, LAMA, Bitmap.Config.ARGB_8888)
    val big = Bitmap.createScaledBitmap(rs, c.w, c.h, true)
    if (big !== rs) rs.recycle()
    val alphaBig = Bitmap.createScaledBitmap(gs, c.w, c.h, true)
    if (alphaBig !== gs) gs.recycle()
    try {
        // strip by strip, so big holes in big photos need little extra memory
        val fill = IntArray(c.w * min(STRIP, c.h)); val cur = IntArray(fill.size); val g = IntArray(fill.size)
        var y = 0
        while (y < c.h) {
            val rows = min(STRIP, c.h - y)
            big.getPixels(fill, 0, c.w, 0, y, c.w, rows); bmp.getPixels(cur, 0, c.w, c.x, c.y + y, c.w, rows)
            alphaBig.getPixels(g, 0, c.w, 0, y, c.w, rows)
            blendHole(cur, fill, g, full, w, c, y, rows)
            bmp.setPixels(cur, 0, c.w, c.x, c.y + y, c.w, rows)
            y += rows
        }
    } finally { big.recycle(); alphaBig.recycle() }
}

/** The server's eraser (bcc-inpaint) on this phone. Measured on a Redmi Note 13: 5 s to open, 16 s to fill, 850 MB. */
private fun phoneEraser(model: java.io.File) = InpaintApi { req ->
    val n = LAMA * LAMA; val side = LAMA.toLong()
    val img = FloatBuffer.allocate(3 * n)
    for (c in 0..2) for (i in 0 until n) img.put((req[3 * i + c].toInt() and 255) / 255f)
    img.rewind()
    val mask = FloatBuffer.allocate(n)
    for (i in 0 until n) mask.put(req[3 * n + i].toFloat())
    mask.rewind()
    try {
        session(model) { s ->
            OnnxTensor.createTensor(env, img, longArrayOf(1, 3, side, side)).use { ti ->
                OnnxTensor.createTensor(env, mask, longArrayOf(1, 1, side, side)).use { tm ->
                    s.run(mapOf("image" to ti, "mask" to tm)).use { r ->
                        val b = (r.get(0) as OnnxTensor).floatBuffer        // RGB 0..255, one colour after the other
                        ByteArray(ERASE_OUT) { b.get(it % 3 * n + it / 3).roundToInt().coerceIn(0, 255).toByte() }
                    }
                }
            }
        }
    } catch (e: OrtException) { throw java.io.IOException("Dieses Handy schafft das Radieren nicht.", e) }
}

/** The model needs so much memory that only one eraser may run (a dropped preview still runs to its end). */
private val onePhoneEraser = Mutex()

/** What a model found, [w] x [h] bytes (0..255), and the small picture it saw. */
private class Found(val mask: ByteArray, val small: IntArray, val w: Int, val h: Int)

/** Runs a model that answers with one mask; null = it found nothing. Input: (colour / 255 - mean) / std, R G B. */
private fun find(bmp: Bitmap, model: java.io.File, w: Int, h: Int, mean: FloatArray, std: FloatArray): Found? {
    val n = w * h
    val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
    val px = IntArray(n).also { scaled.getPixels(it, 0, w, 0, 0, w, h) }
    if (scaled !== bmp) scaled.recycle()
    val input = FloatBuffer.allocate(3 * n)
    for (c in 0..2) for (i in 0 until n) input.put((((px[i] shr (16 - 8 * c)) and 255) / 255f - mean[c]) / std[c])
    input.rewind()
    val a = session(model) { s ->
        OnnxTensor.createTensor(env, input, longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { r ->
                val b = (r.get(0) as OnnxTensor).floatBuffer
                FloatArray(b.remaining()).also { b.get(it) }
            }
        }
    }
    val mask = ByteArray(n) { (min(1f, max(0f, a[it])) * 255).roundToInt().toByte() }
    return if (hasPerson(mask)) Found(mask, px, w, h) else null
}

private val HALF = floatArrayOf(0.5f, 0.5f, 0.5f)
private fun findPerson(bmp: Bitmap, model: java.io.File): Found? = modnetSize(bmp.width, bmp.height).let { (w, h) -> find(bmp, model, w, h, HALF, HALF) }

/** Goes over the picture in strips: [f] changes the pixels (first count = mask size), the masks come scaled up smoothly. */
private fun strips(bmp: Bitmap, masks: List<ByteArray>, mw: Int, mh: Int, f: (px: IntArray, masks: List<ByteArray>, y0: Int, rows: Int) -> Unit) {
    val w = bmp.width; val h = bmp.height
    val big = masks.map { m ->
        val grey = Bitmap.createBitmap(IntArray(mw * mh) { val v = m[it].toInt() and 255; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }, mw, mh, Bitmap.Config.ARGB_8888)
        Bitmap.createScaledBitmap(grey, w, h, true).also { if (it !== grey) grey.recycle() }
    }
    try {
        val px = IntArray(w * STRIP); val g = IntArray(w * STRIP)
        for (y in 0 until h step STRIP) {
            val rows = min(STRIP, h - y)
            bmp.getPixels(px, 0, w, 0, y, w, rows)
            f(px, big.map { b -> b.getPixels(g, 0, w, 0, y, w, rows); ByteArray(w * rows) { g[it].toByte() } }, y, rows)
            bmp.setPixels(px, 0, w, 0, y, w, rows)
        }
    } finally { big.forEach { it.recycle() } }
}

private fun blur(bmp: Bitmap, amount: Int, person: Found) {
    val w = bmp.width; val h = bmp.height
    // background: blurred on a smaller copy (radius scaled the same way), then scaled up
    val k = min(1.0, BLUR_SIDE.toDouble() / max(w, h))
    val bw = max(1, (w * k).roundToInt()); val bh = max(1, (h * k).roundToInt())
    val bs = Bitmap.createScaledBitmap(bmp, bw, bh, true)
    val bpx = IntArray(bw * bh).also { bs.getPixels(it, 0, bw, 0, 0, bw, bh) }
    if (bs !== bmp) bs.recycle()
    val blurred = Bitmap.createBitmap(boxBlur3(bpx, bw, bh, blurRadius(amount, bw, bh)), bw, bh, Bitmap.Config.ARGB_8888)
    val blurBig = Bitmap.createScaledBitmap(blurred, w, h, true)
    if (blurBig !== blurred) blurred.recycle()
    try {
        val b = IntArray(w * STRIP)
        strips(bmp, listOf(person.mask), person.w, person.h) { px, (alpha), y, rows ->
            blurBig.getPixels(b, 0, w, 0, y, w, rows)
            composite(px, b, alpha).copyInto(px)
        }
    } finally { blurBig.recycle() }
}

private fun light(bmp: Bitmap, s: AiStep.Light, person: Found) {
    val at = s.at ?: headOf(person.mask, person.w, person.h)
    strips(bmp, listOf(person.mask), person.w, person.h) { px, (alpha), y, _ -> lightMix(px, alpha, bmp.width, bmp.height, y, s.amount, at) }
}

/** false = no sky found (picture unchanged) */
private fun sky(bmp: Bitmap, s: AiStep.Sky, model: java.io.File): Boolean {
    val f = find(bmp, model, SKY_SIDE, SKY_SIDE, floatArrayOf(0.485f, 0.456f, 0.406f), floatArrayOf(0.229f, 0.224f, 0.225f)) ?: return false
    val info = skyInfo(f.small, f.mask, f.w, f.h)
    strips(bmp, listOf(f.mask, growSky(f.mask, f.w, f.h)), f.w, f.h) { px, (mask, wide), y, _ -> skyMix(px, mask, wide, bmp.width, bmp.height, y, s.look, s.amount, info) }
    return true
}

const val NEED_NAS = "Radieren braucht Verbindung zum NAS."

/** The NAS said no. [cannot] = it has no eraser (or it is broken), else its own message is shown (busy, too many jobs). */
class EraseRefused(msg: String, val cannot: Boolean) : java.io.IOException(msg)

/** The phone has to erase and the model for it is not here yet: the editor asks before it loads 198 MB. */
class NeedModel : java.io.IOException("Der Server kann gerade nicht radieren.")

/** After the NAS failed with [e]: the model to erase on this phone. Throws what the person should see if that does not work either. */
internal suspend fun phoneModel(e: java.io.IOException, store: ModelStore, load: Boolean, onState: (AiState) -> Unit): java.io.File {
    if (e is EraseRefused && !e.cannot) throw e
    store.kept("lama")?.let { return it }
    if (e !is EraseRefused) throw java.io.IOException(NEED_NAS, e)      // no connection, so no download either
    if (!load) throw if (store.offers("lama")) NeedModel() else e
    return store.get("lama") { onState(AiState.Load("lama", it)) }
}

/**
 * Applies the KI steps to `bmp` (upright, mutable ARGB, changed in place and returned). Models come from `store`
 * (own NAS, checked). After 20 s `onState(Slow)` tells the person it takes long. `loadEraser` = the person allowed the
 * download of the eraser model, see [NeedModel].
 */
suspend fun applyAi(bmp: Bitmap, ai: List<AiStep>, store: ModelStore, loadEraser: Boolean = false, onState: (AiState) -> Unit = {}): Bitmap = coroutineScope {
    val slow = launch { delay(20_000); onState(AiState.Slow) }
    try {
        // blur and light share the search for the person (it runs once, before the blur)
        var searched = false; var person: Found? = null
        suspend fun person(): Found? {
            if (!searched) {
                val f = store.get("modnet") { onState(AiState.Load("modnet", it)) }
                person = withContext(Dispatchers.Default) { findPerson(bmp, f) }
                searched = true
                if (person == null) onState(AiState.Missing("Keine Person gefunden"))
            }
            return person
        }
        for (s in ai) {
            when (s) {
                is AiStep.Erase -> if (s.strokes.isNotEmpty()) {
                    val api = store.inpaint ?: throw java.io.IOException(NEED_NAS)
                    onState(AiState.Run("erase"))
                    withContext(Dispatchers.IO) {
                        try { erase(bmp, s.strokes, api) }
                        catch (e: java.io.IOException) {
                            val f = phoneModel(e, store, loadEraser, onState)
                            onState(AiState.Run("erase", phone = true))
                            onePhoneEraser.withLock { erase(bmp, s.strokes, phoneEraser(f)) }
                        }
                    }
                }
                is AiStep.Sky -> {
                    val f = store.get("sky") { onState(AiState.Load("sky", it)) }
                    onState(AiState.Run("sky"))
                    if (!withContext(Dispatchers.Default) { sky(bmp, s, f) }) onState(AiState.Missing("Kein Himmel gefunden"))
                }
                is AiStep.Blur -> { onState(AiState.Run("blur")); person()?.let { withContext(Dispatchers.Default) { blur(bmp, s.amount, it) } } }
                is AiStep.Light -> { onState(AiState.Run("light")); person()?.let { withContext(Dispatchers.Default) { light(bmp, s, it) } } }
            }
        }
        bmp
    } finally { slow.cancel() }
}
