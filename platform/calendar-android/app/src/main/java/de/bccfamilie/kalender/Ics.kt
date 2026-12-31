package de.bccfamilie.kalender

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** iCalendar (.ics) import (Google Kalender export) and export. */
object Ics {
    /** An imported event: ev has no real id/calendar yet; uid + recurrenceId tie overrides to their series. */
    data class Item(val uid: String, val recurrenceId: Long?, val ev: Ev)
    data class Parsed(val name: String?, val items: List<Item>)

    private data class Prop(val name: String, val params: Map<String, String>, val value: String)

    private fun unfold(text: String): List<String> {
        val out = mutableListOf<String>()
        for (raw in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            if ((raw.startsWith(" ") || raw.startsWith("\t")) && out.isNotEmpty()) out[out.size - 1] = out.last() + raw.substring(1)
            else if (raw.isNotEmpty()) out += raw
        }
        return out
    }

    private fun prop(line: String): Prop? {
        // the value starts after the first ':' that is not inside a quoted parameter
        var q = false
        var colon = -1
        for ((i, ch) in line.withIndex()) {
            if (ch == '"') q = !q
            if (ch == ':' && !q) { colon = i; break }
        }
        if (colon < 0) return null
        val head = line.substring(0, colon).split(';')
        val params = head.drop(1).mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].uppercase() to it[1].trim('"') } }.toMap()
        return Prop(head[0].uppercase(), params, line.substring(colon + 1))
    }

    fun unescape(s: String) = ESC.replace(s) { m -> if (m.groupValues[1].equals("n", true)) "\n" else m.groupValues[1] }
    private val ESC = Regex("\\\\([nN,;\\\\])")       // in one go: a backslash before "neu" is no new line
    fun escape(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")

    fun zoneOf(tzid: String?): ZoneId {
        if (tzid.isNullOrBlank()) return ZoneId.systemDefault()
        runCatching { return ZoneId.of(tzid) }
        // "/mozilla.org/20050126_1/Europe/Berlin" and similar
        val parts = tzid.split('/')
        if (parts.size >= 2) runCatching { return ZoneId.of(parts.takeLast(2).joinToString("/")) }
        WINDOWS[tzid]?.let { return ZoneId.of(it) }
        return ZoneId.systemDefault()
    }

    private val WINDOWS = mapOf(
        "W. Europe Standard Time" to "Europe/Berlin", "Central Europe Standard Time" to "Europe/Budapest",
        "Romance Standard Time" to "Europe/Paris", "GMT Standard Time" to "Europe/London", "UTC" to "UTC",
        "E. Europe Standard Time" to "Europe/Chisinau", "Eastern Standard Time" to "America/New_York",
        "Pacific Standard Time" to "America/Los_Angeles", "Central Standard Time" to "America/Chicago",
    )

    /** (value in event units, allDay, zone) */
    private fun time(p: Prop, fallbackZone: ZoneId): Triple<Long, Boolean, ZoneId> {
        val v = p.value.trim()
        if (p.params["VALUE"] == "DATE" || v.length == 8) {
            return Triple(LocalDate.parse(v.take(8), DateTimeFormatter.BASIC_ISO_DATE).toEpochDay(), true, fallbackZone)
        }
        val local = LocalDateTime.parse(v.take(15), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
        return if (v.endsWith("Z")) Triple(local.toInstant(ZoneOffset.UTC).toEpochMilli(), false, p.params["TZID"]?.let { zoneOf(it) } ?: fallbackZone)
        else {
            val z = zoneOf(p.params["TZID"])
            Triple(local.atZone(z).toInstant().toEpochMilli(), false, z)
        }
    }

    private fun duration(s: String): Duration? = runCatching {
        // ICS allows "P1W" and "P1DT2H"; java.time wants weeks as days
        val w = Regex("^([+-]?)P(\\d+)W$").matchEntire(s.trim())
        if (w != null) Duration.ofDays(w.groupValues[2].toLong() * 7).let { if (w.groupValues[1] == "-") it.negated() else it }
        else Duration.parse(s.trim())
    }.getOrNull()

    fun parse(text: String, zone: ZoneId = ZoneId.systemDefault()): Parsed {
        var name: String? = null
        val items = mutableListOf<Item>()
        var cur: MutableList<Prop>? = null
        var alarm: MutableList<Prop>? = null
        val alarms = mutableListOf<List<Prop>>()
        for (line in unfold(text)) {
            val p = prop(line) ?: continue
            when {
                p.name == "BEGIN" && p.value.equals("VEVENT", true) -> { cur = mutableListOf(); alarms.clear() }
                p.name == "BEGIN" && p.value.equals("VALARM", true) && cur != null -> alarm = mutableListOf()
                p.name == "END" && p.value.equals("VALARM", true) -> { alarm?.let { alarms += it }; alarm = null }
                p.name == "END" && p.value.equals("VEVENT", true) -> {
                    cur?.let { props -> event(props, alarms.toList(), zone)?.let { items += it } }
                    cur = null
                }
                alarm != null -> alarm += p
                cur != null -> cur += p
                p.name == "X-WR-CALNAME" -> name = unescape(p.value)
            }
        }
        return Parsed(name, items)
    }

    private fun event(props: List<Prop>, alarms: List<List<Prop>>, zone: ZoneId): Item? {
        fun one(n: String) = props.firstOrNull { it.name == n }
        if (one("STATUS")?.value.equals("CANCELLED", true) && one("RECURRENCE-ID") == null) return null
        val ds = one("DTSTART") ?: return null
        val (start, allDay, ez) = runCatching { time(ds, zone) }.getOrNull() ?: return null
        val end = one("DTEND")?.let { runCatching { time(it, ez).first }.getOrNull() }
            ?: one("DURATION")?.let { duration(it.value) }?.let { d -> if (allDay) start + d.toDays().coerceAtLeast(1) else start + d.toMillis() }
            ?: if (allDay) start + 1 else start
        val ex = props.filter { it.name == "EXDATE" }.flatMap { p ->
            p.value.split(',').mapNotNull { v -> runCatching { time(Prop("EXDATE", p.params, v), ez).first }.getOrNull() }
        }
        val reminders = alarms.mapNotNull { a ->
            val t = a.firstOrNull { it.name == "TRIGGER" } ?: return@mapNotNull null
            if (t.params["VALUE"] == "DATE-TIME" || t.params["RELATED"] == "END") return@mapNotNull null
            // negative = after the start (all-day "am Tag um 9:00" is PT9H)
            duration(t.value)?.let { (-it.toMinutes()).toInt().coerceAtLeast(if (allDay) -1439 else 0) }
        }.distinct().sorted()
        val rid = one("RECURRENCE-ID")?.let { runCatching { time(it, ez).first }.getOrNull() }
        val ev = Ev(
            id = "", calendar = "",
            title = unescape(one("SUMMARY")?.value ?: ""), desc = unescape(one("DESCRIPTION")?.value ?: ""),
            loc = unescape(one("LOCATION")?.value ?: ""),
            allDay = allDay, start = start, end = maxOf(end, if (allDay) start + 1 else start),
            tz = ez.id,
            rrule = if (rid == null) one("RRULE")?.value?.let { Rule.parse(it, ez)?.format() } else null,
            exdates = ex, reminders = reminders,
            created = System.currentTimeMillis(), updated = System.currentTimeMillis(),
            deleted = one("STATUS")?.value.equals("CANCELLED", true),
        )
        return Item(one("UID")?.value ?: java.util.UUID.randomUUID().toString(), rid, ev)
    }

    // ---------------------------------------------------------------- export
    private val LOCAL = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    private fun fold(line: String): String {
        if (line.length <= 74) return line
        return line.chunked(73).joinToString("\r\n ")
    }

    private fun dt(name: String, v: Long, allDay: Boolean, zone: ZoneId) =
        if (allDay) "$name;VALUE=DATE:" + LocalDate.ofEpochDay(v).format(DateTimeFormatter.BASIC_ISO_DATE)
        else "$name;TZID=${zone.id}:" + Instant.ofEpochMilli(v).atZone(zone).format(LOCAL)

    fun export(calName: String, events: Collection<Ev>): String {
        val now = Instant.now().atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
        val l = mutableListOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//BCC//Kalender//DE", "CALSCALE:GREGORIAN", "X-WR-CALNAME:" + escape(calName))
        val byId = events.associateBy { it.id }
        for (e in events.filter { !it.deleted }) {
            val z = e.zone
            l += "BEGIN:VEVENT"
            l += "UID:" + (e.parent ?: e.id) + "@bcc-kalender"
            l += "DTSTAMP:$now"
            l += dt("DTSTART", e.start, e.allDay, z)
            l += dt("DTEND", e.end, e.allDay, z)
            if (e.parent != null && e.orig != null) {
                val p = byId[e.parent]
                l += dt("RECURRENCE-ID", e.orig, p?.allDay ?: e.allDay, p?.zone ?: z)
            }
            e.rrule?.let { rr ->
                val r = Rule.parse(rr, z)
                // timed series: UNTIL must be UTC
                l += "RRULE:" + if (r?.until != null && !e.allDay) r.copy(until = null).format() + ";UNTIL=" + Recurrence.untilUtc(r.until, z) else rr
            }
            if (e.exdates.isNotEmpty()) l += if (e.allDay) "EXDATE;VALUE=DATE:" + e.exdates.joinToString(",") { LocalDate.ofEpochDay(it).format(DateTimeFormatter.BASIC_ISO_DATE) }
                else "EXDATE;TZID=${z.id}:" + e.exdates.joinToString(",") { Instant.ofEpochMilli(it).atZone(z).format(LOCAL) }
            l += "SUMMARY:" + escape(e.title)
            if (e.loc.isNotBlank()) l += "LOCATION:" + escape(e.loc)
            if (e.desc.isNotBlank()) l += "DESCRIPTION:" + escape(e.desc)
            for (m in e.reminders) {
                l += listOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:" + escape(e.title), if (m >= 0) "TRIGGER:-PT${m}M" else "TRIGGER:PT${-m}M", "END:VALARM")
            }
            l += "END:VEVENT"
        }
        l += "END:VCALENDAR"
        return l.joinToString("\r\n") { fold(it) } + "\r\n"
    }
}
