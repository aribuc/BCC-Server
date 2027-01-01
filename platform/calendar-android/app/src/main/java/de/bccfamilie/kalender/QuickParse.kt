package de.bccfamilie.kalender

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/**
 * "Dentist tomorrow 3 pm", "Fri 18:30-20:00 cinema", "12.12. Christmas party", "next Monday 9 am parents' evening 2 hours",
 * "every Tuesday 17:00 gymnastics", and the same in German: "Morgen 15 Uhr Zahnarzt", "jeden Dienstag 17 Uhr Turnen".
 * The rest of the text is the title.
 */
object QuickParse {
    data class Result(
        val title: String,
        val date: LocalDate,
        val start: LocalTime?,          // null = all-day
        val end: LocalTime?,
        val days: Int = 1,              // all-day length
        val weekly: DayOfWeek? = null,  // "jeden Dienstag"
    )

    private val DAYS = buildMap {
        listOf("monday mon montag mo", "tuesday tue tues dienstag di", "wednesday wed mittwoch mi", "thursday thu thurs donnerstag do",
            "friday fri freitag fr", "saturday sat samstag sa", "sunday sun sonntag so")
            .forEachIndexed { i, names -> names.split(' ').forEach { put(it, DayOfWeek.of(i + 1)) } }
    }
    private val SURE = setOf("mon", "tue", "thu", "fri")    // short, but hardly ever another word ("sun", "sat" and "wed" are)
    private val MONTHS = buildMap {
        listOf("january jan januar", "february feb februar", "march mar märz", "april apr", "may mai", "june jun juni", "july jul juli", "august aug",
            "september sep sept", "october oct oktober okt", "november nov", "december dec dezember dez")
            .forEachIndexed { i, names -> names.split(' ').forEach { put(it, i + 1) } }
    }

    private val DAY_NUMBER = Regex("""^\d{1,2}(\.|st|nd|rd|th)?$""")
    private val BEFORE = setOf("um", "ab", "at", "from")
    private val UNTIL = setOf("bis", "-", "to", "till", "until")
    private val TIME = Regex("""^(\d{1,2})(?:[:.](\d{2}))?(uhr|am|pm)?$""")

