package de.bcc.fotos.data

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Words for times of day and seasons that one can search for (also as suggestions). English and German both find something. */
val TIME_WORDS = listOf("Morning", "Noon", "Afternoon", "Evening", "Night", "Spring", "Summer", "Autumn", "Winter", "Weekend")

private val MONTHS = listOf("january januar", "february februar", "march märz", "april", "may mai", "june juni", "july juli", "august", "september",
    "october oktober", "november", "december dezember")
private val WEEKDAYS = listOf("monday montag", "tuesday dienstag", "wednesday mittwoch", "thursday donnerstag", "friday freitag", "saturday samstag", "sunday sonntag")

private fun dayTime(hour: Int) = when (hour) {
    in 5..10 -> "morning morgens früh vormittags"
    in 11..13 -> "noon midday mittags"
    in 14..17 -> "afternoon nachmittags"
    in 18..22 -> "evening abends"
    else -> "night nachts"
}

private fun season(month: Int) = when (month) {
    3, 4, 5 -> "spring frühling"
    6, 7, 8 -> "summer sommer"
    9, 10, 11 -> "autumn herbst"
    else -> "winter"
}

private fun two(n: Int) = if (n < 10) "0$n" else n.toString()

/** "germany" → "deutschland": both words find the photos. */
private val GERMAN by lazy { Locale.getISOCountries().associate { Locale("", it).run { getDisplayCountry(Locale.ENGLISH) to getDisplayCountry(Locale.GERMAN) } } }

/** A day in the ways of writing that one searches for: "21. december dezember 2026 21.12.2026 2026-12-21 monday montag winter". */
private fun dayText(d: LocalDate): String = buildString {
    val (day, month, year) = Triple(d.dayOfMonth, d.monthValue, d.year)
    append(day).append(". ").append(MONTHS[month - 1]).append(' ').append(year).append(' ')
    append(day).append('.').append(month).append('.').append(year).append(' ')
    append(two(day)).append('.').append(two(month)).append('.').append(year).append(' ')
    append(year).append('-').append(two(month)).append('-').append(two(day)).append(' ')
    append(WEEKDAYS[d.dayOfWeek.value - 1]).append(' ').append(season(month))
    if (d.dayOfWeek == DayOfWeek.SATURDAY || d.dayOfWeek == DayOfWeek.SUNDAY) append(" weekend wochenende")
}

private val HOURS = Array(24) { "${dayTime(it)} $it uhr" }

/**
 * Search index of a library: name, folder, camera, place (city, region, country) and date/time in English
 * and German ways of writing. Many photos share day, hour and place, which are in it only once; so it stays small, is built
 * quickly, and when searching every day is compared only once instead of once per photo.
 */
class SearchIndex(photos: List<Photo>, placeOf: (Photo) -> Place? = { null }, zone: ZoneId = ZoneId.systemDefault()) {
    private val photos = photos.toTypedArray()
    private val own = arrayOfNulls<String>(photos.size)
    private val hour = ByteArray(photos.size)
    private val day = IntArray(photos.size)
    private val place = IntArray(photos.size)
    private val days = ArrayList<String>()
    private val places = ArrayList<String>()

    /** Years with photos, newest first. */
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
                placeNr.getOrPut(w) { places += "${w.city} ${w.region} ${w.country} ${GERMAN[w.country] ?: ""}".lowercase(Locale.GERMAN); places.lastIndex }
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

    /** A word of the query: in which days, hours and places it occurs is known beforehand. */
    private inner class Word(val text: String) {
        val inDay = BooleanArray(days.size) { text in days[it] }
        val inHour = BooleanArray(24) { text in HOURS[it] }
        val inPlace = BooleanArray(places.size) { text in places[it] }

        fun fits(i: Int) = inDay[day[i]] || inHour[hour[i].toInt()] || (place[i] >= 0 && inPlace[place[i]]) || text in own[i]!!
    }

    /** All words of `query` must occur; filters: favourites, videos, with a GPS place. */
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

/** Suggestions below the search field: the most frequent places and cameras, the years. */
class SearchSuggestions(val cities: List<String>, val years: List<Int>, val cameras: List<String>)

fun searchSuggestions(index: SearchIndex, photos: List<Photo>, places: Collection<Place>) = SearchSuggestions(
    cities = most(places.map { it.city.ifEmpty { it.country } }, 15),
    years = index.years,
    cameras = most(photos.mapNotNull { it.nas?.camera?.takeIf(String::isNotBlank)?.let(::cameraName) }, 12),
)

private fun most(values: List<String>, n: Int) =
    values.filter(String::isNotBlank).groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(n).map { it.key }

/** "samsung Samsung SM-G991B" → "Samsung SM-G991B". */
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
