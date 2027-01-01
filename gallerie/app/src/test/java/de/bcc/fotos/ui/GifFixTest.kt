package de.bcc.fotos.ui

import de.bcc.fotos.e2e.flattenOnWhite
import org.junit.Assert.assertEquals
import org.junit.Test

class GifFixTest {
    /** Transparent places turn white instead of black in the JPG preview. */
    @Test fun transparentBecomesWhite() = assertEquals(0xFFFFFFFF.toInt(), flattenOnWhite(0x00000000))

    @Test fun opaqueStaysTheSame() = assertEquals(0xFFDC2828.toInt(), flattenOnWhite(0xFFDC2828.toInt()))

    @Test fun halfTransparentRedIsPink() = assertEquals(0xFFFF7F7F.toInt(), flattenOnWhite(0x80FF0000.toInt()))

    /** Large view (original, maybe an animated GIF) without cross-fading – as in 1.0.27; grid previews fade softly. */
    @Test fun noCrossfadeForFullView() {
        assertEquals(0, thumbCrossfade(2048, smaller = false, motion = true))
        assertEquals(180, thumbCrossfade(256, smaller = false, motion = true))
        assertEquals(180, thumbCrossfade(1024, smaller = false, motion = true))
        assertEquals(0, thumbCrossfade(256, smaller = false, motion = false))
        // the smaller version is already there: become sharp without a flash
        assertEquals(0, thumbCrossfade(1024, smaller = true, motion = true))
    }
}
