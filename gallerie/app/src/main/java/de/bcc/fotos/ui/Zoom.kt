package de.bcc.fotos.ui

/*
 * Zoom in the editor and in the viewer: the picture box (w x h px) is drawn with translate(x, y) then scale(s), origin top left.
 * Same math as bcc-platform/web/apps/nas/src/photos/editor/zoom.ts.
 */
const val ZOOM_MAX = 8f

data class ZoomView(val s: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    /** Zoom by `factor` around (px, py) of the box; that point stays under the fingers. */
    fun zoomAt(factor: Float, px: Float, py: Float, w: Float, h: Float): ZoomView {
        val ns = (s * factor).coerceIn(1f, ZOOM_MAX)
        val u = (px - x) / s; val q = (py - y) / s
        return fit(ns, px - u * ns, py - q * ns, w, h)
    }

    /** Move the zoomed picture by (dx, dy) box pixels. */
    fun pan(dx: Float, dy: Float, w: Float, h: Float): ZoomView = fit(s, x + dx, y + dy, w, h)

    /** On the way to [to], t = 0..1. All three run evenly, so a point that both views show at the same place stays there. */
    fun towards(to: ZoomView, t: Float) = ZoomView(s + (to.s - s) * t, x + (to.x - x) * t, y + (to.y - y) * t)

    /** A point of the box -> position in the picture box without zoom (0..1). */
    fun toImage(px: Float, py: Float, w: Float, h: Float): FloatArray = floatArrayOf((px - x) / s / w, (py - y) / s / h)

    /** A point of the box -> the same point of the unzoomed box (pixels). */
    fun unzoom(px: Float, py: Float): Pair<Float, Float> = (px - x) / s to (py - y) / s

    private companion object {
        /** The picture always covers its box: no empty edge when zoomed in. */
        fun fit(s: Float, x: Float, y: Float, w: Float, h: Float) =
            ZoomView(s, x.coerceIn(w - w * s, 0f) + 0f, y.coerceIn(h - h * s, 0f) + 0f)
    }
}
