package de.bcc.fotos.ui

import androidx.compose.ui.graphics.Color
import de.bcc.fotos.data.NasMedia
import org.junit.Assert.assertEquals
import org.junit.Test

class TileColorTest {
    private val fallback = Color(0xFFEDE5DA)

    @Test fun storedColourWins() =
        assertEquals(Color(0xFF336699).copy(alpha = 0.55f), tileColor(NasMedia(color = 0x336699), 0x112233, fallback))

    @Test fun cachedColourWhenNoneStored() =
        assertEquals(Color(0xFF112233).copy(alpha = 0.55f), tileColor(NasMedia(), 0x112233, fallback))

    @Test fun fallbackWithoutColour() {
        assertEquals(fallback, tileColor(NasMedia(), null, fallback))
        assertEquals(fallback, tileColor(null, null, fallback))
    }
}
