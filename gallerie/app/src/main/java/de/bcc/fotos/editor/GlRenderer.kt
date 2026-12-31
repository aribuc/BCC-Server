package de.bcc.fotos.editor

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The shared shaders (assets/editor, copied from the website by tools/port-editor.py). */
object EditShaders {
    @Volatile private var cached: Pair<String, String>? = null
    fun load(ctx: Context): Pair<String, String> = cached ?: run {
        fun read(n: String) = ctx.assets.open("editor/$n").use { it.readBytes().toString(Charsets.UTF_8) }
        (read("edit.vert.glsl") to read("edit.frag.glsl")).also { cached = it }
    }
}

/**
 * One recipe pass on the current GLES 3.0 context (same uniforms as the website's render.ts).
 * Must be created, used and released on the thread that owns the context.
 */
class EditProgram(shaders: Pair<String, String>) {
    private val prog: Int
    private val u = HashMap<String, Int>()
    private val tex = IntArray(2)       // source, LUT
    private val vao = IntArray(1)
    var srcW = 0; private set
    var srcH = 0; private set
    var orientation = 1; private set
    val maxTile: Int
    val maxTexture: Int

    init {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("shader: " + GLES30.glGetShaderInfoLog(s))
            return s
        }
        prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, compile(GLES30.GL_VERTEX_SHADER, shaders.first))
        GLES30.glAttachShader(prog, compile(GLES30.GL_FRAGMENT_SHADER, shaders.second))
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("program: " + GLES30.glGetProgramInfoLog(prog))
        for (n in listOf("uSrc", "uLut", "uM", "uColor", "uColorOff", "uFx", "uFx2", "uTexel", "uTile", "uTileH")) u[n] = GLES30.glGetUniformLocation(prog, n)
        GLES30.glGenTextures(2, tex, 0)
        GLES30.glGenVertexArrays(1, vao, 0)       // gl_VertexID only, but GLES wants a bound VAO
        val vp = IntArray(2); GLES30.glGetIntegerv(GLES30.GL_MAX_VIEWPORT_DIMS, vp, 0)
        val rb = IntArray(1); GLES30.glGetIntegerv(GLES30.GL_MAX_RENDERBUFFER_SIZE, rb, 0)
        val mt = IntArray(1); GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, mt, 0)
        maxTexture = mt[0]
        maxTile = minOf(4096, vp[0], vp[1], rb[0], mt[0])
    }

    /** Picture as stored (not turned); `orientation` = its EXIF value, applied by the geometry. */
    fun setSource(bmp: Bitmap, orientation: Int) {
        srcW = bmp.width; srcH = bmp.height; this.orientation = orientation
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    /** Draws output pixels (x, y, tw, th) of an outW x outH result into the bound framebuffer at (0, 0). */
    fun pass(r: Recipe, m: FloatArray, outW: Int, outH: Int, x: Int, y: Int, tw: Int, th: Int, texelScale: Float) {
        GLES30.glViewport(0, 0, tw, th)
        GLES30.glUseProgram(prog)
        GLES30.glBindVertexArray(vao[0])
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glUniform1i(u["uSrc"]!!, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[1])
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        val lut = ByteBuffer.allocateDirect(256).put(toneLut(r)).also { it.position(0) }
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, 256, 1, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, lut)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glUniform1i(u["uLut"]!!, 1)
        GLES30.glUniformMatrix3fv(u["uM"]!!, 1, true, m, 0)         // row-major, like the website
        val cm = colorMatrix(r)
        val mat = FloatArray(16)
        for (i in 0 until 4) for (j in 0 until 4) mat[j * 4 + i] = cm[i * 5 + j]
        GLES30.glUniformMatrix4fv(u["uColor"]!!, 1, false, mat, 0)
        GLES30.glUniform4f(u["uColorOff"]!!, cm[4], cm[9], cm[14], cm[19])
        val e = effects(r)
        GLES30.glUniform4f(u["uFx"]!!, e.shadows, e.highlights, e.pop, e.vignette)
        GLES30.glUniform4f(u["uFx2"]!!, e.sharpen, e.denoise, e.skin, e.blue)
        GLES30.glUniform2f(u["uTexel"]!!, texelScale / srcW, texelScale / srcH)
        GLES30.glUniform4f(u["uTile"]!!, x.toFloat(), y.toFloat(), outW.toFloat(), outH.toFloat())
        GLES30.glUniform1f(u["uTileH"]!!, th.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    fun release() {
        GLES30.glDeleteTextures(2, tex, 0)
        GLES30.glDeleteVertexArrays(1, vao, 0)
        GLES30.glDeleteProgram(prog)
    }
}

/** Histogram of a picture (scaled to at most 256 px), for "Verbessern" and the suggestions. */
fun histogramOf(bmp: Bitmap): Hist {
    val s = min(1f, 256f / max(bmp.width, bmp.height))
    val w = max(1, (bmp.width * s).roundToInt()); val h = max(1, (bmp.height * s).roundToInt())
    val small = if (w == bmp.width && h == bmp.height) bmp else Bitmap.createScaledBitmap(bmp, w, h, true)
    val px = IntArray(w * h)
    small.getPixels(px, 0, w, 0, 0, w, h)
    if (small !== bmp) small.recycle()
    val r = IntArray(256); val g = IntArray(256); val b = IntArray(256); val l = IntArray(256)
    for (c in px) {
        val cr = (c shr 16) and 255; val cg = (c shr 8) and 255; val cb = c and 255
        r[cr]++; g[cg]++; b[cb]++
        l[Math.floor(0.2126 * cr + 0.7152 * cg + 0.0722 * cb + 0.5).toInt()]++
    }
    return Hist(r, g, b, l)
}

/**
 * Live preview in a GLSurfaceView (GLES 3.0, render when dirty). The view should have the output's aspect ratio
 * (outputSize()); the picture fills the whole surface.
 */
class GlRenderer(private val ctx: Context, val view: GLSurfaceView) : GLSurfaceView.Renderer {
    private var prog: EditProgram? = null
    private var pending: Bitmap? = null
    /** Kept so a new GL context (after the app was in the background) gets the picture again. */
    @Volatile private var source: Bitmap? = null
    private var hist: Hist? = null
    private var w = 1
    private var h = 1
    @Volatile private var srcSize: Triple<Int, Int, Int>? = null
    @Volatile var recipe: Recipe = Recipe.parse(null)
        set(v) { field = v; view.requestRender() }
    /** Zoom of the editor view (box pixels = surface pixels). */
    @Volatile var zoom: de.bcc.fotos.ui.ZoomView = de.bcc.fotos.ui.ZoomView()
        set(v) { field = v; view.requestRender() }

    /** Picture to edit, as stored, with its EXIF orientation (keep it small: about the screen size). */
    fun setSource(bmp: Bitmap, orientation: Int) {
        hist = histogramOf(bmp)
        srcSize = Triple(bmp.width, bmp.height, orientation)
        source = bmp
        view.queueEvent { pending = bmp; view.requestRender() }
    }

    fun histogram(): Hist = hist ?: Hist(IntArray(256), IntArray(256), IntArray(256), IntArray(256))

    /** Output size of a recipe for the current picture (for the view's aspect ratio), null before setSource. */
    fun outputSize(r: Recipe = recipe): Pair<Int, Int>? = srcSize?.let { (sw, sh, o) -> geometry(r, sw, sh, o).let { it.outW to it.outH } }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // a new context has lost all textures: load the picture again
        prog = EditProgram(EditShaders.load(ctx))
        pending = source
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { w = max(1, width); h = max(1, height) }

    override fun onDrawFrame(gl: GL10?) {
        val p = prog ?: return
        pending?.let { p.setSource(it, srcSize?.third ?: 1); pending = null }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glClearColor(0.067f, 0.067f, 0.067f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (p.srcW == 0) return
        val r = recipe
        val g = geometry(r, p.srcW, p.srcH, p.orientation)
        // zoomed: the screen shows one tile of a bigger output (zw x zh), starting at (-x, -y)
        val z = zoom
        val zw = (w * z.s).roundToInt(); val zh = (h * z.s).roundToInt()
        p.pass(r, g.m, zw, zh, (-z.x).roundToInt(), (-z.y).roundToInt(), w, h, max(1f, g.outW.toFloat() / zw))
    }

    /** Call when the view goes away (on the GL thread). */
    fun release() { view.queueEvent { prog?.release(); prog = null } }
}
