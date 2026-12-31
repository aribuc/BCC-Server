package de.bcc.fotos.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class ExportTest {
    @Test fun sampleKeepsNormalPhotosFullSize() {
        assertEquals(1, sampleFor(4000, 3000, 16384))      // 12 MP
        assertEquals(2, sampleFor(8160, 6120, 16384))      // 50 MP -> 12.5 MP
        assertEquals(2, sampleFor(6000, 4000, 4096))       // GPU limit
        assertEquals(1, sampleFor(1, 1, 4096))
    }
}
