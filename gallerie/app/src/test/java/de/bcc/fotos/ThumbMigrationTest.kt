package de.bcc.fotos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbMigrationTest {
    @Test fun clears_once_and_marks_afterwards() {
        var cleared = 0
        var marked = false
        assertTrue(ThumbCache.migrate(false, { cleared++ }, { marked = true }))
        assertEquals(1, cleared)
        assertTrue(marked)
        marked = false
        assertFalse(ThumbCache.migrate(true, { cleared++ }, { marked = true }))
        assertEquals(1, cleared)
        assertFalse(marked)
    }

    @Test fun a_failed_clear_is_not_marked_so_it_retries() {
        var marked = false
        assertFalse(ThumbCache.migrate(false, { throw IllegalStateException("disk") }, { marked = true }))
        assertFalse(marked)
    }
}
