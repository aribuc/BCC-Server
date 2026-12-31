package de.bcc.fotos.editor

import androidx.media3.effect.Presentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEffectsTest {
    @Test fun nothingChangedOnlyFixesTheSize() {
        val fx = videoEffects(VideoRecipe(), 1920, 1080)
        assertEquals(1, fx.size)
        assertTrue(fx[0] is Presentation)
    }
    // Drehen/Zuschneiden brauchen android.graphics.Matrix: im Emulator geprüft (Task 6).
}
