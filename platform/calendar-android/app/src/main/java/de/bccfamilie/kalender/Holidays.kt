package de.bccfamilie.kalender

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** German public holidays, computed on the phone (no internet, nothing to sync). */
object Holidays {
    val STATES = linkedMapOf(
        "BW" to "Baden-Württemberg", "BY" to "Bayern", "BE" to "Berlin", "BB" to "Brandenburg", "HB" to "Bremen",
        "HH" to "Hamburg", "HE" to "Hessen", "MV" to "Mecklenburg-Vorpommern", "NI" to "Niedersachsen",
        "NW" to "Nordrhein-Westfalen", "RP" to "Rheinland-Pfalz", "SL" to "Saarland", "SN" to "Sachsen",
        "ST" to "Sachsen-Anhalt", "SH" to "Schleswig-Holstein", "TH" to "Thüringen",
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
            LocalDate.of(year, 1, 1) to "Neujahr",
            e.minusDays(2) to "Karfreitag",
            e to "Ostersonntag",
            e.plusDays(1) to "Ostermontag",
            LocalDate.of(year, 5, 1) to "Tag der Arbeit",
            e.plusDays(39) to "Christi Himmelfahrt",
            e.plusDays(49) to "Pfingstsonntag",
            e.plusDays(50) to "Pfingstmontag",
            LocalDate.of(year, 10, 3) to "Tag der Deutschen Einheit",
            LocalDate.of(year, 12, 25) to "1. Weihnachtstag",
            LocalDate.of(year, 12, 26) to "2. Weihnachtstag",
        )
        fun add(states: String, d: LocalDate, name: String) { if (state in states.split(",")) all += d to name }
        add("BW,BY,ST", LocalDate.of(year, 1, 6), "Heilige Drei Könige")
        if (year >= 2019) add("BE", LocalDate.of(year, 3, 8), "Internationaler Frauentag")
        if (year >= 2023) add("MV", LocalDate.of(year, 3, 8), "Internationaler Frauentag")
        add("BW,BY,HE,NW,RP,SL", e.plusDays(60), "Fronleichnam")
        add("SL", LocalDate.of(year, 8, 15), "Mariä Himmelfahrt")
        if (year >= 2019) add("TH", LocalDate.of(year, 9, 20), "Weltkindertag")
        if (year >= 2018) add("HB,HH,NI,SH", LocalDate.of(year, 10, 31), "Reformationstag")
        add("BB,MV,SN,ST,TH", LocalDate.of(year, 10, 31), "Reformationstag")
        add("BW,BY,NW,RP,SL", LocalDate.of(year, 11, 1), "Allerheiligen")
        // Wednesday before 23 November
        add("SN", LocalDate.of(year, 11, 23).with(TemporalAdjusters.previous(DayOfWeek.WEDNESDAY)), "Buß- und Bettag")
        return all.sortedBy { it.first }
    }
}
