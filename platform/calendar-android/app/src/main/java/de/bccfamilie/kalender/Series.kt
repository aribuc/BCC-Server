package de.bccfamilie.kalender

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

enum class Scope { THIS, FOLLOWING, ALL }

/**
 * Changes to a recurring series, like Google: only this instance, this and the following, or all.
 * Pure functions (no Android) - they return the changes for [Store.apply].
 */
object Series {
    /** The series an instance belongs to (itself, or the parent of an override). */
    fun seriesOf(i: Inst, events: Collection<Ev>): Ev? =
        if (i.ev.parent != null) events.firstOrNull { it.id == i.ev.parent } else i.ev.takeIf { it.recurring }

    fun isSeries(i: Inst, events: Collection<Ev>) = seriesOf(i, events) != null

    private fun overrides(series: Ev, events: Collection<Ev>) = events.filter { it.parent == series.id && !it.deleted }

    /** Day of an event value (all-day: epoch day; timed: local day in the event's zone). */
    private fun dayOf(v: Long, allDay: Boolean, zone: ZoneId): LocalDate =
        if (allDay) LocalDate.ofEpochDay(v) else Instant.ofEpochMilli(v).atZone(zone).toLocalDate()

    /** The editor's draft (dates of the edited instance) moved onto another day, keeping times and length. */
    private fun onDay(draft: Ev, day: LocalDate): Ev = if (draft.allDay) {
        val len = draft.end - draft.start
        draft.copy(start = day.toEpochDay(), end = day.toEpochDay() + len)
    } else {
        val z = draft.zone
        val t = Instant.ofEpochMilli(draft.start).atZone(z).toLocalTime()
        val s = day.atTime(t).atZone(z).toInstant().toEpochMilli()
        draft.copy(start = s, end = s + (draft.end - draft.start))
    }

    private fun sameTiming(a: Ev, b: Ev): Boolean {
        if (a.allDay != b.allDay || a.tz != b.tz) return false
        if (a.allDay) return true
        val ta = Instant.ofEpochMilli(a.start).atZone(a.zone).toLocalTime()
        val tb = Instant.ofEpochMilli(b.start).atZone(b.zone).toLocalTime()
        return ta == tb
    }

    private fun withUntil(series: Ev, orig: Long): Ev {
        val r = Rule.parse(series.rrule, series.zone) ?: return series
        val before = Recurrence.countBefore(series, orig)
        val r2 = if (r.count != null) r.copy(count = before.coerceAtLeast(1), until = null) else r.copy(until = Recurrence.dayBefore(series, orig))
        return series.copy(rrule = r2.format())
    }

    /**
     * Save an edited instance. draft = the series (or override) with the instance's dates and the user's changes.
     */
    fun save(i: Inst, draft: Ev, scope: Scope, events: Collection<Ev>): List<Change> {
        val series = seriesOf(i, events) ?: return listOf(Change.Put(draft))
        val origDay = dayOf(i.orig, series.allDay, series.zone)
        if (draft.calendar != series.calendar) {
            // moving to another calendar always moves the whole series
            val base = save(i, draft.copy(calendar = series.calendar), Scope.ALL, events).map {
                when (it) { is Change.Put -> Change.Put(it.ev.copy(calendar = draft.calendar)); else -> it }
            }
            val gone = base.filterIsInstance<Change.Del>().map { it.ev.id }.toSet()
            return base + overrides(series, events).filter { it.id !in gone }.map { Change.Put(it.copy(calendar = draft.calendar)) }
        }
        when (scope) {
            Scope.THIS -> {
                val one = draft.copy(rrule = null, exdates = emptyList())
                return listOf(Change.Put(
                    if (i.ev.parent != null) one.copy(id = i.ev.id, parent = i.ev.parent, orig = i.ev.orig, created = i.ev.created)
                    else one.copy(id = Ev.newId(), parent = series.id, orig = i.orig, created = 0)
                ))
            }
            Scope.ALL -> {
                val firstDay = dayOf(series.start, series.allDay, series.zone)
                val shift = ChronoUnit.DAYS.between(origDay, dayOf(draft.start, draft.allDay, draft.zone))
                val moved = onDay(draft, firstDay.plusDays(shift))
                val keep = sameTiming(series, draft) && draft.rrule == series.rrule && shift == 0L
                val out = mutableListOf<Change>(Change.Put(moved.copy(id = series.id, parent = null, orig = null, created = series.created,
                    exdates = if (keep) series.exdates else emptyList())))
                if (!keep) overrides(series, events).forEach { out += Change.Del(it) }
                if (draft.rrule == null) overrides(series, events).forEach { o -> if (out.none { it is Change.Del && it.ev.id == o.id }) out += Change.Del(o) }
                return out
            }
            Scope.FOLLOWING -> {
                if (Recurrence.countBefore(series, i.orig) == 0) return save(i, draft, Scope.ALL, events)
                val out = mutableListOf<Change>(Change.Put(withUntil(series, i.orig)))
                val r = Rule.parse(draft.rrule, draft.zone)
                val oldR = Rule.parse(series.rrule, series.zone)
                val rest = if (r != null && oldR?.count != null && draft.rrule == series.rrule)
                    r.copy(count = (oldR.count - Recurrence.countBefore(series, i.orig)).coerceAtLeast(1)).format() else draft.rrule
                val keep = sameTiming(series, draft)
                val newId = Ev.newId()
                out += Change.Put(draft.copy(id = newId, parent = null, orig = null, created = 0, rrule = rest,
                    exdates = if (keep) series.exdates.filter { it > i.orig } else emptyList()))
                for (o in overrides(series, events)) {
                    if ((o.orig ?: 0) < i.orig) continue
                    out += Change.Del(o)
                    if (keep && rest != null) out += Change.Put(o.copy(id = Ev.newId(), parent = newId, created = 0))
                }
                return out
            }
        }
    }

    fun delete(i: Inst, scope: Scope, events: Collection<Ev>): List<Change> {
        val series = seriesOf(i, events) ?: return listOf(Change.Del(i.ev))
        return when (scope) {
            Scope.THIS -> buildList {
                if (i.ev.parent != null) add(Change.Del(i.ev))
                add(Change.Put(series.copy(exdates = (series.exdates + i.orig).distinct())))
            }
            Scope.FOLLOWING -> if (Recurrence.countBefore(series, i.orig) == 0) delete(i, Scope.ALL, events)
                else listOf(Change.Put(withUntil(series, i.orig))) + overrides(series, events).filter { (it.orig ?: 0) >= i.orig }.map { Change.Del(it) }
            Scope.ALL -> listOf(Change.Del(series)) + overrides(series, events).map { Change.Del(it) }
        }
    }

    /** The draft for editing an instance: the event with this instance's dates. */
    fun draftOf(i: Inst, events: Collection<Ev>): Ev {
        if (i.ev.parent != null) {
            val s = seriesOf(i, events)
            return i.ev.copy(rrule = s?.rrule)
        }
        if (!i.ev.recurring) return i.ev
        val e = i.ev
        return if (e.allDay) e.copy(start = i.orig, end = i.orig + (e.end - e.start)) else e.copy(start = i.orig, end = i.orig + (e.end - e.start))
    }
}
