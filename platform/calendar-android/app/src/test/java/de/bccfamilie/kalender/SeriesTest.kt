package de.bccfamilie.kalender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class SeriesTest {
    private val z = ZoneId.of("Europe/Berlin")
    private fun ms(d: LocalDate, h: Int) = d.atTime(LocalTime.of(h, 0)).atZone(z).toInstant().toEpochMilli()
    private val d0 = LocalDate.of(2026, 1, 5)
    // weekly on Monday, 10 times, 9-10 o'clock
    private val series = Ev(id = "s", calendar = "c", title = "Gymnastics", start = ms(d0, 9), end = ms(d0, 10), tz = z.id, rrule = "FREQ=WEEKLY;COUNT=10")
    private fun inst(events: List<Ev>) = Recurrence.instances(events, ms(d0, 0), ms(d0.plusYears(1), 0), z)

    @Test fun thisOnlyMakesOverride() {
        val i = inst(listOf(series))[3]
        val ch = Series.save(i, Series.draftOf(i, listOf(series)).copy(title = "Ausfall"), Scope.THIS, listOf(series))
        assertEquals(1, ch.size)
        val o = (ch[0] as Change.Put).ev
        assertEquals("s", o.parent); assertEquals(i.orig, o.orig); assertEquals(null, o.rrule)
        val all = inst(listOf(series, o))
        assertEquals(10, all.size)
        assertEquals("Ausfall", all[3].ev.title)
    }

    @Test fun followingSplitsSeries() {
        val i = inst(listOf(series))[4]
        val ch = Series.save(i, Series.draftOf(i, listOf(series)).copy(title = "Neu"), Scope.FOLLOWING, listOf(series))
        val evs = ch.filterIsInstance<Change.Put>().map { it.ev }
        val all = inst(evs)
        assertEquals(10, all.size)
        assertEquals(4, all.count { it.ev.title == "Gymnastics" })
        assertEquals(6, all.count { it.ev.title == "Neu" })
    }

    @Test fun deleteThisAddsExdate() {
        val i = inst(listOf(series))[2]
        val ch = Series.delete(i, Scope.THIS, listOf(series))
        val s2 = (ch.single() as Change.Put).ev
        assertTrue(i.orig in s2.exdates)
        assertEquals(9, inst(listOf(s2)).size)
    }

    @Test fun deleteFollowingEndsSeries() {
        val i = inst(listOf(series))[6]
        val s2 = (Series.delete(i, Scope.FOLLOWING, listOf(series)).first() as Change.Put).ev
        assertEquals(6, inst(listOf(s2)).size)
    }

    @Test fun allMovesTime() {
        val i = inst(listOf(series))[5]
        val d = Series.draftOf(i, listOf(series))
        val ch = Series.save(i, d.copy(start = d.start + 3_600_000, end = d.end + 3_600_000), Scope.ALL, listOf(series))
        val s2 = (ch.first() as Change.Put).ev
        assertEquals("s", s2.id)
        val first = inst(listOf(s2)).first()
        assertEquals(ms(d0, 10), first.start)
        assertEquals(10, inst(listOf(s2)).size)
    }
}
