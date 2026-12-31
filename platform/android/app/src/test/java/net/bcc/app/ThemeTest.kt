package net.bcc.app

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BCC colors (docs/design.md): readable in light and dark, and really the BCC violet. */
class ThemeTest {
    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance() + 0.05, b.luminance() + 0.05).sortedDescending()
        return hi / lo
    }

    private fun pairs(s: ColorScheme) = listOf(
        s.onSurface to s.surface, s.onSurface to s.surfaceContainerHighest, s.onSurfaceVariant to s.surface,
        s.onSurfaceVariant to s.surfaceContainerHighest, s.primary to s.surface, s.primary to s.surfaceContainerHigh,
        s.onPrimary to s.primary, s.onPrimaryContainer to s.primaryContainer, s.onSecondary to s.secondary,
        s.onSecondaryContainer to s.secondaryContainer, s.onTertiary to s.tertiary, s.onTertiaryContainer to s.tertiaryContainer,
        s.error to s.surface, s.onError to s.error, s.onErrorContainer to s.errorContainer,
        s.inverseOnSurface to s.inverseSurface, s.inversePrimary to s.inverseSurface,
    )

    @Test fun textIsReadable() {
        for ((name, s) in listOf("light" to BccLight, "dark" to BccDark)) pairs(s).forEachIndexed { i, (fg, bg) ->
            val c = contrast(fg, bg)
            assertTrue("$name pair $i: $c", c >= 4.5)
        }
    }

    @Test fun accentIsBccViolet() {
        assertEquals(Color(0xFF6231DD), BccLight.primary)
        assertEquals(Color(0xFFCDBBFF), BccDark.primary)
    }
}
