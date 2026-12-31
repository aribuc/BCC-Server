package de.bccfamilie.kalender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class CryptoTest {
    @Test fun sealOpenAndTamper() {
        val k = Crypto.newKey()
        val s = Crypto.seal(k, "Zahnarzt".toByteArray(), "ev:c:1")
        assertEquals("Zahnarzt", String(Crypto.open(k, s, "ev:c:1")))
        try { Crypto.open(k, s, "ev:c:2"); fail("aad must bind") } catch (_: Exception) {}
        try { Crypto.open(Crypto.newKey(), s, "ev:c:1"); fail("wrong key") } catch (_: Exception) {}
    }

    @Test fun pbkdf2MatchesRfc() {
        // RFC 7914 / known PBKDF2-HMAC-SHA256 vector: P="password", S="salt", c=1, dkLen=32
        val out = Crypto.pbkdf2("password", "salt".toByteArray(), 1)
        assertEquals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b", out.joinToString("") { "%02x".format(it) })
        val out2 = Crypto.pbkdf2("password", "salt".toByteArray(), 4096)
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a", out2.joinToString("") { "%02x".format(it) })
    }

    @Test fun eciesWrapForMember() {
        val ben = Crypto.newKeyPair()
        val ck = Crypto.newKey()
        val pubRaw = Crypto.rawPublic(ben.public)
        assertEquals(65, pubRaw.size)
        val w = Crypto.wrapFor(Crypto.publicFromRaw(pubRaw), ck, "ck:cal1")
        assertTrue(Crypto.unwrap(ben.private, w, "ck:cal1").contentEquals(ck))
        try { Crypto.unwrap(Crypto.newKeyPair().private, w, "ck:cal1"); fail("other person") } catch (_: Exception) {}
    }

    @Test fun keyBundleUnlockAndRewrap() {
        val code = Crypto.newRecoveryCode()
        assertTrue(Crypto.validCode(code))
        val (b, id) = Keys.create("Sommer2026!", code)
        assertTrue(Keys.unlockWithPassword(b, "Sommer2026!").mk.contentEquals(id.mk))
        try { Keys.unlockWithPassword(b, "falsch"); fail("wrong password") } catch (_: Exception) {}
        val typed = Crypto.normalizeCode(Crypto.formatCode(code).lowercase())
        assertTrue(Keys.unlockWithCode(b, typed).priv.encoded.contentEquals(id.priv.encoded))
        val (pw, rc, kdf) = Keys.rewrap(b, id.mk, "Neues-Passwort", null)
        assertNull(rc)
        val nb = b.copy(mkPw = pw!!, kdf = kdf)
        assertTrue(Keys.unlockWithPassword(nb, "Neues-Passwort").mk.contentEquals(id.mk))
        assertTrue(Keys.unlockWithCode(nb, code).mk.contentEquals(id.mk))     // code still works
    }
}

class RecurrenceTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun ms(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0) = LocalDateTime.of(y, m, d, h, min).atZone(berlin).toInstant().toEpochMilli()
    private fun ev(start: Long, end: Long, rrule: String?, allDay: Boolean = false, ex: List<Long> = emptyList(), id: String = "a") =
        Ev(id = id, calendar = "c", title = "T", allDay = allDay, start = start, end = end, tz = berlin.id, rrule = rrule, exdates = ex)

    private fun days(l: List<Inst>) = l.map { it.startDay(berlin).toString() }

    @Test fun weeklyByDayWithCount() {
        val e = ev(ms(2026, 11, 2, 17), ms(2026, 11, 2, 18), "FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5")
        val r = Recurrence.instances(listOf(e), ms(2026, 11, 1), ms(2027, 1, 1), berlin)
        assertEquals(listOf("2026-11-02", "2026-11-04", "2026-11-09", "2026-11-11", "2026-11-16"), days(r))
        // window later than the start: the count still runs from the start
        val later = Recurrence.instances(listOf(e), ms(2026, 11, 10), ms(2027, 1, 1), berlin)
        assertEquals(listOf("2026-11-11", "2026-11-16"), days(later))
    }

    @Test fun keepsWallClockOverDst() {
        val e = ev(ms(2026, 10, 20, 9), ms(2026, 10, 20, 10), "FREQ=DAILY")
        val r = Recurrence.instances(listOf(e), ms(2026, 10, 24), ms(2026, 10, 27), berlin)
        assertEquals(listOf(9, 9, 9), r.map { java.time.Instant.ofEpochMilli(it.start).atZone(berlin).hour })
    }

    @Test fun monthlyNthWeekdayAndLastDay() {
        val e = ev(ms(2026, 1, 13, 19), ms(2026, 1, 13, 20), "FREQ=MONTHLY;BYDAY=2TU")
        assertEquals(listOf("2026-01-13", "2026-02-10", "2026-03-10"), days(Recurrence.instances(listOf(e), ms(2026, 1, 1), ms(2026, 4, 1), berlin)))
        val last = ev(ms(2026, 1, 31, 8), ms(2026, 1, 31, 9), "FREQ=MONTHLY;BYMONTHDAY=-1")
        assertEquals(listOf("2026-01-31", "2026-02-28", "2026-03-31"), days(Recurrence.instances(listOf(last), ms(2026, 1, 1), ms(2026, 4, 1), berlin)))
        // the 31st is skipped in shorter months (like Google)
        val d31 = ev(ms(2026, 1, 31, 8), ms(2026, 1, 31, 9), "FREQ=MONTHLY")
        assertEquals(listOf("2026-01-31", "2026-03-31"), days(Recurrence.instances(listOf(d31), ms(2026, 1, 1), ms(2026, 4, 1), berlin)))
    }

    @Test fun yearlyAllDayBirthdayAndExdateAndOverride() {
        val b = ev(LocalDate.of(2020, 2, 29).toEpochDay(), LocalDate.of(2020, 3, 1).toEpochDay(), "FREQ=YEARLY", allDay = true)
        assertEquals(listOf("2024-02-29", "2028-02-29"), days(Recurrence.instances(listOf(b), ms(2021, 1, 1), ms(2029, 1, 1), berlin)))
        val s = ev(ms(2026, 11, 2, 17), ms(2026, 11, 2, 18), "FREQ=DAILY;COUNT=4", ex = listOf(ms(2026, 11, 3, 17)))
        val o = Ev(id = "o", calendar = "c", title = "verschoben", start = ms(2026, 11, 4, 20), end = ms(2026, 11, 4, 21), tz = berlin.id,
            parent = "a", orig = ms(2026, 11, 4, 17))
        val r = Recurrence.instances(listOf(s, o), ms(2026, 11, 1), ms(2026, 12, 1), berlin)
        assertEquals(listOf("T", "verschoben", "T"), r.map { it.ev.title })
        assertEquals(20, java.time.Instant.ofEpochMilli(r[1].start).atZone(berlin).hour)
        // orphans of a deleted series don't show
        assertEquals(0, Recurrence.instances(listOf(o), ms(2026, 11, 1), ms(2026, 12, 1), berlin).size)
    }

    @Test fun untilUtcIsLocalDay() {
        val e = ev(ms(2026, 12, 30, 0, 30), ms(2026, 12, 30, 1, 30), "FREQ=DAILY;UNTIL=20261231T233000Z")
        // 2026-12-31 23:30 UTC = 2027-01-01 00:30 Berlin -> 1 January is included
        assertEquals(listOf("2026-12-30", "2026-12-31", "2027-01-01"), days(Recurrence.instances(listOf(e), ms(2026, 12, 1), ms(2027, 2, 1), berlin)))
        assertEquals(2, Recurrence.countBefore(e, ms(2027, 1, 1, 0, 30)))
    }

    @Test fun describesInGerman() {
        assertEquals("Wöchentlich am Montag und Mittwoch, 5 Mal", Recurrence.describe("FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5", LocalDate.of(2026, 11, 2)))
        assertEquals("Monatlich am zweiten Dienstag", Recurrence.describe("FREQ=MONTHLY;BYDAY=2TU", LocalDate.of(2026, 1, 13)))
        assertEquals("Wöchentlich am Montag bis Freitag", Recurrence.describe("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", LocalDate.of(2026, 1, 13)))
    }
}

class HolidayQuickIcsTest {
    @Test fun holidays() {
        assertEquals(LocalDate.of(2026, 4, 5), Holidays.easter(2026))
        assertEquals(LocalDate.of(2027, 3, 28), Holidays.easter(2027))
        val nw = Holidays.of(2026, "NW").map { it.second }
        assertTrue("Fronleichnam" in nw && "Allerheiligen" in nw && "Reformationstag" !in nw)
        assertTrue(Holidays.of(2026, "SN").any { it.second == "Buß- und Bettag" && it.first == LocalDate.of(2026, 11, 18) })
    }

    private val today = LocalDate.of(2026, 11, 23)   // a Monday

