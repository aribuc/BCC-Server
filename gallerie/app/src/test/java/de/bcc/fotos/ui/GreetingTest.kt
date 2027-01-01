package de.bcc.fotos.ui

import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Photo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class GreetingTest {
    @Test fun greetings() {
        assertEquals("Good morning, Mia", greeting(7, "Mia Muster"))
        assertEquals("Good afternoon, Mia", greeting(12, "Mia"))
        assertEquals("Good evening", greeting(19, null))
        assertEquals("Good evening", greeting(2, "  "))
        assertEquals("Good morning, Anna", greeting(10, "Anna"))
        assertEquals("Good afternoon, Anna", greeting(11, "Anna"))
        assertEquals("Good evening, Anna", greeting(18, "Anna"))
        assertEquals("Good morning, Anna", greeting(5, "Anna"))
        assertEquals("Good evening, Anna", greeting(4, "Anna"))
        assertEquals("Good afternoon, Mia", greeting(12, "mia"))
    }

    private val zone = ZoneOffset.UTC
    private fun at(y: Int, m: Int, d: Int) = LocalDate.of(y, m, d).atTime(12, 0).toEpochSecond(zone)
    private fun photo(key: String, time: Long, name: String = "$key.jpg", video: Boolean = false, fav: Boolean = false,
                      path: String = "Galerie/$name", space: String = "u1") =
        Photo(key, time, name, video, nas = NasMedia(name = name, path = path, space = space, favorite = fav))
    private val today = LocalDate.of(2026, 12, 16)

    @Test fun photoOfDayPrefersSameDayEarlierYear() {
        val old = photo("a", at(2020, 12, 16))
        val fav = photo("b", at(2021, 3, 3), fav = true)
        assertEquals(old, photoOfDay(listOf(fav, old), today, zone))
    }

    @Test fun photoOfDaySkipsVideosLockedScreenshots() {
        val list = listOf(
            photo("v", at(2020, 12, 16), video = true),
            photo("l", at(2020, 12, 16), space = "locked:u1"),
            photo("s", at(2020, 12, 16), name = "Screenshot_1.png"),
            photo("p", at(2020, 12, 16), name = "a.jpg", path = "Bilder/Screenshots/a.jpg"),
        )
        assertNull(photoOfDay(list, today, zone))
    }

    @Test fun photoOfDayFavoritesNext() {
        val fav = photo("f", at(2025, 5, 1), fav = true)
        val other = photo("o", at(2025, 6, 1))
        assertEquals(fav, photoOfDay(listOf(other, fav), today, zone))
    }

    @Test fun photoOfDaySameYearTodayDoesNotCount() {
        val now = photo("n", at(2026, 12, 16))
        val fav = photo("f", at(2025, 5, 1), fav = true)
        assertEquals(fav, photoOfDay(listOf(now, fav), today, zone))
    }

    @Test fun photoOfDayStableForDay() {
        val list = listOf(photo("a", at(2025, 1, 1)), photo("b", at(2025, 2, 1)))
        assertEquals(photoOfDay(list, today, zone), photoOfDay(list.reversed(), today, zone))
        assertNotEquals(photoOfDay(list, today, zone), photoOfDay(list, today.plusDays(1), zone))
    }
}
