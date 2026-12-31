package de.bcc.fotos.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/*
 * Draws "Markieren" (Stift, Textmarker, Text) from markupOps: the editor overlay and the saved JPEG use the same code.
 * Same look as bcc-platform/web/apps/nas/src/photos/editor/markup.ts (round ends, bold sans-serif, text centred on x/y).
 */
fun drawMarkup(canvas: Canvas, ops: List<MarkOp>) {
    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textAlign = Paint.Align.CENTER }
    for (o in ops) when (o) {
        is MarkOp.Line -> {
            if (o.pts.size < 2) continue
            line.color = o.color
            line.alpha = (o.alpha * 255).roundToInt()
            line.strokeWidth = o.width
            if (o.pts.size == 2) { canvas.drawPoint(o.pts[0], o.pts[1], line); continue }        // a tap = a dot
            val p = Path()
            p.moveTo(o.pts[0], o.pts[1])
            var i = 2
            while (i + 1 < o.pts.size) { p.lineTo(o.pts[i], o.pts[i + 1]); i += 2 }
            canvas.drawPath(p, line)
        }
        is MarkOp.Text -> {
            txt.color = o.color
            txt.textSize = o.size
            val fm = txt.fontMetrics
            canvas.drawText(o.text, o.x, o.y - (fm.ascent + fm.descent) / 2, txt)
        }
    }
}

/** Index of the topmost text whose box (about 0.6 x size per letter, 1.2 x size high) holds (x, y), or -1. */
fun hitText(ops: List<MarkOp>, x: Float, y: Float): Int {
    for (i in ops.indices.reversed()) {
        val o = ops[i] as? MarkOp.Text ?: continue
        val hw = max(o.size * 0.6f, o.text.length * o.size * 0.6f) / 2
        val hh = o.size * 0.6f
        if (abs(x - o.x) <= hw && abs(y - o.y) <= hh) return i
    }
    return -1
}
