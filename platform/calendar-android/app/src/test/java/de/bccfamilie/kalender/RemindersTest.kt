package de.bccfamilie.kalender

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Reminders ring at the same moment and with the same words as on the website: both are checked with its vectors (cal/remind.test.ts). */
class RemindersTest {
    private val vec = JSONObject(File("../../web/apps/nas/src/e2e/vectors/push.json").readText())
    private val z = ZoneId.of("Europe/Berlin")
    private fun <T> JSONArray.list(f: (JSONObject) -> T) = (0 until length()).map { f(getJSONObject(it)) }
    private fun cal(id: String) = Cal(id, "me", "owner", id, 1, false, emptyList(), ByteArray(0))
    private fun ms(s: String) = LocalDateTime.parse(s).atZone(z).toInstant().toEpochMilli()
    private fun shown(vararg e: Ev) = Shown(listOf(cal("a")), e.toList(), zone = z)

    @Test fun whatRingsWhen() {
        val cals = vec.getJSONArray("calendars").list { cal(it.getString("id")) }
        for (l in vec.getJSONArray("lists").list { it }) {
            val hidden = l.getJSONArray("hidden").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
            val events = l.getJSONArray("events").list { Ev.fromJson(it.getString("id"), it.getString("calendar"), it.toString(), deleted = it.optBoolean("deleted")) }
            val got = Reminders.due(Shown(cals, events, hidden, zone = ZoneId.of(l.getString("zone"))), l.getLong("start"), l.getLong("until"))
            assertEquals(l.getString("name"), l.getJSONArray("expect").list { listOf(it.getString("ev"), it.getLong("at"), it.getLong("exp"), it.getLong("minutes")) }.joinToString("\n"),
                got.map { listOf(it.i.ev.id, it.at, it.exp, it.minutes.toLong()) }.joinToString("\n"))
        }
    }

    @Test fun sameWords() {
        for (b in vec.getJSONArray("boxes").list { it }) {
            val p = JSONObject(b.getString("plain"))
            val zone = ZoneId.of(b.getString("zone"))
            val ev = Ev(id = "e", calendar = "a", loc = p.getString("loc"), allDay = p.getBoolean("allDay"), start = p.getLong("start"), end = p.getLong("end"), tz = zone.id)
            val i = Shown(listOf(cal("a")), listOf(ev), zone = zone).occurrence("e", if (ev.allDay) Ev.dayMs(ev.start, zone) else ev.start)!!
            assertEquals(b.getString("text"), Reminders.text(i, zone, b.getLong("now")))
        }
    }

    /** 28 March 2027: the clocks go forward at 2:00, so midnight and 9:00 are only 8 hours apart. */
    @Test fun wholeDaysFollowTheClockOnTheWall() {
        val e = Ev(id = "e", calendar = "a", allDay = true, start = LocalDate.of(2027, 3, 28).toEpochDay(), end = LocalDate.of(2027, 3, 29).toEpochDay(), tz = z.id, reminders = listOf(-540))
        assertEquals(listOf(ms("2027-03-28T09:00")), Reminders.due(shown(e), ms("2027-03-27T00:00"), ms("2027-03-29T00:00")).map { it.at })
    }

    /** "Zum Terminbeginn" of an event without a length: the alarm comes a moment later and must still show it. */
    @Test fun eventWithoutLength() {
        val t = ms("2027-01-05T07:00")
        val r = Reminders.due(shown(Ev(id = "e", calendar = "a", start = t, end = t, tz = z.id, reminders = listOf(0))), t - 1000, t + 1000).single()
        assertTrue(r.exp > t + 60_000)
    }

    @Test fun clockSetBack() {
        val now = ms("2026-12-25T12:00")
        assertEquals(now - 5, Reminders.since(now - 5, now))
        assertEquals(now + 30_000, Reminders.since(now + 30_000, now))              // everything up to 30 s ahead was shown already
        assertEquals(now, Reminders.since(ms("2030-01-01T00:00"), now))
    }

    /** A tap on today's reminder of a daily event opened the one of yesterday. */
    @Test fun tapOpensTheRightDay() {
        val e = Ev(id = "e", calendar = "a", start = ms("2026-12-01T08:00"), end = ms("2026-12-01T08:15"), tz = z.id, rrule = "FREQ=DAILY")
        assertEquals(ms("2026-12-25T08:00"), shown(e).occurrence("e", ms("2026-12-25T08:00"))!!.start)
    }

    /** "In 10 Min. erinnern" is written down for a restart of the phone. */
    @Test fun putOffReminderIsReadBack() {
        val l = Reminders.Later("ev-1|x", 1_700_000_000_000, 1_700_000_600_000)
        assertEquals(l, Reminders.Later.of(l.toString()))
        assertEquals(null, Reminders.Later.of("kaputt"))
        assertEquals(null, Reminders.Later.of("a|b|c"))
    }
}
