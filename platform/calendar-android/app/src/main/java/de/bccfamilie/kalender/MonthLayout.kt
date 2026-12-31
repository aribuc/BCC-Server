package de.bccfamilie.kalender

import java.time.LocalDate
import java.time.ZoneId

/** One event's piece in one week row of the month view: columns from..to (inclusive), in a lane (line) of the row. */
data class Seg(val i: Inst, val from: Int, val to: Int, val contLeft: Boolean, val contRight: Boolean, val lane: Int)

/**
 * Lays out a week row like Google: events over several days become one continuous bar,
 * longer bars first, then single-day events by start time; each gets the first free lane.
 * Pure (no Android), so it is unit-tested.
 */
object MonthLayout {
    private class P(val i: Inst, val from: Int, val to: Int, val cl: Boolean, val cr: Boolean, val multi: Boolean)
    private val ORDER = compareByDescending<P> { it.multi }.thenComparingInt { it.from }.thenComparingInt { it.from - it.to }
        .thenComparingLong { it.i.start }.thenComparing { a, b -> a.i.ev.title.compareTo(b.i.ev.title) }

    /** [days] = the visible day offsets of the week, ascending (0 = Monday .. 6 = Sunday), e.g. 0..4 without weekend. */
    fun week(insts: List<Inst>, weekStart: LocalDate, days: List<Int>, zone: ZoneId = ZoneId.systemDefault()): List<Seg> =
        weeks(insts, weekStart, 1, days, zone).single()

    /** The rows of [n] weeks in a row, see [week]; which days an event covers is worked out only once. */
    fun weeks(insts: List<Inst>, first: LocalDate, n: Int, days: List<Int>, zone: ZoneId = ZoneId.systemDefault()): List<List<Seg>> {
        val day0 = first.toEpochDay()
        val starts = IntArray(insts.size) { (insts[it].startDay(zone).toEpochDay() - day0).toInt() }
        val ends = IntArray(insts.size) { (insts[it].endDay(zone).toEpochDay() - day0).toInt() }
        return List(n) { w ->
            val parts = ArrayList<P>()
            for ((k, i) in insts.withIndex()) {
                val s = starts[k] - w * 7
                val e = ends[k] - w * 7
                val a = days.indexOfFirst { it >= s }
                val b = days.indexOfLast { it <= e }
                if (a < 0 || b < a) continue        // not in this week, or only on hidden days
                parts += P(i, a, b, s < days[a], e > days[b], e > s)
            }
            parts.sortWith(ORDER)
            val lanes = mutableListOf<BooleanArray>()
            parts.map { p ->
                var lane = lanes.indexOfFirst { l -> (p.from..p.to).none { l[it] } }
                if (lane < 0) { lanes += BooleanArray(days.size); lane = lanes.size - 1 }
                for (c in p.from..p.to) lanes[lane][c] = true
                Seg(p.i, p.from, p.to, p.cl, p.cr, lane)
            }
        }
    }

    /** With room for [room] lanes: the segments to draw and, per column, how many are hidden ("+n"). */
    fun fit(segs: List<Seg>, cols: Int, room: Int): Pair<List<Seg>, IntArray> {
        val total = IntArray(cols)
        for (s in segs) for (c in s.from..s.to) total[c]++
        val over = segs.any { it.lane >= room }
        val max = if (over) (room - 1).coerceAtLeast(0) else room
        val shown = segs.filter { it.lane < max }
        for (s in shown) for (c in s.from..s.to) total[c]--
        return shown to total
    }
}

/** An event with a time in a day column: overlapping events share the width, this one is in column [col] of [cols]. */
data class Slot(val i: Inst, val col: Int, val cols: Int)

object DayLayout {
    /** Side-by-side columns for events that overlap (like Google), in the order of [list]. */
    fun slots(list: List<Inst>): List<Slot> {
        val order = list.indices.sortedWith(compareBy<Int> { list[it].start }.thenByDescending { list[it].end })
        val col = IntArray(list.size)
        val cols = IntArray(list.size)
        val cluster = ArrayList<Int>()          // events that overlap each other directly or through others
        var clusterEnd = Long.MIN_VALUE
        val colEnd = ArrayList<Long>()
        fun close() { for (k in cluster) cols[k] = colEnd.size; cluster.clear(); colEnd.clear() }
        for (k in order) {
            val i = list[k]
            val end = maxOf(i.end, i.start + 20 * 60_000)
            if (i.start >= clusterEnd) close()
            var c = colEnd.indexOfFirst { it <= i.start }
            if (c < 0) { c = colEnd.size; colEnd += end } else colEnd[c] = end
            col[k] = c
            cluster += k
            clusterEnd = maxOf(clusterEnd, end)
        }
        close()
        return list.indices.map { Slot(list[it], col[it], cols[it]) }
    }
}
