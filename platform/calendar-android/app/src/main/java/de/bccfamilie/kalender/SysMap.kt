package de.bccfamilie.kalender

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** An event as Android's calendar (CalendarContract.Events) stores it. */
data class SysRow(
    val title: String,
    val desc: String,
    val loc: String,
    val allDay: Boolean,
    val dtstart: Long,
    val dtend: Long?,            // single events
    val duration: String?,       // recurring events (RFC 2445, e.g. P3600S, P1D)
    val tz: String,
    val rrule: String?,
    val exdate: String?,
    val origSyncId: String?,     // override of a series instance
    val origTime: Long?,
    val origAllDay: Boolean,
    val color: Int?,
    val cancelled: Boolean = false,
) {
    /** Fingerprint of what we wrote - unchanged fingerprint = nothing to write. */
    fun hash(calendar: String): String = MessageDigest.getInstance("SHA-256")
        .digest(listOf(calendar, title, desc, loc, allDay, dtstart, dtend, duration, tz, rrule, exdate, origSyncId, origTime, origAllDay, color)
            .joinToString("\u0001").toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
}

/** Conversion between BCC events and Android calendar rows. Pure (no Android), unit-tested. */
object SysMap {
    private const val DAY = 86_400_000L
    private val UTC_DT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
    private val DATE = DateTimeFormatter.BASIC_ISO_DATE

    fun toSys(ev: Ev): SysRow {
        val rec = ev.recurring
        val (start, end, tz) = if (ev.allDay) Triple(ev.start * DAY, ev.end * DAY, "UTC") else Triple(ev.start, ev.end, ev.tz)
        val dur = if (ev.allDay) "P${(ev.end - ev.start).coerceAtLeast(1)}D" else "P${((ev.end - ev.start) / 1000).coerceAtLeast(0)}S"
        return SysRow(
            title = ev.title, desc = ev.desc, loc = ev.loc, allDay = ev.allDay,
            dtstart = start, dtend = if (rec) null else end, duration = if (rec) dur else null, tz = tz,
            rrule = if (rec) sysRule(ev) else null,
            exdate = if (rec && ev.exdates.isNotEmpty()) ev.exdates.sorted().joinToString(",") { exd(it, ev.allDay) } else null,
            origSyncId = ev.parent,
            origTime = ev.orig?.let { if (ev.allDay) it * DAY else it },
            origAllDay = ev.parent != null && ev.allDay,
            color = ev.color,
        )
    }

    /** RRULE for Android: UNTIL as a UTC time (end of the last day) for timed events, a date for all-day ones. */
    private fun sysRule(ev: Ev): String {
        val r = Rule.parse(ev.rrule, ev.zone) ?: return ev.rrule!!
        val u = r.until ?: return r.format()
        val base = r.copy(until = null).format()
        val until = if (ev.allDay) u.format(DATE)
            else u.plusDays(1).atStartOfDay(ev.zone).minusSeconds(1).withZoneSameInstant(ZoneOffset.UTC).format(UTC_DT)
        return "$base;UNTIL=$until"
    }

    private fun exd(v: Long, allDay: Boolean) =
        if (allDay) LocalDate.ofEpochDay(v).format(DATE) else Instant.ofEpochMilli(v).atZone(ZoneOffset.UTC).format(UTC_DT)

    /**
     * A row another app wrote or changed, as a BCC event. [base] = our event it replaces (keeps id, calendar,
     * reminders, color; the row's calendar wins); new rows get [newId] and the default reminders.
     */
    fun fromSys(r: SysRow, calendar: String, base: Ev?, newId: String, parentAllDay: Boolean? = null, defaults: (Boolean) -> List<Int> = { emptyList() }): Ev {
        val allDay = r.allDay
        val zoneId = if (allDay) ZoneId.systemDefault().id else r.tz.ifBlank { ZoneId.systemDefault().id }
        val zone = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault())
        val len = r.dtend?.let { it - r.dtstart } ?: durationMs(r.duration) ?: if (allDay) DAY else 3_600_000L
        val start = if (allDay) Math.floorDiv(r.dtstart, DAY) else r.dtstart
        val end = if (allDay) start + (len / DAY).coerceAtLeast(1) else r.dtstart + len.coerceAtLeast(0)
        val rule = r.rrule?.takeIf { it.isNotBlank() }?.let { Rule.parse(it, zone)?.format() ?: it }
        val ex = r.exdate?.split(",")?.mapNotNull { parseExdate(it.trim(), allDay, zone) }?.distinct() ?: emptyList()
        val pAll = parentAllDay ?: r.origAllDay
        return Ev(
            id = base?.id ?: newId, calendar = calendar,
            title = r.title, desc = r.desc, loc = r.loc, allDay = allDay, start = start, end = end, tz = zoneId,
            rrule = if (r.origSyncId != null) null else rule, exdates = if (rule != null && r.origSyncId == null) ex else emptyList(),
            parent = r.origSyncId, orig = r.origTime?.let { if (pAll) Math.floorDiv(it, DAY) else it },
            color = base?.color, reminders = base?.reminders ?: defaults(allDay), created = base?.created ?: 0,
        )
    }

    /** RFC 2445 duration (P1D, P2W, PT1H30M, P3600S, -P…) in ms; null when unreadable. */
    fun durationMs(d: String?): Long? {
        if (d.isNullOrBlank()) return null
        val m = Regex("^([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$").find(d.trim().uppercase()) ?: return null
        val g = m.groupValues
        fun n(i: Int) = g[i].toLongOrNull() ?: 0L
        val ms = ((n(2) * 7 + n(3)) * 24 * 3600 + n(4) * 3600 + n(5) * 60 + n(6)) * 1000
        return if (g[1] == "-") -ms else ms
    }

    /** One EXDATE value: 20261201T090000Z, 20261201T100000 (local, optionally "Zone;…"), or 20261201. */
    fun parseExdate(v: String, allDay: Boolean, zone: ZoneId): Long? = runCatching {
        val (z, s) = if (';' in v) runCatching { ZoneId.of(v.substringBefore(';')) }.getOrDefault(zone) to v.substringAfter(';') else zone to v
        when {
            s.length == 8 -> LocalDate.parse(s, DATE).let { if (allDay) it.toEpochDay() else it.atStartOfDay(z).toInstant().toEpochMilli() }
            s.endsWith("Z") -> LocalDateTime.parse(s.take(15), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")).toInstant(ZoneOffset.UTC).toEpochMilli()
                .let { if (allDay) Math.floorDiv(it, DAY) else it }
            else -> LocalDateTime.parse(s.take(15), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")).atZone(z).toInstant().toEpochMilli()
                .let { if (allDay) Math.floorDiv(it, DAY) else it }
        }
    }.getOrNull()
}