    @Test fun quickParse() {
        val a = QuickParse.parse("Morgen 15 Uhr Zahnarzt", today)
        assertEquals(QuickParse.Result("Zahnarzt", LocalDate.of(2026, 11, 24), LocalTime.of(15, 0), LocalTime.of(16, 0)), a)
        val b = QuickParse.parse("Fr 18:30-20 Uhr Kino mit Ben", today)
        assertEquals(QuickParse.Result("Kino mit Ben", LocalDate.of(2026, 11, 27), LocalTime.of(18, 30), LocalTime.of(20, 0)), b)
        val c = QuickParse.parse("12.12. Weihnachtsfeier", today)
        assertEquals(LocalDate.of(2026, 12, 12), c.date); assertNull(c.start); assertEquals("Weihnachtsfeier", c.title)
        val d = QuickParse.parse("nächsten Montag um 9 Elternabend 2 Stunden", today)
        assertEquals(LocalDate.of(2026, 11, 30), d.date); assertEquals(LocalTime.of(11, 0), d.end); assertEquals("Elternabend", d.title)
        val e = QuickParse.parse("jeden Dienstag 17 Uhr Turnen", today)
        assertEquals(DayOfWeek.TUESDAY, e.weekly); assertEquals(LocalDate.of(2026, 11, 24), e.date)
        val f = QuickParse.parse("3. Mai Oma Geburtstag", today)
        assertEquals(LocalDate.of(2027, 5, 3), f.date); assertEquals("Oma Geburtstag", f.title)
        val g = QuickParse.parse("Mittagessen mit 2 Kollegen", today)
        assertEquals("Mittagessen mit 2 Kollegen", g.title); assertEquals(today, g.date)
    }

    @Test fun icsRoundTripGoogleStyle() {
        val ics = """
            BEGIN:VCALENDAR
            X-WR-CALNAME:Mia
            BEGIN:VEVENT
            DTSTART;TZID=Europe/Berlin:20261102T170000
            DTEND;TZID=Europe/Berlin:20261102T180000
            RRULE:FREQ=WEEKLY;BYDAY=MO;UNTIL=20261130T225959Z
            EXDATE;TZID=Europe/Berlin:20261109T170000
            UID:abc@google.com
            SUMMARY:Turnen\, Halle 2
            DESCRIPTION:Zeile 1\nZeile 2
            BEGIN:VALARM
            TRIGGER:-PT30M
            END:VALARM
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20261224
            DTEND;VALUE=DATE:20261227
            UID:xmas@google.com
            SUMMARY:Weihnachten bei Oma mit einer sehr langen Beschreibung die über fünfundsiebzig Zeichen hinausgeht
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        val p = Ics.parse(ics, ZoneId.of("Europe/Berlin"))
        assertEquals("Mia", p.name)
        assertEquals(2, p.items.size)
        val t = p.items[0].ev
        assertEquals("Turnen, Halle 2", t.title); assertEquals("Zeile 1\nZeile 2", t.desc); assertEquals(listOf(30), t.reminders)
        assertEquals(1, t.exdates.size); assertFalse(t.allDay)
        val x = p.items[1].ev
        assertTrue(x.allDay); assertEquals(3L, x.end - x.start)
        val back = Ics.parse(Ics.export("Mia", listOf(t.copy(id = "e1"), x.copy(id = "e2"))), ZoneId.of("Europe/Berlin"))
        assertEquals(listOf(t.title, x.title), back.items.map { it.ev.title })
        assertEquals(t.start, back.items[0].ev.start)
        assertEquals(Rule.parse(t.rrule, t.zone)?.until, Rule.parse(back.items[0].ev.rrule, t.zone)?.until)
    }

    @Test fun backslashInTexts() {
        for (t in listOf("C:\\neu", "a\\\\nb", "Zeile 1\nZeile 2; a, b\\")) assertEquals(t, Ics.unescape(Ics.escape(t)))
    }

    @Test
    fun backToTheMonthMarksWhatWasMarkedBefore() {
        val today = LocalDate.of(2026, 12, 31)
        assertEquals(today, monthDay(LocalDate.of(2026, 12, 10), today, today))
        assertEquals(LocalDate.of(2026, 11, 1), monthDay(LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 1), today))
        // swiped on to another month while looking at the days
        assertEquals(LocalDate.of(2027, 1, 1), monthDay(LocalDate.of(2027, 1, 3), today, today))
        assertEquals(today, monthDay(LocalDate.of(2026, 12, 2), LocalDate.of(2027, 1, 1), today))
    }
}
