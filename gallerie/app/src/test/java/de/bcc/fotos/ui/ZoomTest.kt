package de.bcc.fotos.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Same checks as bcc-platform/web/apps/nas/src/photos/editor/zoom.test.ts. */
class ZoomTest {
    private val one = ZoomView()

    @Test fun zoomKeepsPointUnderCursor() {
        val v = one.zoomAt(2f, 100f, 100f, 400f, 400f)
        assertEquals(ZoomView(2f, -100f, -100f), v)
        assertEquals(listOf(0.25f, 0.25f), v.toImage(100f, 100f, 400f, 400f).toList())
    }

    @Test fun zoomClamps() {
        assertEquals(ZOOM_MAX, one.zoomAt(100f, 200f, 200f, 400f, 400f).s)
        assertEquals(8f, ZOOM_MAX)
        assertEquals(one, one.zoomAt(4f, 300f, 300f, 400f, 400f).zoomAt(0.01f, 10f, 10f, 400f, 400f))
    }

    @Test fun toImageAtOneIsPlain() {
        assertEquals(listOf(0.5f, 0.25f), one.toImage(200f, 100f, 400f, 400f).toList())
    }

    @Test fun panStaysInsideThePicture() {
        val v = one.zoomAt(2f, 0f, 0f, 400f, 300f)
        assertEquals(ZoomView(2f, 0f, 0f), v.pan(50f, 50f, 400f, 300f))
        assertEquals(ZoomView(2f, -400f, -300f), v.pan(-1000f, -1000f, 400f, 300f))
        assertEquals(one, one.pan(-30f, 0f, 400f, 300f))
    }

    @Test
    fun theTappedPointStaysWhileGliding() {
        val to = ZoomView().zoomAt(2.5f, 300f, 200f, 1000f, 750f)
        val start = ZoomView().toImage(300f, 200f, 1000f, 750f)
        for (t in listOf(0f, 0.2f, 0.5f, 1f)) {
            val now = ZoomView().towards(to, t).toImage(300f, 200f, 1000f, 750f)
            assertEquals(start[0], now[0], 1e-4f); assertEquals(start[1], now[1], 1e-4f)
        }
        assertEquals(to, ZoomView().towards(to, 1f))
    }

    @Test
    fun whereThePictureLies() {
        val wide = picture(androidx.compose.ui.unit.IntSize(1080, 2400), 1.5f)
        assertEquals(0f, wide.left, 0.01f); assertEquals(840f, wide.top, 0.01f); assertEquals(720f, wide.height, 0.01f)
        val tall = picture(androidx.compose.ui.unit.IntSize(1080, 2400), 0.25f)
        assertEquals(240f, tall.left, 0.01f); assertEquals(600f, tall.width, 0.01f)
        assertEquals(1080f, picture(androidx.compose.ui.unit.IntSize(1080, 2400), 0f).width, 0.01f)
    }
}
