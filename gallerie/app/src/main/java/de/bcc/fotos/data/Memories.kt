package de.bcc.fotos.data

import java.time.LocalDate
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rückblicke (memories), computed on the phone from the decrypted library (the NAS never sees dates or places).
 * Same rules as the website's memories.ts; both are checked against bcc-platform's memories-vectors.json.
 */
data class MemPhoto(val id: String, val day: LocalDate, val lat: Double?, val lon: Double?, val fav: Boolean)
data class Memory(val kind: String, val title: String, val ids: List<String>, val cover: String)

private val MONTHS = listOf("Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember")
private const val MIN_DAY = 3
private const val MIN_TRIP_DAYS = 2
private const val MIN_TRIP_PHOTOS = 10
private const val AWAY_KM = 100.0
private const val TRIP_RECENT = 30L
private const val MIN_YEAR = 10
private const val MAX_YEAR = 30

private fun km(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
    val r = { x: Double -> Math.toRadians(x) }
    val dLat = r(bLat - aLat); val dLon = r(bLon - aLon)
    val h = sin(dLat / 2).let { it * it } + cos(r(aLat)) * cos(r(bLat)) * sin(dLon / 2).let { it * it }
    return 2 * 6371 * asin(sqrt(h))
}

/** stable: by day, same day keeps the input order (sortedBy is stable) */
private fun byDay(l: List<MemPhoto>) = l.sortedBy { it.day }

private fun card(kind: String, title: String, list: List<MemPhoto>): Memory {
    val s = byDay(list)
    return Memory(kind, title, s.map { it.id }, (s.firstOrNull { it.fav } ?: s.first()).id)
}

private val MemPhoto.located get() = lat != null && lon != null

/** the cell (0.1°) with the most photos, its middle; null without any photo with a place */
private fun home(list: List<MemPhoto>): Pair<Double, Double>? {
    val cells = LinkedHashMap<Pair<Int, Int>, Int>()
    for (p in list) if (p.located) {
        val c = floor(p.lat!! * 10).toInt() to floor(p.lon!! * 10).toInt()
        cells[c] = (cells[c] ?: 0) + 1
    }
    val best = cells.entries.maxWithOrNull(compareBy<Map.Entry<Pair<Int, Int>, Int>> { it.value }
        .thenByDescending { it.key.first }.thenByDescending { it.key.second }) ?: return null
    return (best.key.first + 0.5) / 10 to (best.key.second + 0.5) / 10
}

private fun trips(list: List<MemPhoto>, today: LocalDate): List<Memory> {
    val (hLat, hLon) = home(list) ?: return emptyList()
    val days = list.groupBy { it.day }
    val away = days.filter { (_, ps) ->
        val at = ps.filter { it.located }
        at.isNotEmpty() && at.all { km(hLat, hLon, it.lat!!, it.lon!!) > AWAY_KM }
    }.keys.sorted()
    val runs = ArrayList<MutableList<LocalDate>>()
    for (d in away) {
        val last = runs.lastOrNull()
        if (last != null && d == last.last().plusDays(1)) last += d else runs += mutableListOf(d)
    }
    val out = ArrayList<Memory>()
    for (run in runs) {
        val count = run.sumOf { days.getValue(it).size }
        if (run.size < MIN_TRIP_DAYS || count < MIN_TRIP_PHOTOS) continue
        val start = run.first(); val end = run.last()
        val anniversary = start.monthValue == today.monthValue && start.dayOfMonth == today.dayOfMonth && start.year < today.year
        if (!anniversary && (end < today.minusDays(TRIP_RECENT) || end > today)) continue
        val set = run.toSet()
        out += card("trip", "Reise · ${MONTHS[start.monthValue - 1]} ${start.year}", list.filter { it.day in set })
    }
    return out
}

private fun onThisDay(list: List<MemPhoto>, today: LocalDate): List<Memory> =
    list.filter { it.day.monthValue == today.monthValue && it.day.dayOfMonth == today.dayOfMonth && it.day.year < today.year }
        .groupBy { today.year - it.day.year }.filter { it.value.size >= MIN_DAY }.toSortedMap()
        .map { (n, l) -> card("day", if (n == 1) "Vor 1 Jahr" else "Vor $n Jahren", l) }

private fun year(list: List<MemPhoto>, today: LocalDate): List<Memory> {
    val j = when {
        today.monthValue == 12 && today.dayOfMonth >= 20 -> today.year
        today.monthValue == 1 -> today.year - 1
        else -> return emptyList()
    }
    val all = byDay(list.filter { it.day.year == j })
    if (all.size < MIN_YEAR) return emptyList()
    val favs = all.filter { it.fav }.take(MAX_YEAR)
    val rest = all.filter { !it.fav }
    val k = MAX_YEAR - favs.size; val n = rest.size
    // evenly over the year: index i*(n-1)/(k-1), rounded half up (integer math, same as the website)
    val pick = when {
        n <= k -> rest
        k <= 0 -> emptyList()
        k == 1 -> listOf(rest[0])
        else -> (0 until k).map { i -> rest[(i * (n - 1) * 2 + (k - 1)) / (2 * (k - 1))] }
    }
    val order = all.withIndex().associate { it.value.id to it.index }
    return listOf(card("year", "Dein Jahr $j", (favs + pick).sortedBy { order.getValue(it.id) }))
}

/** Name suggestion for a new shared album from the photos' days (same as the website's shareName). */
fun shareName(days: List<LocalDate>): String {
    if (days.isEmpty()) return "Geteiltes Album"
    val a = days.min(); val b = days.max()
    fun day(d: LocalDate) = "${d.dayOfMonth}."
    fun month(d: LocalDate) = MONTHS[d.monthValue - 1]
    return when {
        a.year != b.year -> "${day(a)} ${month(a)} ${a.year} – ${day(b)} ${month(b)} ${b.year}"
        a.monthValue != b.monthValue -> "${day(a)} ${month(a)} – ${day(b)} ${month(b)} ${b.year}"
        a != b -> "${day(a)}–${day(b)} ${month(b)} ${b.year}"
        else -> "${day(a)} ${month(a)} ${a.year}"
    }
}

/** Rückblicke for `today`: year in review, then "on this day" by years ago, then trips. */
fun memories(list: List<MemPhoto>, today: LocalDate): List<Memory> = year(list, today) + onThisDay(list, today) + trips(list, today)
