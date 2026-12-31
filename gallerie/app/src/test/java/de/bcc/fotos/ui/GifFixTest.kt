package de.bcc.fotos.ui

import de.bcc.fotos.e2e.flattenOnWhite
import org.junit.Assert.assertEquals
import org.junit.Test

class GifFixTest {
    /** Durchsichtige Stellen werden in der JPG-Vorschau weiß statt schwarz. */
    @Test fun transparentBecomesWhite() = assertEquals(0xFFFFFFFF.toInt(), flattenOnWhite(0x00000000))

    @Test fun opaqueStaysTheSame() = assertEquals(0xFFDC2828.toInt(), flattenOnWhite(0xFFDC2828.toInt()))

    @Test fun halfTransparentRedIsPink() = assertEquals(0xFFFF7F7F.toInt(), flattenOnWhite(0x80FF0000.toInt()))

    /** Große Ansicht (Original, evtl. bewegtes GIF) ohne Überblenden – wie in 1.0.27; Raster-Vorschauen blenden weich. */
    @Test fun noCrossfadeForFullView() {
        assertEquals(0, thumbCrossfade(2048, smaller = false, motion = true))
        assertEquals(180, thumbCrossfade(256, smaller = false, motion = true))
        assertEquals(180, thumbCrossfade(1024, smaller = false, motion = true))
        assertEquals(0, thumbCrossfade(256, smaller = false, motion = false))
        // die kleinere Fassung steht schon da: scharf werden ohne Aufblinken
        assertEquals(0, thumbCrossfade(1024, smaller = true, motion = true))
    }
}
