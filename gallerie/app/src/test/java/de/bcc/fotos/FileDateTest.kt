package de.bcc.fotos

import de.bcc.fotos.data.FileDate
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.mergeTimeline
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Cases from MediaSorter `src/filedate.rs`. */
class FileDateTest {
    private val zone = ZoneId.of("Europe/Berlin")

    private fun at(text: String): LocalDateTime =
        if (text.length == 10) LocalDate.parse(text).atStartOfDay() else LocalDateTime.parse(text.replace(' ', 'T'))

    @Test
    fun fileNames() {
        val full = "2024-05-12 14:30:15"
        val minute = "2024-05-12 14:30:00"
        val day = "2024-05-12"
        val cases = listOf(
            "IMG_20240512_143015" to full,
            "IMG-20240512-WA0001" to day,
            "VID-20240512-WA0012" to day,
            "PXL_20240512_143015123" to full,
            "PXL_20240512_143015123.MP" to full,
            "VID_20240512_143015" to full,
            "20240512_143015" to full,
            "20240512-143015" to full,
            "20240512 143015" to full,
            "IMG_20240512_143015_1" to full,
            "IMG_20240512_143015~2" to full,
            "20240512143015" to full,
            "2024-05-12 14.30.15" to full,
            "2024-05-12_14-30-15" to full,
            "2024-05-12T14:30:15" to full,
            "Screenshot_2024-05-12-14-30-15" to full,
            "Screenshot_20240512-143015" to full,
            "Screenshot 2024-05-12 at 14.30.15" to full,
            "Bildschirmfoto vom 2024-05-12 14-30-15" to full,
            "Bildschirmfoto 2024-05-12 um 14.30.15" to full,
            "WhatsApp Image 2024-05-12 at 14.30.15" to full,
            "WhatsApp Video 2024-05-12 at 14.30.15 (1)" to full,
            "signal-2024-05-12-143015" to full,
            "signal-2024-05-12-14-30-15-123" to full,
            "Foto 12.05.2024" to day,
            "12.05.2024 14_30" to minute,
            "12.05.2024 14:30:15" to full,
            "2024_05_12" to day,
            "2024.05.12 Urlaub" to day,
            "20240512" to day,
            "Urlaub 2024-5-2" to "2024-05-02",
            "Photo 12-05-2024" to day,
            "1.5.2024 Geburtstag" to "2024-05-01",
            "20240512_256000" to day,
            "2024-05-12 14.30 Feier" to minute,
            "Ordner 3 vom 2024-05-12 14-30-15" to full,
            // Negative: counters, invalid values, implausible years.
            "DSC_0001" to null,
            "DSC01234" to null,
            "IMG_1234" to null,
            "123456" to null,
            "P1000123" to null,
            "IMG_99999999" to null,
            "IMG_20241332" to null,
            "IMG_20240230" to null,
            "19800512_120000" to null,
            "Holiday" to null,
            "" to null,
            "v1.2.3" to null,
            "Scan 0001-0002-0003" to null,
            "12.13.2024" to null,
            "2024-13-01" to null,
            "Telefon 0171234567" to null,
            "4915112345678" to null,
            "Kopie (2)" to null,
        )
        for ((name, expected) in cases) {
            assertEquals(name, expected?.let(::at), FileDate.fromStem(name, zone))
        }
    }

    @Test
    fun unixTimestamps() {
        val expected = LocalDateTime.ofInstant(Instant.ofEpochSecond(1_715_524_215), zone)
        for (name in listOf("1715524215123", "FB_IMG_1715524215123", "mmexport1715524215123", "received_1715524215", "1715524215")) {
            assertEquals(name, expected, FileDate.fromStem(name, zone))
        }
        assertEquals(null, FileDate.fromStem("0946684799", zone))
        assertEquals(null, FileDate.fromStem("9999999999", zone))
    }

    @Test
    fun fileNameWithExtension() {
        assertEquals(at("2024-05-12"), FileDate.fromFileName("Foto 12.05.2024.jpg", zone))
        assertEquals(null, FileDate.fromFileName("IMG_1234.JPG", zone))
    }

    @Test
    fun timelineHidesLocalCopiesAndArchived() {
        val nas = listOf(
            NasMedia(id = 1, name = "a.jpg", sha256 = "aa", taken = 300),
            NasMedia(id = 2, name = "b.jpg", sha256 = "bb", taken = 100, archived = true),
        )
        val local = listOf(
            LocalMedia(10, "a.jpg", false, 300_000, 1, 5, "image/jpeg"),
            LocalMedia(11, "c.jpg", false, 200_000, 1, 5, "image/jpeg"),
        )
        val sha = mapOf(local[0].hashKey to "aa", local[1].hashKey to "cc")
        assertEquals(listOf("n1", "l11"), mergeTimeline(nas, local, sha).map { it.key })
    }
}
