package net.bcc.app

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyRetryTest {
    @Test
    fun waitGrowsAndStopsAtThirtySeconds() {
        assertEquals(listOf(2000L, 4000L, 8000L, 16000L, 30000L, 30000L), (0..5).map { keyRetryWait(it) })
    }

    @Test
    fun onlyErrorIsRetried() {
        assertEquals(true, keyRetryNeeded(BccKeys.State.ERROR))
        for (s in listOf(BccKeys.State.OFF, BccKeys.State.LOADING, BccKeys.State.READY, BccKeys.State.LOCKED))
            assertEquals(false, keyRetryNeeded(s))
    }
}
