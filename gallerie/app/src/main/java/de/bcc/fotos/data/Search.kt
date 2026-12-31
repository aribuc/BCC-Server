package de.bcc.fotos.data

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Tageszeit- und Jahreszeit-Wörter, nach denen man suchen kann (auch als Vorschläge). */
val TIME_WORDS = listOf("Morgens", "Mittags", "Nachmittags", "Abends", "Nachts", "Frühling", "Sommer", "Herbst", "Winter", "Wochenende")

private val MONTHS = listOf("januar", "februar", "märz", "april", "mai", "juni", "juli", "august", "september", "oktober", "november", "dezember")
private val WEEKDAYS = listOf("montag", "dienstag", "mittwoch", "donnerstag", "freitag", "samstag", "sonntag")

private fun dayTime(hour: Int) = when (hour) {
    in 5..10 -> "morgens früh vormittags"
    in 11..13 -> "mittags"
    in 14..17 -> "nachmittags"
    in 18..22 -> "abends"
    else -> "nachts"
}

private fun season(month: Int) = when (month) {
    3, 4, 5 -> "frühling"
    6, 7, 8 -> "sommer"
    9, 10, 11 -> "herbst"
    else -> "winter"
}

private fun two(n: Int) = if (n < 10) "0$n" else n.toString()

/** Ein Tag in den Schreibweisen, nach denen man sucht: „21. dezember 2026 21.12.2026 2026-12-21 montag winter“. */
private fun dayText(d: LocalDate): String = buildString {
    val (day, month, year) = Triple(d.dayOfMonth, d.monthValue, d.year)
    append(day).append(". ").append(MONTHS[month - 1]).append(' ').append(year).append(' ')
    append(day).append('.').append(month).append('.').append(year).append(' ')
    append(two(day)).append('.').append(two(month)).append('.').append(year).append(' ')
    append(year).append('-').append(two(month)).append('-').append(two(day)).append(' ')
    append(WEEKDAYS[d.dayOfWeek.value - 1]).append(' ').append(season(month))
    if (d.dayOfWeek == DayOfWeek.SATURDAY || d.dayOfWeek == DayOfWeek.SUNDAY) append(" wochenende")
}

private val HOURS = Array(24) { "${dayTime(it)} $it uhr" }

/**
 * Suchverzeichnis einer Bibliothek: Name, Ordner, Kamera, Ort (Stadt, Region, Land) und Datum/Uhrzeit in deutschen
 * Schreibweisen. Tag, Stunde und Ort teilen sich viele Fotos und stehen nur einmal darin; so bleibt es klein, ist schnell
 * gebaut, und beim Suchen wird jeder Tag nur einmal verglichen statt einmal pro Foto.
 */
class SearchIndex(photos: List<Photo>, placeOf: (Photo) -> Place? = { null }, zone: ZoneId = ZoneId.systemDefault()) {
    private val photos = photos.toTypedArray()
    private val own = arrayOfNulls<String>(photos.size)
    private val hour = ByteArray(photos.size)
    private val day = IntArray(photos.size)
    private val place = IntArray(photos.size)
    private val days = ArrayList<String>()
    private val places = ArrayList<String>()

    /** Jahre mit Fotos, neueste zuerst. */
    val years: List<Int>

    init {
        val dayNr = HashMap<Long, Int>()
        val placeNr = HashMap<Place, Int>()
        val seen = sortedSetOf<Int>(reverseOrder())
        val rules = zone.rules
        photos.forEachIndexed { i, p ->
            val local = p.time + rules.getOffset(Instant.ofEpochSecond(p.time)).totalSeconds
            val date = Math.floorDiv(local, 86_400L)
            val sec = Math.floorMod(local, 86_400L).toInt()
            hour[i] = (sec / 3600).toByte()
            day[i] = dayNr.getOrPut(date) {
                val d = LocalDate.ofEpochDay(date)
                seen += d.year
                days += dayText(d)
                days.lastIndex
            }
            place[i] = placeOf(p)?.let { w ->
                placeNr.getOrPut(w) { places += "${w.city} ${w.region} ${w.country}".lowercase(Locale.GERMAN); places.lastIndex }
            } ?: -1
            own[i] = buildString {
                append(p.name).append(' ')
                p.nas?.let { append(it.path).append(' ').append(it.camera.orEmpty()).append(' ') }
                p.local?.let { append(it.folder).append(' ') }
                append(two(sec / 3600)).append(':').append(two(sec / 60 % 60))
            }.lowercase(Locale.GERMAN)
        }
        years = seen.toList()
    }

    /** Ein Wort der Anfrage: in welchen Tagen, Stunden und Orten es vorkommt, steht vorher fest. */
    private inner class Word(val text: String) {
        val inDay = BooleanArray(days.size) { text in days[it] }
        val inHour = BooleanArray(24) { text in HOURS[it] }
        val inPlace = BooleanArray(places.size) { text in places[it] }

        fun fits(i: Int) = inDay[day[i]] || inHour[hour[i].toInt()] || (place[i] >= 0 && inPlace[place[i]]) || text in own[i]!!
    }

    /** Alle Wörter von `query` müssen vorkommen; Filter: Favoriten, Videos, mit GPS-Ort. */
    fun find(query: String, favorites: Boolean = false, videos: Boolean = false, place: Boolean = false): List<Photo> {
        val words = query.lowercase(Locale.GERMAN).split(' ', ',').filter { it.isNotBlank() }.distinct().map(::Word)
        val out = ArrayList<Photo>()
        for (i in photos.indices) {
            val p = photos[i]
            if (favorites && p.nas?.favorite != true) continue
            if (videos && !p.video) continue
            if (place && (p.nas?.lat == null || p.nas.lon == null)) continue
            if (words.all { it.fits(i) }) out += p
        }
        return out
    }
}

/** Vorschläge unter dem Suchfeld: die häufigsten Orte und Kameras, die Jahre. */
class SearchSuggestions(val cities: List<String>, val years: List<Int>, val cameras: List<String>)

fun searchSuggestions(index: SearchIndex, photos: List<Photo>, places: Collection<Place>) = SearchSuggestions(
    cities = most(places.map { it.city.ifEmpty { it.country } }, 15),
    years = index.years,
    cameras = most(photos.mapNotNull { it.nas?.camera?.takeIf(String::isNotBlank)?.let(::cameraName) }, 12),
)

private fun most(values: List<String>, n: Int) =
    values.filter(String::isNotBlank).groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(n).map { it.key }

/** „samsung Samsung SM-G991B“ → „Samsung SM-G991B“. */
private fun cameraName(c: String): String {
    val w = c.split(" ")
    return if (w.size > 2 && w[0].equals(w[1], true)) w.drop(1).joinToString(" ") else c
}

fun searchPhotos(
    photos: List<Photo>,
    query: String,
    favorites: Boolean = false,
    videos: Boolean = false,
    place: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
    placeOf: (Photo) -> Place? = { null },
): List<Photo> = SearchIndex(photos, placeOf, zone).find(query, favorites, videos, place)
