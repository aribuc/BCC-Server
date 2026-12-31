package de.bcc.fotos.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastTest {
    private fun rgb(c: Color) = c.toArgb() and 0xFFFFFF

    @Test fun mainTextReadable() {
        for ((name, s) in listOf("hell" to BccLight, "dunkel" to BccDark)) {
            for ((fg, bg) in listOf(s.onSurface to s.surface, s.onPrimary to s.primary, s.onSurfaceVariant to s.surface,
                s.onPrimaryContainer to s.primaryContainer, s.onSecondaryContainer to s.secondaryContainer,
                s.onSecondary to s.secondary, s.primary to s.surface, s.onSurfaceVariant to s.surfaceContainerHighest)) {
                val c = PhotoColor.contrast(rgb(fg), rgb(bg))
                assertTrue("$name ${"%x".format(rgb(fg))}/${"%x".format(rgb(bg))}: $c", c >= 4.5)
            }
        }
    }

    @Test fun inverseRolesAreVioletAndReadable() {
        for (s in listOf(BccLight, BccDark)) {
            assertTrue(PhotoColor.contrast(rgb(s.inverseOnSurface), rgb(s.inverseSurface)) >= 4.5)
            assertTrue(PhotoColor.contrast(rgb(s.inversePrimary), rgb(s.inverseSurface)) >= 4.5)
            // das Violett von BCC, nicht die Material-Grundfarben
            val h = PhotoColor.hsl(rgb(s.inversePrimary))[0]
            assertTrue("inversePrimary hue $h", h in 245.0..270.0)
        }
    }

    @Test fun accentIsBccViolet() = assertEquals(0x6231DD, rgb(BccLight.primary))
}
