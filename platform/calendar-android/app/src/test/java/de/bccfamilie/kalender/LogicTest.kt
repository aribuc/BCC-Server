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
        val s = Crypto.seal(k, "Dentist".toByteArray(), "ev:c:1")
        assertEquals("Dentist", String(Crypto.open(k, s, "ev:c:1")))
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

    @Test fun describesInWords() {
        assertEquals("Weekly on Monday and Wednesday, 5 times", Recurrence.describe("FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5", LocalDate.of(2026, 11, 2)))
        assertEquals("Monthly on the second Tuesday", Recurrence.describe("FREQ=MONTHLY;BYDAY=2TU", LocalDate.of(2026, 1, 13)))
        assertEquals("Weekly Monday to Friday", Recurrence.describe("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", LocalDate.of(2026, 1, 13)))
    }
}

class HolidayQuickIcsTest {
    @Test fun holidays() {
        assertEquals(LocalDate.of(2026, 4, 5), Holidays.easter(2026))
        assertEquals(LocalDate.of(2027, 3, 28), Holidays.easter(2027))
        val nw = Holidays.of(2026, "NW").map { it.second }
        assertTrue("Corpus Christi" in nw && "All Saints' Day" in nw && "Reformation Day" !in nw)
        assertTrue(Holidays.of(2026, "SN").any { it.second == "Day of Repentance and Prayer" && it.first == LocalDate.of(2026, 11, 18) })
    }

    private val today = LocalDate.of(2026, 11, 23)   // a Monday

    @Test fun quickParse() {
        fun q(t: String) = QuickParse.parse(t, today)
        fun r(t: String, d: LocalDate, a: LocalTime?, b: LocalTime?, days: Int = 1, weekly: DayOfWeek? = null) = QuickParse.Result(t, d, a, b, days, weekly)
        val tomorrow = LocalDate.of(2026, 11, 24)
        for (t in listOf("Dentist tomorrow 3 pm", "Tomorrow 3pm dentist", "tomorrow at 15 dentist", "Dentist morgen 15 Uhr"))
            assertEquals(t, r("Dentist", tomorrow, LocalTime.of(15, 0), LocalTime.of(16, 0)), q(t))
        assertEquals(r("Cinema with Ben", LocalDate.of(2026, 11, 27), LocalTime.of(18, 30), LocalTime.of(20, 0)), q("Fri 18:30-20:00 cinema with Ben"))
        assertEquals(r("Kino mit Ben", LocalDate.of(2026, 11, 27), LocalTime.of(18, 30), LocalTime.of(20, 0)), q("Fr 18:30-20 Uhr Kino mit Ben"))
        assertEquals(r("Christmas party", LocalDate.of(2026, 12, 12), null, null), q("12.12. Christmas party"))
        assertEquals(r("Parents' evening", LocalDate.of(2026, 11, 30), LocalTime.of(9, 0), LocalTime.of(11, 0)), q("next Monday 9 am parents' evening 2 hours"))
        assertEquals(r("Elternabend", LocalDate.of(2026, 11, 30), LocalTime.of(9, 0), LocalTime.of(11, 0)), q("nächsten Montag um 9 Elternabend 2 Stunden"))
        for (t in listOf("every Tuesday 17:00 Gymnastics", "jeden Dienstag 17 Uhr Gymnastics"))
            assertEquals(t, r("Gymnastics", tomorrow, LocalTime.of(17, 0), LocalTime.of(18, 0), weekly = DayOfWeek.TUESDAY), q(t))
        for (t in listOf("3. Mai Grandma's birthday", "3 May Grandma's birthday", "May 3rd Grandma's birthday"))
            assertEquals(t, r("Grandma's birthday", LocalDate.of(2027, 5, 3), null, null), q(t))
        assertEquals(r("Trip", LocalDate.of(2026, 11, 28), null, null, days = 2), q("Trip on Saturday all day 2 days"))
        assertEquals(r("Call from 9 to 11", today, null, null).copy(title = "Call", start = LocalTime.of(9, 0), end = LocalTime.of(11, 0)), q("Call from 9 to 11"))
        assertEquals(r("Lunch with 2 friends", today, null, null), q("Lunch with 2 friends"))
        assertEquals(r("Buy sun cream", today, null, null), q("Buy sun cream"))
        assertEquals(r("I am at home", today, null, null), q("I am at home"))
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
