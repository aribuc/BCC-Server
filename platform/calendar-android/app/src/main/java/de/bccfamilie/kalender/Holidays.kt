package de.bccfamilie.kalender

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** German public holidays, computed on the phone (no internet, nothing to sync). */
object Holidays {
    val STATES = linkedMapOf(
        "BW" to "Baden-Württemberg", "BY" to "Bavaria", "BE" to "Berlin", "BB" to "Brandenburg", "HB" to "Bremen",
        "HH" to "Hamburg", "HE" to "Hesse", "MV" to "Mecklenburg-Vorpommern", "NI" to "Lower Saxony",
        "NW" to "North Rhine-Westphalia", "RP" to "Rhineland-Palatinate", "SL" to "Saarland", "SN" to "Saxony",
        "ST" to "Saxony-Anhalt", "SH" to "Schleswig-Holstein", "TH" to "Thuringia",
    )

    /** Easter Sunday (Gauss / anonymous Gregorian algorithm). */
    fun easter(year: Int): LocalDate {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val d = b / 4
        val e = b % 4
        val f = (b + 8) / 25
        val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4
        val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31
        val day = (h + l - 7 * m + 114) % 31 + 1
        return LocalDate.of(year, month, day)
    }

    fun of(year: Int, state: String): List<Pair<LocalDate, String>> {
        val e = easter(year)
        val all = mutableListOf(
            LocalDate.of(year, 1, 1) to "New Year's Day",
            e.minusDays(2) to "Good Friday",
            e to "Easter Sunday",
            e.plusDays(1) to "Easter Monday",
            LocalDate.of(year, 5, 1) to "Labour Day",
            e.plusDays(39) to "Ascension Day",
            e.plusDays(49) to "Whit Sunday",
            e.plusDays(50) to "Whit Monday",
            LocalDate.of(year, 10, 3) to "Day of German Unity",
            LocalDate.of(year, 12, 25) to "Christmas Day",
            LocalDate.of(year, 12, 26) to "Second Day of Christmas",
        )
        fun add(states: String, d: LocalDate, name: String) { if (state in states.split(",")) all += d to name }
        add("BW,BY,ST", LocalDate.of(year, 1, 6), "Epiphany")
        if (year >= 2019) add("BE", LocalDate.of(year, 3, 8), "International Women's Day")
        if (year >= 2023) add("MV", LocalDate.of(year, 3, 8), "International Women's Day")
        add("BW,BY,HE,NW,RP,SL", e.plusDays(60), "Corpus Christi")
        add("SL", LocalDate.of(year, 8, 15), "Assumption Day")
        if (year >= 2019) add("TH", LocalDate.of(year, 9, 20), "World Children's Day")
        if (year >= 2018) add("HB,HH,NI,SH", LocalDate.of(year, 10, 31), "Reformation Day")
        add("BB,MV,SN,ST,TH", LocalDate.of(year, 10, 31), "Reformation Day")
        add("BW,BY,NW,RP,SL", LocalDate.of(year, 11, 1), "All Saints' Day")
        // Wednesday before 23 November
        add("SN", LocalDate.of(year, 11, 23).with(TemporalAdjusters.previous(DayOfWeek.WEDNESDAY)), "Day of Repentance and Prayer")
        return all.sortedBy { it.first }
    }
}
