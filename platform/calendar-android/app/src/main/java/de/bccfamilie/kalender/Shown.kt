package de.bccfamilie.kalender

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** Remembers the last [max] results. For several threads: nothing is worked out twice, whoever comes second waits for the first. */
class Memo<K, V>(private val max: Int, private val make: (K) -> V) {
    private val kept = object : LinkedHashMap<K, Lazy<V>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Lazy<V>>?) = size > max
    }

    operator fun get(k: K): V = synchronized(kept) { kept.getOrPut(k) { lazy { make(k) } } }.value

    /** The [n] keys asked for last. */
    fun recent(n: Int): List<K> = synchronized(kept) { kept.keys.toList() }.takeLast(n)
}

/** A month as the month view draws it: [segs] = the bars of each week row, the first row starts on Monday [first]. */
class MonthData(val first: LocalDate, val segs: List<List<Seg>>) { val weeks get() = segs.size }

/** One column of the week and day view: midnight to midnight in ms, events of a day or longer, and those with a time. */
class DayData(val day: LocalDate, val start: Long, val end: Long, val long: List<Inst>, val timed: List<Slot>)

/** A day of the event list. */
class ListDay(val day: LocalDate, val events: List<Inst>)

/**
 * What the views draw: the events of the calendars that are switched on, in the phone's time zone - without the state of the
 * sync. It stays the same object as long as nothing in it changed, so a sync without news redraws nothing, and it remembers
 * what was worked out from it (months, weeks, list, search). Pure (no Android) and for any thread, so pages can be prepared
 * in the background before they are swiped into view.
 */
class Shown(
    val cals: List<Cal> = emptyList(),
    val events: List<Ev> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val colors: Map<String, Int> = emptyMap(),
    val holidays: String = "",
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val calColors by lazy { cals.associate { it.id to it.color } + colors }
    fun colorOf(calId: String): Int = calColors[calId] ?: PALETTE[6].second
    fun colorOf(ev: Ev): Int = ev.color ?: colorOf(ev.calendar)

    /** This object if [n] shows exactly the same, otherwise [n]. */
    fun unlessSame(n: Shown): Shown =
        if (cals == n.cals && events == n.events && hidden == n.hidden && colors == n.colors && holidays == n.holidays && zone == n.zone) this else n

    // ---------------------------------------------------------------- instances, a year at a time
    private val visible by lazy {
        val on = cals.mapNotNull { c -> c.id.takeIf { it !in hidden } }.toSet()
        on to events.filter { it.calendar in on && !it.deleted }
    }

    fun ms(d: LocalDate): Long = d.atStartOfDay(zone).toInstant().toEpochMilli()
    private fun yearOf(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(zone).year

    private val years = Memo<Int, List<Inst>>(12) { y ->
        val (on, list) = visible
        val all = if (Store.HOLIDAYS !in on) list else list + Holidays.of(y, holidays).map { (d, name) ->
            Ev(id = "hol-$d", calendar = Store.HOLIDAYS, title = name, allDay = true, start = d.toEpochDay(), end = d.toEpochDay() + 1)
        }
        Recurrence.instances(all, ms(LocalDate.of(y, 1, 1)), ms(LocalDate.of(y + 1, 1, 1)), zone)
    }

    /** Everything visible that overlaps [from, to), in the order of [Recurrence.instances]. */
    fun instances(from: Long, to: Long): List<Inst> {
        if (to <= from) return emptyList()
        val y1 = yearOf(from)
        val out = ArrayList<Inst>()
        for (y in y1..yearOf(to - 1)) {
            // what already began in the year before is in that year's list, too
            val begin = if (y == y1) Long.MIN_VALUE else ms(LocalDate.of(y, 1, 1))
            for (i in years[y]) {
                if (i.start >= to) break
                if (i.end > from && i.start >= begin) out += i
            }
        }
        return out
    }

    /** The occurrence of an event that starts at [start] (a tap on its reminder); the nearest one if it was moved since. */
    fun occurrence(id: String, start: Long): Inst? {
        val day = java.time.Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        return instances(ms(day.minusDays(1)), ms(day.plusDays(2))).filter { it.ev.id == id }.minByOrNull { kotlin.math.abs(it.start - start) }
    }

    // ---------------------------------------------------------------- pages
    private val months = Memo<Pair<YearMonth, Boolean>, MonthData>(24) { (m, hideWeekend) ->
        val first = m.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val weeks = (ChronoUnit.DAYS.between(first, m.atEndOfMonth()) / 7 + 1).toInt()
        MonthData(first, MonthLayout.weeks(instances(ms(first), ms(first.plusDays(weeks * 7L))), first, weeks, (0 until if (hideWeekend) 5 else 7).toList(), zone))
    }

    fun month(m: YearMonth, hideWeekend: Boolean): MonthData = months[m to hideWeekend]

    private val columns = Memo<Pair<LocalDate, Int>, List<DayData>>(24) { (first, n) ->
        val all = instances(ms(first), ms(first.plusDays(n.toLong())))
        List(n) { k ->
            val d = first.plusDays(k.toLong())
            val a = ms(d)
            val b = ms(d.plusDays(1))
            val (long, timed) = all.filter { it.start < b && it.end > a }.partition { it.allDay || it.end - it.start >= 24 * 3600_000L }
            DayData(d, a, b, long, DayLayout.slots(timed))
        }
    }

    /** [n] days from [first] on. */
    fun days(first: LocalDate, n: Int): List<DayData> = columns[first to n]

    private val lists = Memo<Pair<LocalDate, Int>, List<ListDay>>(3) { (from, days) ->
        val end = from.plusDays(days.toLong())
        val map = sortedMapOf<LocalDate, MutableList<Inst>>()
        for (i in instances(ms(from), ms(end))) {
            var d = maxOf(i.startDay(zone), from)
            val last = minOf(i.endDay(zone), end.minusDays(1))
            while (!d.isAfter(last)) { map.getOrPut(d) { mutableListOf() } += i; d = d.plusDays(1) }
        }
        map.entries.map { ListDay(it.key, it.value) }
    }

    /** The days with events, from [from] on, [days] days ahead. */
    fun list(from: LocalDate, days: Int): List<ListDay> = lists[from to days]

    // ---------------------------------------------------------------- search
    /** All events of one year back and two ahead with their text in small letters. */
    private val texts = Memo<LocalDate, List<Pair<Inst, String>>>(1) { today ->
        val low = HashMap<String, String>()     // a series has one text for hundreds of instances
        instances(ms(today.minusYears(1)), ms(today.plusYears(2))).map { i ->
            i to low.getOrPut(i.ev.id) { "${i.ev.title}\n${i.ev.loc}\n${i.ev.desc}".lowercase() }
        }
    }

    /** Events with [query] in title, place or notes. */
    fun search(query: String, today: LocalDate): List<Inst> {
        val q = query.trim().lowercase()
        return if (q.isEmpty()) emptyList() else texts[today].asSequence().filter { q in it.second }.take(300).map { it.first }.toList()
    }

    /** Reads all texts once, so that the first search is as fast as the next ones. */
    fun prepareSearch(today: LocalDate) { texts[today] }

    /** Works out what was looked at in [before] - or this month - so that it is ready when the views ask for it. */
    fun prepare(before: Shown? = null) {
        val m = before?.months?.recent(5).orEmpty()
        val c = before?.columns?.recent(3).orEmpty()
        for (k in m) months[k]
        for (k in c) columns[k]
        before?.lists?.recent(1)?.forEach { lists[it] }
        if (m.isEmpty() && c.isEmpty()) months[YearMonth.now(zone) to false]
    }
}
