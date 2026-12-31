package de.bcc.fotos.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionPrefsTest {
    @Test fun offWhenAnimationsRemoved() = assertFalse(motionOn(0f))
    @Test fun onNormally() = assertTrue(motionOn(1f))
    @Test fun onWhenSlower() = assertTrue(motionOn(0.5f))
}
