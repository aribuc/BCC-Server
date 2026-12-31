package de.bcc.fotos.e2e

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId

class PhotoInfoTest {
    @Test fun infoGoesIntoXAndEmptyRemoves() {
        val x = JSONObject().put("taken", 5).put("cam", "Pixel").put("place", "Alt")
        val y = PhotoInfo.withInfo(x, taken = 99, place = "  Kiel ", desc = " Am Strand ")
        assertEquals(99L, y.getLong("taken")); assertEquals("Kiel", y.getString("place")); assertEquals("Am Strand", y.getString("desc"))
        assertEquals("Pixel", y.getString("cam"))
        assertEquals("Alt", x.getString("place"))                       // input unchanged
        val z = PhotoInfo.withInfo(x, taken = null, place = "", desc = "")
        assertFalse(z.has("place")); assertFalse(z.has("desc")); assertEquals(5L, z.getLong("taken"))
        assertEquals(2000, PhotoInfo.withInfo(null, null, null, "x".repeat(3000)).getString("desc").length)
        assertEquals(200, PhotoInfo.withInfo(null, null, "y".repeat(500), null).getString("place").length)
        assertEquals(5L, PhotoInfo.withInfo(x, -1, null, null).getLong("taken"))
    }

    /** Aus einer kaputten Datei ist nichts zu lesen: dann darf auch nichts gespeichert werden, sonst geht das endlos so weiter. */
    @Test fun nothingFoundSavesNothing() {
        assertNull(PhotoInfo.found(null, null)); assertNull(PhotoInfo.found(null, JSONObject()))
        assertNull(PhotoInfo.found(JSONObject(), JSONObject())); assertNull(PhotoInfo.found(JSONObject().put("orig", "a"), JSONObject()))
        // schon beim letzten Mal gefunden, seitdem gespeichert und wieder gelesen
        val x = JSONObject().put("col", 0x123456).put("lat", 5.0).put("lon", 7.25).put("cam", "A \"B\"")
        assertNull(PhotoInfo.found(JSONObject(x.toString()), x))
    }

    @Test fun foundKeepsWhatWasThere() {
        val old = JSONObject("""{"orig":"abc","hiddenBy":"def","col":1}"""); val x = JSONObject().put("w", 640).put("h", 480).put("dur", 6.04).put("col", 2)
        val y = PhotoInfo.found(old, x)!!
        assertEquals("abc", y.getString("orig")); assertEquals("def", y.getString("hiddenBy")); assertEquals(2, y.getInt("col"))
        assertEquals(640, y.getInt("w")); assertEquals(6.04, y.getDouble("dur"), 0.0)
        assertEquals(3, old.length()); assertFalse(x.has("orig"))              // die Eingaben bleiben, wie sie sind
    }

    @Test fun dateTextRoundTrip() {
        val z = ZoneId.of("Europe/Berlin")
        val t = PhotoInfo.parseDate("07.12.2026 19:45", z)!!
        assertEquals("07.12.2026 19:45", PhotoInfo.formatDate(t, z))
        assertEquals(t, PhotoInfo.parseDate(" 7.12.2026  19:45 ", z))
        assertNull(PhotoInfo.parseDate("32.13.2026 25:00", z))
        assertNull(PhotoInfo.parseDate("gestern", z))
    }
}
