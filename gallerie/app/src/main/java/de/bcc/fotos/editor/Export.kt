package de.bcc.fotos.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/** Larger sources are decoded smaller (memory): 25 megapixels is about 100 MB per picture in RAM. */
private const val MAX_PIXELS = 25_000_000L

/** Power-of-two sample size so the decoded picture fits the GPU and the memory cap. */
internal fun sampleFor(w: Int, h: Int, maxTexture: Int): Int {
    var s = 1
    while (w / s > maxTexture || h / s > maxTexture || (w.toLong() / s) * (h.toLong() / s) > MAX_PIXELS) s *= 2
    return s
}

private fun decodeFor(src: ByteArray, maxTexture: Int): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(src, 0, src.size, bounds)
    if (bounds.outWidth <= 0) throw IllegalArgumentException("Bild lässt sich nicht lesen.")
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, maxTexture)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeByteArray(src, 0, src.size, opts) ?: throw IllegalArgumentException("Bild lässt sich nicht lesen.")
}

/** The GPU's largest texture side (a short-lived offscreen context). */
private fun maxTextureSize(): Int {
    val egl = OffscreenGl()
    try {
        val v = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, v, 0)
        return max(1024, v[0])
    } finally { egl.release() }
}

/**
 * Full-size edited JPEG (quality 92) of `src` with `r`: offscreen (EGL pbuffer + framebuffer), in tiles when larger
 * than the GPU allows. The original's EXIF goes over with orientation 1 and the new size. All in memory.
 * KI steps (`r.ai`) run first on the upright picture with models from `store`; `onAi` reports their progress.
 */
suspend fun exportJpeg(ctx: Context, src: ByteArray, r: Recipe, store: ModelStore? = null, onAi: (AiState) -> Unit = {}): ByteArray = withContext(Dispatchers.Default) {
    // KI before the GL part: it suspends (model download), and the GL context belongs to one thread
    var ready: Bitmap? = null
    if (r.ai.isNotEmpty()) {
        val s = store ?: throw IllegalStateException("KI-Modelle fehlen.")
        val bmp = decodeFor(src, maxTextureSize())
        val up = uprightBitmap(bmp, exifOrientation(src))
        if (up !== bmp) bmp.recycle()
        try { applyAi(up, r.ai, s, onState = onAi) } catch (e: Throwable) { up.recycle(); throw e }
        ready = up
    }
    val shaders = EditShaders.load(ctx)
    val egl = OffscreenGl()
    try {
        val prog = EditProgram(shaders)
        try {
            val bmp = ready ?: decodeFor(src, prog.maxTexture)
            val orientation = if (ready != null) 1 else exifOrientation(src)
            prog.setSource(bmp, orientation)
            val g = geometry(r, bmp.width, bmp.height, orientation)
            bmp.recycle()
            val out = drawToBitmap(prog, r, g)
            if (r.markup.isNotEmpty()) drawMarkup(Canvas(out), markupOps(r.markup, r.geo.crop, g.outW, g.outH))
            val bytes = ByteArrayOutputStream(src.size).use { o -> out.compress(Bitmap.CompressFormat.JPEG, 92, o); o.toByteArray() }
            out.recycle()
            copyExif(src, bytes, g.outW, g.outH)
        } finally { prog.release() }
    } finally { egl.release() }
}

/** Small edited previews of `small` (e.g. 160 px) for the suggestion and filter strips. */
suspend fun renderThumbs(ctx: Context, small: Bitmap, orientation: Int, recipes: List<Recipe>): List<Bitmap> = withContext(Dispatchers.Default) {
    val shaders = EditShaders.load(ctx)
    val egl = OffscreenGl()
    try {
        val prog = EditProgram(shaders)
        try {
            prog.setSource(small, orientation)
            recipes.map { r -> drawToBitmap(prog, r, geometry(r, small.width, small.height, orientation)) }
        } finally { prog.release() }
    } finally { egl.release() }
}

/** Export tiles at most this big: one 2048 x 2048 tile buffer is 16 MB (memory on mid-range phones). */
private const val EXPORT_TILE = 2048

/**
 * Draws the whole output of `r` into a new bitmap, in tiles (offscreen framebuffer). One read buffer and one tile bitmap
 * are reused for all tiles; GL rows start at the bottom, so each tile is drawn upside down onto the canvas.
 */
private fun drawToBitmap(prog: EditProgram, r: Recipe, g: Geometry): Bitmap {
    val out = Bitmap.createBitmap(g.outW, g.outH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val t = minOf(prog.maxTile, EXPORT_TILE)
    val bw = minOf(t, g.outW); val bh = minOf(t, g.outH)
    val fbo = IntArray(1); val tex = IntArray(1)
    GLES30.glGenFramebuffers(1, fbo, 0); GLES30.glGenTextures(1, tex, 0)
    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
    GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, bw, bh)
    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[0], 0)
    val raw = ByteBuffer.allocateDirect(bw * bh * 4).order(ByteOrder.nativeOrder())
    val tile = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    val srcRect = android.graphics.Rect()
    val dst = android.graphics.RectF()
    try {
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, bw)      // rows of the buffer are as wide as the tile bitmap
        var y = 0
        while (y < g.outH) {
            var x = 0
            while (x < g.outW) {
                val tw = minOf(t, g.outW - x); val th = minOf(t, g.outH - y)
                prog.pass(r, g.m, g.outW, g.outH, x, y, tw, th, 1f)
                raw.clear()
                GLES30.glReadPixels(0, 0, tw, th, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, raw)
                val err = GLES30.glGetError()
                if (err != GLES30.GL_NO_ERROR) throw IllegalStateException("Grafikfehler $err beim Speichern.")
                raw.position(0)
                tile.copyPixelsFromBuffer(raw)
                srcRect.set(0, 0, tw, th)
                dst.set(x.toFloat(), y.toFloat(), (x + tw).toFloat(), (y + th).toFloat())
                canvas.save()
                canvas.scale(1f, -1f, 0f, y + th / 2f)
                canvas.drawBitmap(tile, srcRect, dst, null)
                canvas.restore()
                x += t
            }
            y += t
        }
    } catch (e: Throwable) {
        out.recycle()
        throw e
    } finally {
        GLES30.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, 0)
        tile.recycle()
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0); GLES30.glDeleteTextures(1, tex, 0)
    }
    return out
}

/** A GLES 3.0 context without a window (1 x 1 pbuffer), current on the calling thread until release(). */
private class OffscreenGl {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: android.opengl.EGLSurface

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "EGL" }
        val cfg = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, attrs, 0, cfg, 0, 1, n, 0) && n[0] > 0) { "GLES 3 fehlt" }
        context = EGL14.eglCreateContext(display, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "GLES 3 fehlt" }
        surface = EGL14.eglCreatePbufferSurface(display, cfg[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL" }
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
    }
}