    fun parse(input: String, today: LocalDate = LocalDate.now()): Result {
        val words = input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
        var date: LocalDate? = null
        var start: LocalTime? = null
        var end: LocalTime? = null
        var weekly: DayOfWeek? = null
        var allDay = false
        var durMin: Int? = null
        val title = mutableListOf<String>()
        var i = 0
        fun w(k: Int) = words.getOrNull(k)?.lowercase()?.trim(',', ';')

        fun timeAt(k: Int): Pair<LocalTime, Int>? {
            // "15", "15:30", "15 Uhr", "um 15", "3 pm", "3:30pm", "at 15"
            val a = w(k) ?: return null
            val m = TIME.matchEntire(a) ?: return null
            val own = m.groupValues[3]
            val next = w(k + 1)?.takeIf { own.isEmpty() && (it == "uhr" || it == "am" && DAYS[w(k + 2)?.trimEnd('.')] == null || it == "pm") }
            val unit = own.ifEmpty { next ?: "" }
            if (unit.isEmpty() && !a.contains(':') && w(k - 1) !in BEFORE) return null
            var h = m.groupValues[1].toInt()
            val min = m.groupValues[2].ifEmpty { "0" }.toInt()
            if (h > 24 || min > 59) return null
            if (unit == "pm" && h < 12) h += 12
            if (unit == "am" && h == 12) h = 0
            return LocalTime.of(h % 24, min) to (if (next != null) 2 else 1)
        }

        while (i < words.size) {
            val x = w(i)!!
            val at = i
            // date words
            when {
                x == "today" || x == "heute" -> { date = today; i++; continue }
                (x == "tomorrow" || x == "morgen") && date == null -> { date = today.plusDays(1); i++; continue }
                x == "übermorgen" || x == "uebermorgen" -> { date = today.plusDays(2); i++; continue }
                x == "all" && w(i + 1) == "day" -> { allDay = true; i += 2; continue }
                x == "all-day" || x == "ganztägig" || x == "ganztaegig" || x == "ganztags" -> { allDay = true; i++; continue }
                (x == "next" || x == "on" || x == "nächsten" || x == "naechsten" || x == "nächster" || x == "kommenden" || x == "am") && DAYS[w(i + 1)?.trimEnd('.')] != null -> {
                    val d = DAYS[w(i + 1)!!.trimEnd('.')]!!
                    date = if (x == "am" || x == "on") today.with(TemporalAdjusters.nextOrSame(d)) else today.with(TemporalAdjusters.next(d))
                    i += 2; continue
                }
                (x == "every" || x == "jeden" || x == "jede" || x == "immer") && DAYS[w(i + 1)?.trimEnd('.', 's')] != null -> {
                    val d = DAYS[w(i + 1)!!.trimEnd('.', 's')]!!
                    weekly = d; date = today.with(TemporalAdjusters.nextOrSame(d)); i += 2; continue
                }
                DAYS[x.trimEnd('.')] != null && date == null && (x.length > 3 || x in SURE || x.endsWith(".") || i == 0) -> {
                    date = today.with(TemporalAdjusters.nextOrSame(DAYS[x.trimEnd('.')]!!)); i++; continue
                }
            }
            // 12.12. / 12.12.2026
            Regex("""^(\d{1,2})\.(\d{1,2})\.(\d{2,4})?$""").matchEntire(x)?.let { m ->
                val d = m.groupValues[1].toInt(); val mo = m.groupValues[2].toInt()
                var y = m.groupValues[3].toIntOrNull() ?: today.year
                if (y < 100) y += 2000
                runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let { dd ->
                    date = if (m.groupValues[3].isEmpty() && dd < today) dd.plusYears(1) else dd
                    i++; return@let
                }
            }
            if (i != at) continue
            // "3. Mai", "3 May", "3rd May", "May 3"
            val order = when {
                DAY_NUMBER.matches(x) && MONTHS[w(i + 1)] != null -> x to w(i + 1)!!
                MONTHS[x] != null && DAY_NUMBER.matches(w(i + 1) ?: "") && w(i + 2) !in setOf("uhr", "am", "pm") -> w(i + 1)!! to x
                else -> null
            }
            if (order != null) runCatching { LocalDate.of(today.year, MONTHS[order.second]!!, order.first.filter { it.isDigit() }.toInt()) }.getOrNull()?.let { dd ->
                date = if (dd < today) dd.plusYears(1) else dd
                i += 2
            }
            if (i != at) continue
            // "at" before a time
            if (x in BEFORE && timeAt(i + 1) != null) { i++; continue }
            // time range "18-20 uhr", "18:30-20:00"
            Regex("""^(\d{1,2})(?:[:.](\d{2}))?-(\d{1,2})(?:[:.](\d{2}))?(uhr)?$""").matchEntire(x)?.let { m ->
                val h1 = m.groupValues[1].toInt(); val h2 = m.groupValues[3].toInt()
                if (h1 <= 24 && h2 <= 24) {
                    start = LocalTime.of(h1 % 24, m.groupValues[2].ifEmpty { "0" }.toInt().coerceAtMost(59))
                    end = LocalTime.of(h2 % 24, m.groupValues[4].ifEmpty { "0" }.toInt().coerceAtMost(59))
                    i += if (w(i + 1) == "uhr") 2 else 1
                }
            }
            if (i != at) continue
            if (start == null) timeAt(i)?.let { (t, n) ->
                start = t; i += n
                if (w(i) in UNTIL) timeAt(i + 1)?.let { (t2, n2) -> end = t2; i += 1 + n2 }
                    ?: Regex("""^(\d{1,2})(?:[:.](\d{2}))?$""").matchEntire(w(i + 1) ?: "")?.let { m2 ->
                        end = LocalTime.of(m2.groupValues[1].toInt() % 24, m2.groupValues[2].ifEmpty { "0" }.toInt()); i += 2
                    }
            }
            if (i != at) continue
            // duration "2 stunden", "90 minuten", "1,5 std"
            Regex("""^(\d+(?:[,.]\d)?)$""").matchEntire(x)?.let { m ->
                val unit = w(i + 1)
                val v = m.groupValues[1].replace(',', '.').toDouble()
                when (unit) {
                    "hours", "hour", "stunden", "stunde", "std", "std.", "h" -> { durMin = (v * 60).toInt(); i += 2 }
                    "minutes", "minuten", "min", "min." -> { durMin = v.toInt(); i += 2 }
                    "days", "tage" -> if (start == null) { allDay = true; durMin = (v * 1440).toInt(); i += 2 }
                }
            }
            if (i != at) continue
            title += words[i]
            i++
        }
        val d = date ?: today
        if (start != null && end == null) end = start.plusMinutes((durMin ?: 60).toLong()).let { if (it < start) LocalTime.of(23, 59) else it }
        val t = title.joinToString(" ").trim().replaceFirstChar { it.uppercase() }.ifEmpty { "(No title)" }
        return if (allDay || start == null) Result(t, d, null, null, days = ((durMin ?: 1440) / 1440).coerceAtLeast(1), weekly = weekly)
        else Result(t, d, start, end, weekly = weekly)
    }
}
