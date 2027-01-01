package de.bccfamilie.kalender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The prepared pages must show exactly what the views used to work out themselves. */
class ShownTest {
    private val z = ZoneId.of("Europe/Berlin")
    private fun ms(d: LocalDate, minutes: Int = 0) = d.atStartOfDay(z).plusMinutes(minutes.toLong()).toInstant().toEpochMilli()
    private fun cal(id: String, color: Int = 1) = Cal(id, "me", "owner", id, color, false, emptyList(), ByteArray(0))
    private val cals = listOf(cal("a"), cal("b", 2), cal("c", 3), Cal(Store.HOLIDAYS, "", "reader", "Public holidays", 4, false, emptyList(), ByteArray(0), local = true))

    /** Single, all-day and long events, series with all kinds of ends, moved and skipped days; 2024 to 2027. */
    private fun events(seed: Long, n: Int = 700): List<Ev> {
        val r = Random(seed)
        val out = ArrayList<Ev>()
        val rules = listOf("FREQ=DAILY", "FREQ=DAILY;INTERVAL=3", "FREQ=WEEKLY;BYDAY=MO,WE,FR", "FREQ=WEEKLY;INTERVAL=2", "FREQ=MONTHLY", "FREQ=MONTHLY;BYDAY=-1FR",
            "FREQ=YEARLY", "FREQ=DAILY;COUNT=20", "FREQ=WEEKLY;COUNT=9", "FREQ=MONTHLY;BYDAY=2TU;INTERVAL=2", "FREQ=WEEKLY;UNTIL=20260615T215959Z")
        repeat(n) { k ->
            val d = LocalDate.of(2024, 1, 1).plusDays(r.nextInt(4 * 365).toLong())
            val c = "abc"[r.nextInt(3)].toString()
            val title = listOf("Dentist", "Gymnastics", "Oma", "", "Straße kehren")[r.nextInt(5)]
            val loc = if (r.nextInt(3) == 0) "Hauptstraße ${r.nextInt(9)}" else ""
            out += when (r.nextInt(12)) {
                0, 1 -> Ev(id = "e$k", calendar = c, title = title, allDay = true, start = d.toEpochDay(), end = d.toEpochDay() + 1 + r.nextInt(9), tz = z.id)
                2 -> Ev(id = "e$k", calendar = c, title = title, start = ms(d, 1200), end = ms(d.plusDays(1L + r.nextInt(3)), 600), tz = z.id)
                3 -> {
                    val s = ms(d, 30 * r.nextInt(47))
                    Ev(id = "e$k", calendar = c, title = title, loc = loc, start = s, end = s + 30 * 60_000L * (1 + r.nextInt(60)), rrule = rules[r.nextInt(rules.size)], tz = z.id)
                }
                else -> { val s = ms(d, 15 * r.nextInt(95)); Ev(id = "e$k", calendar = c, title = title, loc = loc, desc = if (r.nextInt(5) == 0) "Karte mitnehmen" else "", start = s, end = s + 15 * 60_000L * r.nextInt(20), tz = z.id, deleted = r.nextInt(20) == 0) }
            }
        }
        // move or skip some days of the series
        for (s in out.filter { it.rrule != null }) Recurrence.instances(listOf(s), s.startMs(), s.startMs() + 90 * 86_400_000L, z).take(4).forEachIndexed { k, i ->
            if (r.nextInt(3) == 0) out += s.copy(id = "${s.id}-$k", title = "verlegt", rrule = null, parent = s.id, orig = i.orig, start = i.start + 86_400_000L, end = i.end + 86_400_000L)
        }
        return out
    }

    /** All instances at once, as before - without the memory for whole years. */
    private fun direct(evs: List<Ev>, hidden: Set<String>, from: LocalDate, to: LocalDate): List<Inst> {
        val on = cals.map { it.id }.toSet() - hidden
        val hol = if (Store.HOLIDAYS in hidden) emptyList() else (from.year - 1..to.year).flatMap { Holidays.of(it, "BY") }.map { (d, name) ->
            Ev(id = "hol-$d", calendar = Store.HOLIDAYS, title = name, allDay = true, start = d.toEpochDay(), end = d.toEpochDay() + 1)
        }
        return Recurrence.instances(evs.filter { it.calendar in on && !it.deleted } + hol, ms(from), ms(to), z)
    }

    private fun List<Inst>.keys() = map { listOf(it.ev.id, it.start, it.end, it.orig) }
    private fun shown(evs: List<Ev>, hidden: Set<String> = emptySet()) = Shown(cals, evs, hidden, emptyMap(), "BY", z)

