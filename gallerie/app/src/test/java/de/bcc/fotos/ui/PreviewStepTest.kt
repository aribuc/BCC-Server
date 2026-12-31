package de.bcc.fotos.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** The video editor's preview: quiet while saving, stays paused when the person paused it, loops only while playing. */
class PreviewStepTest {
    private val trim = listOf(2.0, 6.0)

    @Test fun playsInsideTheTrim() = assertEquals(PreviewStep.PLAY, previewStep(3.0, trim, ended = false, playing = true, busy = false))

    @Test fun startsOverAtTheEndWhilePlaying() {
        assertEquals(PreviewStep.RESTART, previewStep(5.99, trim, ended = false, playing = true, busy = false))
        assertEquals(PreviewStep.RESTART, previewStep(3.0, trim, ended = true, playing = true, busy = false))
    }

    @Test fun pausedStaysPausedEvenAtTheEnd() =
        assertEquals(PreviewStep.PAUSE, previewStep(5.99, trim, ended = false, playing = false, busy = false))

    @Test fun quietWhileSaving() = assertEquals(PreviewStep.PAUSE, previewStep(3.0, trim, ended = false, playing = true, busy = true))
}
