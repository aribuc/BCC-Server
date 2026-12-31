package de.bccfamilie.kalender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class MonthLayoutTest {
    private val z = ZoneId.of("Europe/Berlin")
    private val mon = LocalDate.of(2026, 11, 23)
    private fun ms(d: LocalDate, h: Int = 0) = d.atStartOfDay(z).toInstant().toEpochMilli() + h * 3_600_000L
    private fun inst(id: String, from: LocalDate, toExcl: LocalDate, allDay: Boolean = true): Inst {
        val ev = Ev(id = id, calendar = "c", title = id, allDay = allDay, start = 0, end = 0, tz = z.id)
        return Inst(ev, ms(from), ms(toExcl), ms(from))
    }

    @Test fun multiDayIsOneBarAndGoesFirst() {
        val single = inst("a", mon.plusDays(1), mon.plusDays(2))
        val trip = inst("urlaub", mon.plusDays(1), mon.plusDays(5))   // Tue..Fri
        val segs = MonthLayout.week(listOf(single, trip), mon, (0..6).toList(), z)
        val t = segs.first { it.i.ev.id == "urlaub" }
        assertEquals(1, t.from); assertEquals(4, t.to); assertEquals(0, t.lane)
        assertEquals(1, segs.first { it.i.ev.id == "a" }.lane)
    }

    @Test fun barContinuesIntoNextWeek() {
        val trip = inst("x", mon.plusDays(5), mon.plusDays(9))   // Sat..Tue next week
        val w1 = MonthLayout.week(listOf(trip), mon, (0..6).toList(), z).single()
        assertEquals(5, w1.from); assertEquals(6, w1.to); assertTrue(w1.contRight)
        val w2 = MonthLayout.week(listOf(trip), mon.plusWeeks(1), (0..6).toList(), z).single()
        assertEquals(0, w2.from); assertEquals(1, w2.to); assertTrue(w2.contLeft)
    }

    @Test fun hiddenWeekendAndOverflow() {
        val trip = inst("x", mon.plusDays(4), mon.plusDays(8))   // Fri..Mon
        val w = MonthLayout.week(listOf(trip), mon, (0..4).toList(), z).single()
        assertEquals(4, w.from); assertEquals(4, w.to); assertTrue(w.contRight)
        val many = (1..4).map { inst("e$it", mon, mon.plusDays(1)) }
        val (shown, hidden) = MonthLayout.fit(MonthLayout.week(many, mon, (0..6).toList(), z), 7, 3)
        assertEquals(2, shown.size); assertEquals(2, hidden[0])
    }
}