    @Test fun instancesAreTheSameAsWithoutMemory() {
        for (seed in 1L..4L) {
            val evs = events(seed)
            val hidden = if (seed % 2 == 0L) setOf("b", Store.HOLIDAYS) else emptySet()
            val s = shown(evs, hidden)
            val r = Random(seed)
            repeat(60) {
                val from = LocalDate.of(2024, 6, 1).plusDays(r.nextInt(1000).toLong())
                val to = from.plusDays(listOf(1, 7, 42, 90, 400)[r.nextInt(5)].toLong())
                assertEquals("$seed $from..$to", direct(evs, hidden, from, to).keys().sortedBy { it.toString() }, s.instances(ms(from), ms(to)).keys().sortedBy { it.toString() })
                assertEquals("in order", s.instances(ms(from), ms(to)).map { it.start }.sorted(), s.instances(ms(from), ms(to)).map { it.start })
            }
            // over New Year: everything once
            val turn = s.instances(ms(LocalDate.of(2025, 12, 20)), ms(LocalDate.of(2026, 1, 12))).map { it.key }
            assertEquals(turn.size, turn.toSet().size)
        }
        assertEquals(emptyList<Inst>(), shown(events(1)).instances(5, 5))
    }

    @Test fun monthPageIsTheSameAsWeekByWeek() {
        val s = shown(events(5))
        var m = YearMonth.of(2025, 11)
        repeat(6) {
            for (hide in listOf(false, true)) {
                val days = (0 until if (hide) 5 else 7).toList()
                val page = s.month(m, hide)
                assertEquals(m.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), page.first)
                assertTrue(!page.first.plusDays(page.weeks * 7L - 1).isBefore(m.atEndOfMonth()) && page.first.plusDays(page.weeks * 7L - 7).isBefore(m.atEndOfMonth().plusDays(1)))
                val all = s.instances(ms(page.first), ms(page.first.plusDays(page.weeks * 7L)))
                page.segs.forEachIndexed { w, segs -> assertEquals("$m $w", MonthLayout.week(all, page.first.plusDays(w * 7L), days, z), segs) }
                assertSame(page, s.month(m, hide))
            }
            m = m.plusMonths(1)
        }
    }

    /** The columns as the day view used to work them out. */
    private fun oldColumns(list: List<Inst>): Map<Inst, Pair<Int, Int>> {
        val out = HashMap<Inst, Pair<Int, Int>>()
        var cluster = mutableListOf<Inst>()
        var clusterEnd = Long.MIN_VALUE
        val colEnd = mutableListOf<Long>()
        val colOf = HashMap<Inst, Int>()
        fun close() { val n = colEnd.size.coerceAtLeast(1); for (i in cluster) out[i] = colOf[i]!! to n; cluster = mutableListOf(); colEnd.clear() }
        for (i in list.sortedWith(compareBy({ it.start }, { -it.end }))) {
            val end = maxOf(i.end, i.start + 20 * 60_000)
            if (i.start >= clusterEnd && cluster.isNotEmpty()) close()
            val c = colEnd.indexOfFirst { it <= i.start }.let { if (it < 0) { colEnd += end; colEnd.size - 1 } else { colEnd[it] = end; it } }
            colOf[i] = c
            cluster += i
            clusterEnd = maxOf(clusterEnd, end)
        }
        if (cluster.isNotEmpty()) close()
        return out
    }

    @Test fun dayColumnsAreTheSameAsBefore() {
        val s = shown(events(6, 1500))
        var first = LocalDate.of(2026, 3, 23)       // with the change to summer time
        repeat(12) {
            val days = s.days(first, 7)
            val all = s.instances(ms(first), ms(first.plusDays(7)))
            days.forEachIndexed { k, x ->
                val d = first.plusDays(k.toLong())
                assertEquals(listOf(ms(d), ms(d.plusDays(1))), listOf(x.start, x.end))
                val touching = all.filter { it.start < x.end && it.end > x.start }
                val long = touching.filter { it.allDay || it.end - it.start >= 24 * 3600_000L }
                assertEquals(long, x.long)
                val timed = touching - long.toSet()
                val old = oldColumns(timed)
                assertEquals(timed.map { Slot(it, old[it]!!.first, old[it]!!.second) }, x.timed)
            }
            first = first.plusWeeks(1)
        }
    }

    @Test fun listAndSearchAreTheSameAsBefore() {
        val s = shown(events(7))
        val today = LocalDate.of(2026, 5, 13)
        val list = s.list(today, 90)
        val old = sortedMapOf<LocalDate, MutableList<Inst>>()
        for (i in s.instances(ms(today), ms(today.plusDays(90)))) {
            var d = maxOf(i.startDay(z), today)
            while (!d.isAfter(minOf(i.endDay(z), today.plusDays(89)))) { old.getOrPut(d) { mutableListOf() } += i; d = d.plusDays(1) }
        }
        assertEquals(old.keys.toList(), list.map { it.day })
        assertEquals(old.values.toList(), list.map { it.events })

        val all = s.instances(ms(today.minusYears(1)), ms(today.plusYears(2)))
        for (q in listOf("oma", "ZAHN", " straße ", "karte", "gibt es nicht")) {
            val w = q.trim().lowercase()
            val expected = all.filter { w in it.ev.title.lowercase() || w in it.ev.loc.lowercase() || w in it.ev.desc.lowercase() }.take(300)
            assertEquals(q, expected, s.search(q, today))
        }
        assertEquals(emptyList<Inst>(), s.search("  ", today))
    }

    @Test fun syncWithoutNewsKeepsTheSameObject() {
        val evs = events(8, 50)
        val a = shown(evs)
        assertSame(a, a.unlessSame(shown(evs.map { it.copy() })))
        assertNotSame(a, a.unlessSame(shown(evs, setOf("b"))))
        assertNotSame(a, a.unlessSame(shown(evs.drop(1))))
        assertNotSame(a, a.unlessSame(Shown(cals, evs, emptySet(), mapOf("a" to 9), "BY", z)))
        assertNotSame(a, a.unlessSame(Shown(cals, evs, emptySet(), emptyMap(), "BY", ZoneId.of("Asia/Tokyo"))))
        val st = State(loaded = true, cals = cals, events = evs, shown = a)
        assertSame(a, st.copy(syncing = true, lastSync = 5, pending = 3, offline = "x").shown)
    }

    @Test fun coloursOfEventCalendarAndOwnChoice() {
        val s = Shown(cals, emptyList(), emptySet(), mapOf("b" to 77), "", z)
        assertEquals(1, s.colorOf("a")); assertEquals(77, s.colorOf("b")); assertEquals(PALETTE[6].second, s.colorOf("gone"))
        assertEquals(5, s.colorOf(Ev(id = "x", calendar = "b", start = 0, end = 0, color = 5)))
    }

    @Test fun newDataPreparesWhatWasOnScreen() {
        val a = shown(events(9, 100))
        val m = YearMonth.of(2026, 4)
        a.month(m, false); a.days(LocalDate.of(2026, 4, 6), 7); a.list(LocalDate.of(2026, 4, 6), 90)
        val b = shown(events(10, 100))
        b.prepare(a)
        assertEquals(b.instances(ms(LocalDate.of(2026, 4, 6)), ms(LocalDate.of(2026, 4, 13))).toSet(), b.days(LocalDate.of(2026, 4, 6), 7).flatMap { it.long + it.timed.map { t -> t.i } }.toSet())
        b.prepare()
    }

    @Test fun memoWorksOutEverythingOnceAndForgetsTheOldest() {
        val calls = AtomicInteger()
        val memo = Memo<Int, Int>(3) { Thread.sleep(20); calls.incrementAndGet(); it * 2 }
        val go = CountDownLatch(1)
        val all = List(8) { thread { go.await(); assertEquals(14, memo[7]) } }
        go.countDown(); all.forEach { it.join() }
        assertEquals(1, calls.get())
        memo[1]; memo[2]; memo[7]; memo[3]          // 1 is the oldest now
        assertEquals(listOf(2, 7, 3), memo.recent(5)); assertEquals(listOf(7, 3), memo.recent(2))
        memo[7]; assertEquals(4, calls.get()); memo[1]; assertEquals(5, calls.get())
    }

    @Test fun seriesFromALaterDayOnAreTheSameDays() {
        val start = LocalDate.of(2023, 1, 31)
        val rules = listOf("FREQ=DAILY", "FREQ=DAILY;INTERVAL=5", "FREQ=WEEKLY", "FREQ=WEEKLY;INTERVAL=3;BYDAY=MO,SU", "FREQ=MONTHLY", "FREQ=MONTHLY;INTERVAL=5", "FREQ=MONTHLY;BYDAY=-1FR",
            "FREQ=MONTHLY;BYDAY=2TU", "FREQ=YEARLY", "FREQ=YEARLY;INTERVAL=2", "FREQ=DAILY;COUNT=400", "FREQ=WEEKLY;COUNT=60", "FREQ=WEEKLY;UNTIL=20250615T215959Z")
        for (t in rules) {
            val rule = Rule.parse(t, z)!!
            val all = Recurrence.dates(rule, start, LocalDate.of(2027, 12, 31)).toList()
            for (k in 0L..40L) {
                val from = start.plusDays(k * 41)
                assertEquals("$t from $from", all.filter { !it.isBefore(from) }, Recurrence.dates(rule, start, LocalDate.of(2027, 12, 31), from).filter { !it.isBefore(from) }.toList())
            }
        }
    }

    @Test fun timesAndDaysReadAsBefore() {
        val f = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMAN)
        for (m in 0 until 1440 step 7) ms(LocalDate.of(2026, 10, 25), m).let { assertEquals(Instant.ofEpochMilli(it).atZone(Fmt.zone).format(f), Fmt.t(it)) }
        assertEquals(listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"), DayOfWeek.entries.map { Fmt.weekday(it) })
        val d = LocalDate.of(2026, 12, 31)
        assertEquals(listOf("Yesterday", "Today", "Tomorrow", "Sat 2 Jan 2027", "Tue 29 Dec"), listOf(-1L, 0L, 1L, 2L, -2L).map { Fmt.relDay(d.plusDays(it), d) })
    }

    @Test fun sharesLikeRowAndColumn() {
        assertEquals(listOf(155, 155, 154, 154, 154, 154, 154), shares(1080, 7).toList())
        assertEquals(1080, shares(1080, 7).sum()); assertEquals(1000, shares(1000, 6).sum()); assertEquals(listOf(167, 167, 167, 167, 166, 166), shares(1000, 6).sortedDescending())
        assertEquals(listOf(5), shares(5, 1).toList())
    }
}
