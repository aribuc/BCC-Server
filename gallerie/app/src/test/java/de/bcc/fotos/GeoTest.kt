package de.bcc.fotos

import de.bcc.fotos.data.Geo
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.searchPhotos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.time.ZoneId

class GeoTest {
    private val geo = Geo.fromBytes(File("src/main/assets/places.bin").readBytes())

    @Test
    fun findsCities() {
        assertEquals("Berlin", geo.lookup(52.52, 13.405)?.city)
        assertEquals("Germany", geo.lookup(52.52, 13.405)?.country)
        assertEquals("France", geo.lookup(48.8566, 2.3522)?.country)
    }

    @Test
    fun seaAndInvalidGiveNothing() {
        assertNull(geo.lookup(0.0, -30.0))
        assertNull(geo.lookup(Double.NaN, 0.0))
    }

    @Test
    fun searchesPlaceCameraAndTime() {
        val zone = ZoneId.of("Europe/Berlin")
        // 2024-07-14 19:30 Berlin (Sonntag, Sommer, abends)
        val p = Photo("n1", 1_720_978_200, "IMG_1.jpg", false, nas = NasMedia(id = 1, lat = 52.52, lon = 13.405, camera = "Pixel 8a"))
        val placeOf = { ph: Photo -> ph.nas?.let { n -> geo.lookup(n.lat!!, n.lon!!) } }
        for (q in listOf("berlin", "Germany", "Deutschland", "evening", "weekend", "pixel", "juli 2024", "abends", "sommer", "wochenende", "19 uhr")) {
            assertEquals(q, 1, searchPhotos(listOf(p), q, zone = zone, placeOf = placeOf).size)
        }
        assertEquals(0, searchPhotos(listOf(p), "morgens", zone = zone, placeOf = placeOf).size)
    }
}
