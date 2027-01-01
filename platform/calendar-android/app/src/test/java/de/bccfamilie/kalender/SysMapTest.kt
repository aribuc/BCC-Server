package de.bccfamilie.kalender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class SysMapTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun ms(s: String) = LocalDateTime.parse(s).atZone(berlin).toInstant().toEpochMilli()

    @Test fun timedSingleRoundTrip() {
        val ev = Ev("a", "c", "Fahrstunde", "Mit Herrn X", "Hauptstr. 1", start = ms("2026-12-01T16:00"), end = ms("2026-12-01T17:30"), tz = "Europe/Berlin")
        val r = SysMap.toSys(ev)
        assertEquals(ev.end, r.dtend); assertNull(r.duration); assertNull(r.rrule)
        val back = SysMap.fromSys(r, "c", ev, "x")
        assertEquals(ev.copy(created = 0), back.copy(created = 0))
    }

    @Test fun allDayMultiDay() {
        val d = LocalDate.of(2026, 12, 24).toEpochDay()
        val ev = Ev("a", "c", "Ferien", allDay = true, start = d, end = d + 3, tz = "Europe/Berlin")
        val r = SysMap.toSys(ev)
        assertEquals("UTC", r.tz); assertEquals(d * 86_400_000L, r.dtstart); assertEquals((d + 3) * 86_400_000L, r.dtend)
        val back = SysMap.fromSys(r, "c", ev, "x")
        assertEquals(d, back.start); assertEquals(d + 3, back.end); assertEquals(true, back.allDay)
    }

    @Test fun recurringUsesDurationAndUtcUntil() {
        val ev = Ev("a", "c", "Theory lesson", start = ms("2026-12-01T18:00"), end = ms("2026-12-01T19:30"), tz = "Europe/Berlin",
            rrule = "FREQ=WEEKLY;UNTIL=20261222", exdates = listOf(ms("2026-12-08T18:00")))
        val r = SysMap.toSys(ev)
        assertNull(r.dtend); assertEquals("P5400S", r.duration)
        assertEquals("FREQ=WEEKLY;UNTIL=20261222T225959Z", r.rrule)
        assertEquals("20261208T170000Z", r.exdate)
        val back = SysMap.fromSys(r, "c", ev, "x")
        assertEquals("FREQ=WEEKLY;UNTIL=20261222", back.rrule)
        assertEquals(ev.exdates, back.exdates); assertEquals(ev.end, back.end)
    }

    @Test fun foreignRowGetsNewIdAndDefaults() {
        // how another app typically writes: DTSTART/DTEND, its own zone, no _SYNC_ID
        val r = SysRow("Fahrstunde", "", "", false, ms("2026-12-03T15:00"), ms("2026-12-03T16:30"), null, "Europe/Berlin",
            null, null, null, null, false, null)
        val ev = SysMap.fromSys(r, "cal1", null, "new1") { listOf(30) }
        assertEquals("new1", ev.id); assertEquals("cal1", ev.calendar); assertEquals(listOf(30), ev.reminders)
        assertEquals(ms("2026-12-03T16:30"), ev.end)
    }

    @Test fun durations() {
        assertEquals(3_600_000L, SysMap.durationMs("PT1H"))
        assertEquals(86_400_000L, SysMap.durationMs("P1D"))
        assertEquals(5_400_000L, SysMap.durationMs("P5400S"))
        assertEquals(7 * 86_400_000L, SysMap.durationMs("P1W"))
        assertNull(SysMap.durationMs("bogus"))
    }

    @Test fun hashChangesWithContent() {
        val ev = Ev("a", "c", "A", start = 0, end = 1000)
        assertEquals(SysMap.toSys(ev).hash("c"), SysMap.toSys(ev.copy(reminders = listOf(5))).hash("c"))
        assert(SysMap.toSys(ev).hash("c") != SysMap.toSys(ev.copy(title = "B")).hash("c"))
    }
}
