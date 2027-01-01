package de.bcc.fotos.data

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Time taken from the file name – a fallback if EXIF gives no date.
 * Ported from MediaSorter `src/filedate.rs`: runs of digits and separators are checked against known
 * patterns (camera/phone, WhatsApp, Signal, screenshots, German way of writing,
 * Unix timestamps). The most precise plausible match wins.
 */
object FileDate {
    /** Date from a file name with an extension. */
    fun fromFileName(name: String, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime? =
        fromStem(name.substringBeforeLast('.', name), zone)

    /** Local (naive) time taken from a name without an extension; only a date → midnight. */
    fun fromStem(stem: String, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime? {
        val runs = Regex("\\d+").findAll(stem).map { it.range.first to it.range.last + 1 }.toList()
        val name = Name(stem, runs, LocalDate.now(zone).year + 1, zone)
        var best: Pair<Int, LocalDateTime>? = null
        for (k in runs.indices) {
            val found = name.at(k) ?: continue
            if (best == null || found.first > best.first) best = found
        }
        return best?.second
    }

    private class Name(val stem: String, val runs: List<Pair<Int, Int>>, val maxYear: Int, val zone: ZoneId) {
        fun num(k: Int): String? = runs.getOrNull(k)?.let { stem.substring(it.first, it.second) }

        /** Separator between the runs of digits `k` and `k + 1`. */
        fun sep(k: Int): String? {
            val a = runs.getOrNull(k) ?: return null
            val b = runs.getOrNull(k + 1) ?: return null
            return stem.substring(a.second, b.first)
        }

        fun date(year: String, month: String, day: String): LocalDate? {
            val y = year.toIntOrNull()?.takeIf { it in 1990..maxYear } ?: return null
            return runCatching { LocalDate.of(y, month.toInt(), day.toInt()) }.getOrNull()
        }

        /** Runs `k + 1`, `k + 2` with the same separator of one character (`2024-05-12`, `12.05.2024`). */
        fun triple(k: Int): Pair<String, String>? {
            val s = sep(k) ?: return null
            if (s.length != 1 || s !in listOf("-", "_", ".", " ") || sep(k + 1) != s) return null
            val second = num(k + 1) ?: return null
            if (second.length > 2) return null
            return second to (num(k + 2) ?: return null)
        }

        /** Match from run of digits `k` with its precision (3 = day, 5 = minute, 6 = second). */
        fun at(k: Int): Pair<Int, LocalDateTime>? {
            val n = num(k) ?: return null
            val date: LocalDate
            val last: Int
            when (n.length) {
                10, 13 -> return unix(n.substring(0, 10))?.let { 6 to it }
                8 -> {
                    date = date(n.substring(0, 4), n.substring(4, 6), n.substring(6)) ?: return null
                    last = k
                }
                14, 17 -> {
                    val d = date(n.substring(0, 4), n.substring(4, 6), n.substring(6, 8)) ?: return null
                    return 6 to d.atTime(hms(n.substring(8)) ?: return null)
                }
                4 -> {
                    val (month, day) = triple(k)?.takeIf { it.second.length <= 2 } ?: return null
                    date = date(n, month, day) ?: return null
                    last = k + 2
                }
                1, 2 -> {
                    val (month, year) = triple(k)?.takeIf { it.second.length == 4 } ?: return null
                    date = date(year, month, n) ?: return null
                    last = k + 2
                }
                else -> return null
            }
            val (score, time) = time(last) ?: (3 to LocalTime.MIDNIGHT)
            return score to date.atTime(time)
        }

        /** Time of day after the date that ends with run of digits `k`. */
        fun time(k: Int): Pair<Int, LocalTime>? {
            val s = sep(k)?.trim()?.lowercase() ?: return null
            if (s !in listOf("", "_", "-", ".", "t", "at", "um")) return null
            val hour = num(k + 1) ?: return null
            hms(hour)?.let { return 6 to it }
            val s2 = sep(k + 1) ?: return null
            val minute = num(k + 2) ?: return null
            if (hour.length > 2 || minute.length != 2 || s2.length != 1 || s2 !in listOf(":", ".", "-", "_", " ")) return null
            val second = num(k + 3)?.takeIf { it.length == 2 && sep(k + 2) == s2 }
            val t = runCatching { LocalTime.of(hour.toInt(), minute.toInt(), second?.toInt() ?: 0) }.getOrNull() ?: return null
            return (if (second != null) 6 else 5) to t
        }

        fun unix(seconds: String): LocalDateTime? {
            val s = seconds.toLongOrNull() ?: return null
            // From 2000 on: smaller numbers are rather counters or phone numbers.
            val local = LocalDateTime.ofInstant(Instant.ofEpochSecond(s), zone)
            return local.takeIf { s >= 946_684_800 && it.year <= maxYear }
        }
    }

    /** `HHMMSS` or `HHMMSSmmm`. */
    private fun hms(digits: String): LocalTime? {
        if (digits.length != 6 && digits.length != 9) return null
        return runCatching {
            LocalTime.of(digits.substring(0, 2).toInt(), digits.substring(2, 4).toInt(), digits.substring(4, 6).toInt())
        }.getOrNull()
    }
}
