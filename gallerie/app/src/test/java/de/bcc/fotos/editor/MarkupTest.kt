package de.bcc.fotos.editor

import org.junit.Assert.assertEquals
import org.junit.Test

/** "Markieren": which text a tap hits (same box as markup.ts hitText on the website). Drawing itself is checked on the emulator. */
class MarkupTest {
    private fun text(x: Float, y: Float, s: String, size: Float = 20f) = MarkOp.Text(0, size, x, y, s)

    @Test fun hitTextFindsTopmostTextUnderPoint() {
        val ops = listOf(text(100f, 100f, "abcd"), MarkOp.Line(0, 1f, 2f, floatArrayOf(100f, 100f)), text(105f, 100f, "x"))
        assertEquals(2, hitText(ops, 106f, 101f))
        assertEquals(0, hitText(ops, 80f, 100f))        // "abcd" is about 4 x 0.6 x 20 = 48 wide
        assertEquals(-1, hitText(ops, 100f, 130f))
    }

    @Test fun hitTextOnlyLinesGivesNothing() {
        assertEquals(-1, hitText(listOf(MarkOp.Line(0, 1f, 9f, floatArrayOf(5f, 5f))), 5f, 5f))
    }
}
