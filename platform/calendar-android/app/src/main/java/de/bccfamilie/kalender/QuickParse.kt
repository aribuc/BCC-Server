package de.bccfamilie.kalender

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/**
 * "Morgen 15 Uhr Zahnarzt", "Fr 18:30-20 Uhr Kino", "12.12. Weihnachtsfeier", "übermorgen ganztägig Ausflug",
 * "nächsten Montag 9 Uhr Elternabend 2 Stunden", "jeden Dienstag 17 Uhr Turnen". The rest of the text is the title.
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

    private val DAYS = listOf(
        "montag" to DayOfWeek.MONDAY, "mo" to DayOfWeek.MONDAY, "dienstag" to DayOfWeek.TUESDAY, "di" to DayOfWeek.TUESDAY,
        "mittwoch" to DayOfWeek.WEDNESDAY, "mi" to DayOfWeek.WEDNESDAY, "donnerstag" to DayOfWeek.THURSDAY, "do" to DayOfWeek.THURSDAY,
        "freitag" to DayOfWeek.FRIDAY, "fr" to DayOfWeek.FRIDAY, "samstag" to DayOfWeek.SATURDAY, "sa" to DayOfWeek.SATURDAY,
        "sonntag" to DayOfWeek.SUNDAY, "so" to DayOfWeek.SUNDAY,
    ).toMap()
    private val MONTHS = listOf("januar", "februar", "märz", "april", "mai", "juni", "juli", "august", "september", "oktober", "november", "dezember")

    private val TIME = Regex("""^(\d{1,2})(?:[:.](\d{2}))?(?:\s*uhr)?$""")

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
            // "15", "15:30", "15 Uhr", "15.30 Uhr", "um 15"
            val a = w(k) ?: return null
            val hasUhr = w(k + 1) == "uhr"
            val m = TIME.matchEntire(a) ?: return null
            if (!hasUhr && !a.contains(':') && !a.endsWith("uhr") && w(k - 1) != "um" && w(k - 1) != "ab") return null
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].ifEmpty { "0" }.toInt()
            if (h > 24 || min > 59) return null
            return LocalTime.of(h % 24, min) to (if (hasUhr) 2 else 1)
        }

        while (i < words.size) {
            val x = w(i)!!
            val at = i
            // date words
            when {
                x == "heute" -> { date = today; i++; continue }
                x == "morgen" && date == null -> { date = today.plusDays(1); i++; continue }
                x == "übermorgen" || x == "uebermorgen" -> { date = today.plusDays(2); i++; continue }
                x == "ganztägig" || x == "ganztaegig" || x == "ganztags" -> { allDay = true; i++; continue }
                (x == "nächsten" || x == "naechsten" || x == "nächster" || x == "kommenden" || x == "am") && DAYS[w(i + 1)?.trimEnd('.')] != null -> {
                    val d = DAYS[w(i + 1)!!.trimEnd('.')]!!
                    date = if (x == "am") today.with(TemporalAdjusters.nextOrSame(d)) else today.with(TemporalAdjusters.next(d))
                    i += 2; continue
                }
                (x == "jeden" || x == "jede" || x == "immer") && DAYS[w(i + 1)?.trimEnd('.', 's')] != null -> {
                    val d = DAYS[w(i + 1)!!.trimEnd('.', 's')]!!
                    weekly = d; date = today.with(TemporalAdjusters.nextOrSame(d)); i += 2; continue
                }
                DAYS[x.trimEnd('.')] != null && date == null && (x.length > 2 || x.endsWith(".") || i == 0) -> {
                    date = today.with(TemporalAdjusters.nextOrSame(DAYS[x.trimEnd('.')]!!)); i++; continue
                }
            }
            // 12.12. / 12.12.2026 / 3. Mai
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
            Regex("""^(\d{1,2})\.$""").matchEntire(x)?.let { m ->
                val mi = MONTHS.indexOf(w(i + 1))
                if (mi >= 0) {
                    runCatching { LocalDate.of(today.year, mi + 1, m.groupValues[1].toInt()) }.getOrNull()?.let { dd ->
                        date = if (dd < today) dd.plusYears(1) else dd
                        i += 2
                    }
                }
            }
            if (i != at) continue
            // "um" before a time
            if ((x == "um" || x == "ab") && timeAt(i + 1) != null) { i++; continue }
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
                if (w(i) == "bis" || w(i) == "-") timeAt(i + 1)?.let { (t2, n2) -> end = t2; i += 1 + n2 }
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
                    "stunden", "stunde", "std", "std.", "h" -> { durMin = (v * 60).toInt(); i += 2 }
                    "minuten", "min", "min." -> { durMin = v.toInt(); i += 2 }
                    "tage" -> if (start == null) { allDay = true; durMin = (v * 1440).toInt(); i += 2 }
                }
            }
            if (i != at) continue
            title += words[i]
            i++
        }
        val d = date ?: today
        if (start != null && end == null) end = start.plusMinutes((durMin ?: 60).toLong()).let { if (it < start) LocalTime.of(23, 59) else it }
        val t = title.joinToString(" ").trim().replaceFirstChar { it.uppercase() }.ifEmpty { "(Ohne Titel)" }
        return if (allDay || start == null) Result(t, d, null, null, days = ((durMin ?: 1440) / 1440).coerceAtLeast(1), weekly = weekly)
        else Result(t, d, start, end, weekly = weekly)
    }
}
