package de.bcc.fotos.ui

import de.bcc.fotos.data.Photo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Findings from the final review. */
class FixPassTest {
    @Test fun learnQueueTakesEachPhotoOnce() {
        val q = LearnQueue()
        assertTrue(q.claim("a"))
        assertFalse(q.claim("a"))
        q.done("a")
        assertTrue(q.claim("a"))
    }

    @Test fun podMemoKeepsTheChoiceForTheSameList() {
        val list = listOf(Photo("a", 1, "a.jpg", false))
        val day = LocalDate.of(2026, 12, 16)
        assertNull(PodMemo.peek(listOf(Photo("b", 1, "b.jpg", false)), day))
        PodMemo.keep(list, day, list[0])
        assertSame(list[0], PodMemo.peek(list, day))
        assertNull(PodMemo.peek(list, day.plusDays(1)))
    }

    @Test fun hopOnlyWhenSwitchedOnForTheSamePhoto() {
        assertTrue(shouldHop(prevKey = "a", prevOn = false, key = "a", on = true))
        assertFalse(shouldHop(prevKey = "a", prevOn = true, key = "b", on = true))   // paging onto a favourite
        assertFalse(shouldHop(prevKey = "a", prevOn = true, key = "a", on = false))
        assertFalse(shouldHop(prevKey = null, prevOn = false, key = "a", on = true))  // first show
    }
}
