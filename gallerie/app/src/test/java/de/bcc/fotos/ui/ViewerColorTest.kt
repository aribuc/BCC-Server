package de.bcc.fotos.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class ViewerColorTest {
    @Test fun blackWithoutColour() = assertEquals(Color.Black, viewerBackground(null))

    @Test fun backdropUsedWhenKnown() =
        assertEquals(Color(0xFF000000.toInt() or PhotoColor.backdrop(0x336699, true)), viewerBackground(0x336699))
}
