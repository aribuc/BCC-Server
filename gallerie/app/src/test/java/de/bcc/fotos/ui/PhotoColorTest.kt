package de.bcc.fotos.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Same cases as web/packages/ui/src/photoColor.test.ts. */
class PhotoColorTest {
    private fun px(vararg runs: Pair<Int, Int>) = IntArray(runs.sumOf { it.first }).also { a ->
        var i = 0
        for ((n, rgb) in runs) repeat(n) { a[i++] = (0xFF shl 24) or rgb }
    }

    @Test fun ofRedPhotoIsMutedRed() {
        val (h, s, l) = PhotoColor.hsl(PhotoColor.of(px(100 to 0xFF0000)))
        assertTrue("$h $s $l", (h < 1 || h > 359) && s <= 0.451 && l in 0.349..0.601)
    }

    @Test fun ofIgnoresBlackAndWhite() {
        val c = PhotoColor.of(px(50 to 0x000000, 50 to 0xFFFFFF, 10 to 0x2E7D32))
        assertTrue(PhotoColor.hsl(c).toString(), abs(PhotoColor.hsl(c)[0] - 120) <= 15)
    }

    @Test fun ofGreyPhotoStaysGrey() = assertEquals(0.0, PhotoColor.hsl(PhotoColor.of(px(100 to 0x808080)))[1], 0.0)

    @Test fun ofEmptyIsWarmGrey() = assertEquals(0x8A7A6A, PhotoColor.of(IntArray(0)))

    @Test fun backdropDarkIsReadableWithWhite() {
        for (c in listOf(0xFF0000, 0xFFFF00, 0x0000FF, 0x808080)) assertTrue("%x".format(c), PhotoColor.contrast(PhotoColor.backdrop(c, true), 0xFFFFFF) >= 7.0)
    }

    @Test fun backdropLightIsReadableWithText() {
        for (c in listOf(0xFF0000, 0xFFFF00, 0x0000FF, 0x808080)) assertTrue("%x".format(c), PhotoColor.contrast(PhotoColor.backdrop(c, false), 0x2B2420) >= 7.0)
    }
}
