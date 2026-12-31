package de.bccfamilie.kalender

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * One event (what is inside the encrypted block, plus the server fields seq/by/deleted).
 * Timed: start/end = epoch milliseconds, shown in `tz`. All-day: start/end = epoch days (LocalDate.toEpochDay), end exclusive.
 * A changed single instance of a series is its own event with parent = series id and orig = the instance's original start.
 */
data class Ev(
    val id: String,
    val calendar: String,
    val title: String = "",
    val desc: String = "",
    val loc: String = "",
    val allDay: Boolean = false,
    val start: Long,
    val end: Long,
    val tz: String = ZoneId.systemDefault().id,
    val rrule: String? = null,
    val exdates: List<Long> = emptyList(),
    val parent: String? = null,
    val orig: Long? = null,
    val color: Int? = null,
    val reminders: List<Int> = emptyList(),     // minutes before the start (all-day: before 00:00 of the first day)
    val created: Long = 0,
    val updated: Long = 0,
    // not encrypted, from the server / local state
    val seq: Long = 0,
    val by: String = "",
    val deleted: Boolean = false,
) {
    val zone: ZoneId get() = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneId.systemDefault())
    val recurring: Boolean get() = !rrule.isNullOrBlank()

    /** Start of the event in ms (all-day: midnight in the device zone). */
    fun startMs(zone: ZoneId = ZoneId.systemDefault()): Long = if (allDay) dayMs(start, zone) else start
    fun endMs(zone: ZoneId = ZoneId.systemDefault()): Long = if (allDay) dayMs(end, zone) else end

    fun toJson(): String = JSONObject().apply {
        put("v", 1)
        put("title", title); put("desc", desc); put("loc", loc)
        put("allDay", allDay); put("start", start); put("end", end); put("tz", tz)
        rrule?.let { put("rrule", it) }
        if (exdates.isNotEmpty()) put("exdates", JSONArray(exdates))
        parent?.let { put("parent", it) }
        orig?.let { put("orig", it) }
        color?.let { put("color", it) }
        put("reminders", JSONArray(reminders))
        put("created", created); put("updated", updated)
    }.toString()

    companion object {
        fun newId(): String = UUID.randomUUID().toString().replace("-", "")

        fun fromJson(id: String, calendar: String, s: String, seq: Long = 0, by: String = "", deleted: Boolean = false): Ev {
            val o = JSONObject(s)
            fun longs(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getLong(it) } } ?: emptyList()
            return Ev(
                id = id, calendar = calendar,
                title = o.optString("title"), desc = o.optString("desc"), loc = o.optString("loc"),
                allDay = o.optBoolean("allDay"), start = o.getLong("start"), end = o.getLong("end"),
                tz = o.optString("tz", ZoneId.systemDefault().id),
                rrule = o.optString("rrule").ifBlank { null },
                exdates = longs("exdates"),
                parent = o.optString("parent").ifBlank { null },
                orig = if (o.has("orig")) o.getLong("orig") else null,
                color = if (o.has("color")) o.getInt("color") else null,
                reminders = longs("reminders").map { it.toInt() },
                created = o.optLong("created"), updated = o.optLong("updated"),
                seq = seq, by = by, deleted = deleted,
            )
        }

        fun dayMs(epochDay: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
            LocalDate.ofEpochDay(epochDay).atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

/** One occurrence on the screen. start/end in ms (all-day: local midnights). orig = original start of the instance (event units). */
data class Inst(val ev: Ev, val start: Long, val end: Long, val orig: Long) {
    val allDay get() = ev.allDay
    val key get() = "${ev.id}@$orig"
    fun startDay(zone: ZoneId = ZoneId.systemDefault()): LocalDate = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
    /** Last day it covers (end is exclusive). */
    fun endDay(zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(maxOf(start, end - 1)).atZone(zone).toLocalDate()
}

data class Member(val user: String, val role: String)

/** A calendar the person can see. name/color/family come from the encrypted block. */
data class Cal(
    val id: String,
    val owner: String,
    val role: String,              // owner | editor | reader
    val name: String,
    val color: Int,
    val family: Boolean,           // "Familie": shared with every family member automatically
    val members: List<Member>,
    val key: ByteArray,            // calendar key (decrypted)
    val local: Boolean = false,    // holidays: only on the phone, read-only
) {
    val writable get() = role == "owner" || role == "editor"
    val shared get() = members.size > 1

    fun metaJson(): String = JSONObject().put("v", 1).put("name", name).put("color", color).put("family", family).toString()
}

/** Google Calendar's event colors (Tomate, Flamingo, …) - also used for calendars. */
val PALETTE: List<Pair<String, Int>> = listOf(
    "Tomate" to 0xFFD50000.toInt(), "Flamingo" to 0xFFE67C73.toInt(), "Mandarine" to 0xFFF4511E.toInt(),
    "Banane" to 0xFFF6BF26.toInt(), "Salbei" to 0xFF33B679.toInt(), "Basilikum" to 0xFF0B8043.toInt(),
    "Pfau" to 0xFF039BE5.toInt(), "Heidelbeere" to 0xFF3F51B5.toInt(), "Lavendel" to 0xFF7986CB.toInt(),
    "Traube" to 0xFF8E24AA.toInt(), "Graphit" to 0xFF616161.toInt(),
)
