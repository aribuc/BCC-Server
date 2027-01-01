package de.bcc.fotos.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

class SearchTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val spots = listOf(Place("Berlin", "Berlin", "Deutschland"), Place("Köln", "Nordrhein-Westfalen", "Deutschland"), Place("", "Kreta", "Griechenland"))

    /** This is how the whole search text used to be at every photo: the index must give the same matches. */
    private fun plain(p: Photo, w: Place?): String = buildString {
        append(p.name).append(' ')
        p.nas?.let { append(it.path).append(' ').append(it.camera.orEmpty()).append(' ') }
        p.local?.let { append(it.folder).append(' ') }
        w?.let { append(it.city).append(' ').append(it.region).append(' ').append(it.country).append(' ') }
        val t = Instant.ofEpochSecond(p.time).atZone(zone)
        append(DateTimeFormatter.ofPattern("d. MMMM yyyy d.M.yyyy dd.MM.yyyy yyyy-MM-dd EEEE HH:mm", Locale.GERMAN).format(t)).append(' ')
        append(when (t.hour) { in 5..10 -> "morgens früh vormittags"; in 11..13 -> "mittags"; in 14..17 -> "nachmittags"; in 18..22 -> "abends"; else -> "nachts" }).append(' ')
        append(when (t.monthValue) { 3, 4, 5 -> "frühling"; 6, 7, 8 -> "sommer"; 9, 10, 11 -> "herbst"; else -> "winter" }).append(' ')
        append(t.hour).append(" uhr")
        if (t.dayOfWeek == DayOfWeek.SATURDAY || t.dayOfWeek == DayOfWeek.SUNDAY) append(" wochenende")
    }.lowercase(Locale.GERMAN)

    private fun library(n: Int, seed: Int = 5): List<Photo> {
        val r = Random(seed)
        return List(n) { i ->
            val time = r.nextLong(1_400_000_000, 1_798_000_000)
            val gps = r.nextInt(3) == 0
            Photo("n$i", time, listOf("IMG_", "PXL_", "Garten ").random(r) + i + ".JPG", r.nextInt(10) == 0,
                nas = NasMedia(id = i.toLong(), path = listOf("Galerie/2024/Urlaub", "Galerie/Oma & Opa").random(r), favorite = r.nextInt(8) == 0,
                    camera = listOf(null, "", "samsung Samsung SM-G991B", "Google Pixel 8a").random(r),
                    lat = if (gps) 52.5 else null, lon = if (gps) 13.4 else null))
        }
    }

    private fun placeOf(p: Photo) = if (p.nas?.lat != null) spots[(p.nas!!.id % 3).toInt()] else null

    @Test
    fun findsTheSamePhotosAsTheFullText() {
        val all = library(3000)
        val index = SearchIndex(all, ::placeOf, zone)
        val text = all.map { plain(it, placeOf(it)) }
        val queries = listOf("", "  ", "sommer", "Sommer 2019", "abends, berlin", "köln wochenende", "14 uhr", "14:3", "31.12", "31. dezember", "2020-02-29", "märz",
            "pixel", "IMG_12", "garten oma", "griechenland kreta", "samstag nachts", "zzz", "winter morgens 2017", "e", "0", ".", "früh", "samsung sm", "opa & oma")
        for (q in queries) {
            val words = q.lowercase(Locale.GERMAN).split(' ', ',').filter(String::isNotBlank)
            assertEquals("„$q“", all.filterIndexed { i, _ -> words.all { it in text[i] } }, index.find(q))
        }
        val none = index.find("sommer", favorites = true, videos = true, place = true)
        assertEquals(all.filterIndexed { i, p -> p.nas!!.favorite && p.video && p.nas!!.lat != null && "sommer" in text[i] }, none)
    }

    /** Summer time, leap day and the turn of the year: day and hour as in the calendar of this time zone. */
    @Test
    fun usesTheLocalDayAndHour() {
        fun at(s: String) = Photo("x", Instant.parse(s).epochSecond, "a.jpg", false)
        val p = listOf(at("2025-12-31T23:30:00Z"), at("2026-03-29T01:30:00Z"), at("2024-02-29T12:00:00Z"), at("1969-12-31T23:30:00Z"))
        val index = SearchIndex(p, zone = zone)
        assertEquals(listOf(p[0]), index.find("1. januar 2026 0 uhr"))
        assertEquals(listOf(p[1]), index.find("29.3.2026 3 uhr sonntag wochenende"))
        assertEquals(listOf(p[2]), index.find("29. februar mittags donnerstag"))
        assertEquals(listOf(p[3]), index.find("1970 nachts"))
        assertEquals(listOf(2026, 2024, 1970), index.years)
    }

    @Test
    fun suggestsTheMostFrequent() {
        val all = library(600)
        val index = SearchIndex(all, ::placeOf, zone)
        val s = searchSuggestions(index, all, all.mapNotNull(::placeOf))
        assertEquals(setOf("Berlin", "Köln", "Griechenland"), s.cities.toSet())
        assertEquals(setOf("Samsung SM-G991B", "Google Pixel 8a"), s.cameras.toSet())
        assertEquals(all.map { Instant.ofEpochSecond(it.time).atZone(zone).year }.toSortedSet().reversed().toList(), s.years)
        for (v in s.cities + s.cameras + s.years.map(Int::toString)) assertTrue(v, index.find(v).isNotEmpty())
        for (v in TIME_WORDS) assertTrue(v, index.find(v).isNotEmpty())
    }
}
