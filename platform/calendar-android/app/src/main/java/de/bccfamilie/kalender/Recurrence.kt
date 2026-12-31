package de.bccfamilie.kalender

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * The part of RFC 5545 RRULE that calendars really use: FREQ=DAILY|WEEKLY|MONTHLY|YEARLY, INTERVAL, COUNT, UNTIL,
 * BYDAY (weekly: MO,WE; monthly/yearly with position: 2TU, -1FR), BYMONTHDAY (also negative), BYMONTH.
 */
data class Rule(
    val freq: String,
    val interval: Int = 1,
    val count: Int? = null,
    val until: LocalDate? = null,          // last allowed day (inclusive, in the event's zone)
    val byDay: List<Pair<Int, DayOfWeek>> = emptyList(),   // (position 0 = every, 2 = second, -1 = last)
    val byMonthDay: List<Int> = emptyList(),
    val byMonth: List<Int> = emptyList(),
) {
    fun format(): String = buildList {
        add("FREQ=$freq")
        if (interval != 1) add("INTERVAL=$interval")
        count?.let { add("COUNT=$it") }
        until?.let { add("UNTIL=" + it.format(DateTimeFormatter.BASIC_ISO_DATE)) }   // local day (ICS export writes UTC)
        if (byDay.isNotEmpty()) add("BYDAY=" + byDay.joinToString(",") { (n, d) -> (if (n != 0) "$n" else "") + DAYS.entries.first { it.value == d }.key })
        if (byMonthDay.isNotEmpty()) add("BYMONTHDAY=" + byMonthDay.joinToString(","))
        if (byMonth.isNotEmpty()) add("BYMONTH=" + byMonth.joinToString(","))
    }.joinToString(";")

    companion object {
        val DAYS = mapOf("MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY, "TH" to DayOfWeek.THURSDAY,
            "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY)

        /** zone: the event's zone - a UTC UNTIL (…T…Z) is turned into the local day there. */
        fun parse(s: String?, zone: ZoneId = ZoneId.systemDefault()): Rule? {
            if (s.isNullOrBlank()) return null
            val m = s.removePrefix("RRULE:").split(";").mapNotNull { p -> p.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0].uppercase() to it[1] } }.toMap()
            val freq = m["FREQ"]?.uppercase()?.takeIf { it in listOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY") } ?: return null
            val until = m["UNTIL"]?.let { u ->
                runCatching {
                    if (u.length >= 16 && u.endsWith("Z"))
                        LocalDateTime.parse(u.take(15), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")).atOffset(ZoneOffset.UTC)
                            .atZoneSameInstant(zone).toLocalDate()
                    else LocalDate.parse(u.take(8), DateTimeFormatter.BASIC_ISO_DATE)
                }.getOrNull()
            }
            val byDay = m["BYDAY"]?.split(",")?.mapNotNull { t ->
                val code = t.takeLast(2).uppercase()
                val day = DAYS[code] ?: return@mapNotNull null
                val n = t.dropLast(2).ifBlank { "0" }.toIntOrNull() ?: return@mapNotNull null
                n to day
            } ?: emptyList()
            return Rule(
                freq = freq,
                interval = m["INTERVAL"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 1,
                count = m["COUNT"]?.toIntOrNull()?.coerceIn(1, 100_000),
                until = until,
                byDay = byDay,
                byMonthDay = m["BYMONTHDAY"]?.split(",")?.mapNotNull { it.toIntOrNull() }?.filter { it in -31..31 && it != 0 } ?: emptyList(),
                byMonth = m["BYMONTH"]?.split(",")?.mapNotNull { it.toIntOrNull() }?.filter { it in 1..12 } ?: emptyList(),
            )
        }
    }
}

object Recurrence {
    private const val MAX_STEPS = 200_000

    /** Days of one period (a week, month or year) that match the rule, sorted. */
    private fun daysOf(rule: Rule, periodStart: LocalDate, dtstart: LocalDate): List<LocalDate> = when (rule.freq) {
        "DAILY" -> listOf(periodStart)
        "WEEKLY" -> {
            val days = rule.byDay.map { it.second }.ifEmpty { listOf(dtstart.dayOfWeek) }
            days.distinct().map { periodStart.with(TemporalAdjusters.nextOrSame(it)) }.sorted()
        }
        "MONTHLY" -> monthDays(rule, periodStart.withDayOfMonth(1), dtstart)
        else -> {    // YEARLY
            val months = rule.byMonth.ifEmpty { listOf(dtstart.monthValue) }
            months.sorted().flatMap { m ->
                val first = LocalDate.of(periodStart.year, m, 1)
                if (rule.byDay.isEmpty() && rule.byMonthDay.isEmpty()) {
                    // same day as the start; 29 Feb only in leap years
                    if (dtstart.dayOfMonth <= first.lengthOfMonth()) listOf(first.withDayOfMonth(dtstart.dayOfMonth)) else emptyList()
                } else monthDays(rule, first, dtstart)
            }
        }
    }

    private fun monthDays(rule: Rule, first: LocalDate, dtstart: LocalDate): List<LocalDate> {
        val len = first.lengthOfMonth()
        val out = mutableListOf<LocalDate>()
        if (rule.byDay.isNotEmpty()) {
            for ((n, d) in rule.byDay) {
                val all = generateSequence(first.with(TemporalAdjusters.nextOrSame(d))) { it.plusWeeks(1) }.takeWhile { it.month == first.month }.toList()
                when {
                    n == 0 -> out += all
                    n > 0 -> all.getOrNull(n - 1)?.let { out += it }
                    else -> all.getOrNull(all.size + n)?.let { out += it }
                }
            }
        }
        if (rule.byMonthDay.isNotEmpty()) {
            for (md in rule.byMonthDay) {
                val day = if (md > 0) md else len + md + 1
                if (day in 1..len) out += first.withDayOfMonth(day)
            }
        }
        if (rule.byDay.isEmpty() && rule.byMonthDay.isEmpty() && dtstart.dayOfMonth <= len) out += first.withDayOfMonth(dtstart.dayOfMonth)
        return out.distinct().sorted()
    }

    private fun periodStart(rule: Rule, dtstart: LocalDate, k: Long): LocalDate = when (rule.freq) {
        "DAILY" -> dtstart.plusDays(k * rule.interval)
        "WEEKLY" -> dtstart.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(k * rule.interval)
        "MONTHLY" -> dtstart.withDayOfMonth(1).plusMonths(k * rule.interval)
        else -> dtstart.withDayOfYear(1).plusYears(k * rule.interval)
    }

    /** How many periods can be skipped, because they end before `day`. */
    private fun skip(rule: Rule, dtstart: LocalDate, day: LocalDate): Long {
        val first = periodStart(rule, dtstart, 0)
        val unit = when (rule.freq) { "DAILY" -> ChronoUnit.DAYS; "WEEKLY" -> ChronoUnit.WEEKS; "MONTHLY" -> ChronoUnit.MONTHS; else -> ChronoUnit.YEARS }
        return (unit.between(first, day) / rule.interval - 1).coerceAtLeast(0)
    }

    /**
     * Dates of all occurrences (in the event's zone) that start on or before `lastDay`, in order, honoring COUNT/UNTIL.
     * The count always runs from the series start, so it is right even when the window starts later. `firstDay`: earlier
     * dates are not needed (some may still come) - an old series without COUNT then doesn't run through all the years before.
     */
    fun dates(rule: Rule, dtstart: LocalDate, lastDay: LocalDate, firstDay: LocalDate = dtstart): Sequence<LocalDate> = sequence {
        var n = 0
        var k = if (rule.count == null) skip(rule, dtstart, firstDay) else 0L
        var steps = 0
        while (steps++ < MAX_STEPS) {
            val ps = periodStart(rule, dtstart, k++)
            if (ps > lastDay) break
            for (d in daysOf(rule, ps, dtstart)) {
                if (d < dtstart) continue
                if (d > lastDay) return@sequence
                if (rule.until != null && d > rule.until) return@sequence
                if (rule.count != null && n >= rule.count) return@sequence
                n++
                yield(d)
            }
        }
    }

    /**
     * All instances of the events that overlap [from, to) (ms). Overrides (parent/orig) replace their instance,
     * exdates and deleted events are left out. `zone` = device zone (all-day events are placed in it).
     */
    fun instances(events: Collection<Ev>, from: Long, to: Long, zone: ZoneId = ZoneId.systemDefault()): List<Inst> {
        val live = events.filter { !it.deleted }
        val overrides = live.filter { it.parent != null && it.orig != null }.groupBy { it.parent!! }
        val ids = if (overrides.isEmpty()) emptySet() else live.mapTo(HashSet()) { it.id }
        val out = mutableListOf<Inst>()
        for (ev in live) {
            if (ev.parent != null && ev.orig != null) {
                // an override shows only while its series exists (otherwise it is an orphan from a deleted series)
                if (ev.parent !in ids) continue
                add(out, ev, ev.startMs(zone), ev.endMs(zone), ev.orig, from, to)
                continue
            }
            val rule = if (ev.recurring) Rule.parse(ev.rrule, ev.zone) else null
            if (rule == null) {
                add(out, ev, ev.startMs(zone), ev.endMs(zone), ev.start, from, to)
                continue
            }
            val replaced = overrides[ev.id]?.mapNotNull { it.orig }?.toSet() ?: emptySet()
            val ex = ev.exdates.toSet() + replaced
            if (ev.allDay) {
                val len = ev.end - ev.start
                val first = LocalDate.ofEpochDay(ev.start)
                val lastDay = Instant.ofEpochMilli(to).atZone(zone).toLocalDate()
                val firstDay = Instant.ofEpochMilli(from).atZone(zone).toLocalDate().minusDays(maxOf(len, 0) + 1)
                for (d in dates(rule, first, lastDay, firstDay)) {
                    val day = d.toEpochDay()
                    if (day in ex) continue
                    add(out, ev, Ev.dayMs(day, zone), Ev.dayMs(day + len, zone), day, from, to)
                }
            } else {
                val ez = ev.zone
                val startLocal = Instant.ofEpochMilli(ev.start).atZone(ez)
                val time: LocalTime = startLocal.toLocalTime()
                val dur = ev.end - ev.start
                val lastDay = Instant.ofEpochMilli(to).atZone(ez).toLocalDate().plusDays(1)
                val firstDay = Instant.ofEpochMilli(from - maxOf(dur, 0)).atZone(ez).toLocalDate().minusDays(1)
                for (d in dates(rule, startLocal.toLocalDate(), lastDay, firstDay)) {
                    val s = d.atTime(time).atZone(ez).toInstant().toEpochMilli()
                    if (s in ex) continue
                    if (s >= to) break
                    add(out, ev, s, s + dur, s, from, to)
                }
            }
        }
        return out.sortedWith(compareBy({ it.start }, { !it.allDay }, { -(it.end - it.start) }, { it.ev.title }))
    }

    private fun add(out: MutableList<Inst>, ev: Ev, s: Long, e: Long, orig: Long, from: Long, to: Long) {
        val end = if (e <= s) s + 1 else e
        if (s < to && end > from) out += Inst(ev, s, end, orig)
    }

    /** The instance count before `orig` (for "this and following" on a series with COUNT). */
    fun countBefore(ev: Ev, orig: Long): Int {
        val rule = Rule.parse(ev.rrule, ev.zone) ?: return 0
        return if (ev.allDay) {
            dates(rule, LocalDate.ofEpochDay(ev.start), LocalDate.ofEpochDay(orig)).count { it.toEpochDay() < orig }
        } else {
            val ez = ev.zone
            val sl = Instant.ofEpochMilli(ev.start).atZone(ez)
            dates(rule, sl.toLocalDate(), Instant.ofEpochMilli(orig).atZone(ez).toLocalDate())
                .count { it.atTime(sl.toLocalTime()).atZone(ez).toInstant().toEpochMilli() < orig }
        }
    }

    /** Last allowed day before an instance (for UNTIL when a series is split). */
    fun dayBefore(ev: Ev, orig: Long): LocalDate =
        if (ev.allDay) LocalDate.ofEpochDay(orig - 1)
        else Instant.ofEpochMilli(orig).atZone(ev.zone).toLocalDate().minusDays(1)

    /** Human description in German, e.g. "Jede Woche am Montag und Mittwoch, 10 Mal". */
    fun describe(rrule: String?, start: LocalDate): String {
        val r = Rule.parse(rrule) ?: return "Einmalig"
        val every = r.interval > 1
        val base = when (r.freq) {
            "DAILY" -> if (every) "Alle ${r.interval} Tage" else "Täglich"
            "WEEKLY" -> {
                val days = r.byDay.map { it.second }.ifEmpty { listOf(start.dayOfWeek) }.sorted()
                val workdays = days == listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
                val names = if (workdays) "Montag bis Freitag" else joinDe(days.map { dayName(it) })
                (if (every) "Alle ${r.interval} Wochen" else "Wöchentlich") + " am " + names
            }
            "MONTHLY" -> (if (every) "Alle ${r.interval} Monate" else "Monatlich") + " " + monthPart(r, start)
            else -> (if (every) "Alle ${r.interval} Jahre" else "Jährlich") + " am " +
                start.format(DateTimeFormatter.ofPattern("d. MMMM", java.util.Locale.GERMAN))
        }
        return base + when {
            r.count != null -> ", ${r.count} Mal"
            r.until != null -> ", bis " + r.until.format(DateTimeFormatter.ofPattern("d. MMM yyyy", java.util.Locale.GERMAN))
            else -> ""
        }
    }

    private fun monthPart(r: Rule, start: LocalDate): String = when {
        r.byDay.isNotEmpty() -> r.byDay.joinToString(" und ") { (n, d) -> "am " + ordinal(n) + " " + dayName(d) }
        r.byMonthDay.isNotEmpty() -> "am " + r.byMonthDay.joinToString(", ") { if (it == -1) "letzten Tag" else "$it." }
        else -> "am ${start.dayOfMonth}."
    }

    fun ordinal(n: Int) = when (n) { 1 -> "ersten"; 2 -> "zweiten"; 3 -> "dritten"; 4 -> "vierten"; 5 -> "fünften"; -1 -> "letzten"; else -> "$n." }

    fun dayName(d: DayOfWeek) = when (d) {
        DayOfWeek.MONDAY -> "Montag"; DayOfWeek.TUESDAY -> "Dienstag"; DayOfWeek.WEDNESDAY -> "Mittwoch"; DayOfWeek.THURSDAY -> "Donnerstag"
        DayOfWeek.FRIDAY -> "Freitag"; DayOfWeek.SATURDAY -> "Samstag"; DayOfWeek.SUNDAY -> "Sonntag"
    }

    private fun joinDe(l: List<String>) = if (l.size <= 1) l.joinToString("") else l.dropLast(1).joinToString(", ") + " und " + l.last()

    /** UTC "UNTIL" for ICS export of a timed series. */
    fun untilUtc(d: LocalDate, zone: ZoneId): String = LocalDateTime.of(d, LocalTime.of(23, 59, 59)).atZone(zone)
        .withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
}
