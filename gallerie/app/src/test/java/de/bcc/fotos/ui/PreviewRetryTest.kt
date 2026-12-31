package de.bcc.fotos.ui

import de.bcc.fotos.R
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.mergeTimeline
import de.bcc.fotos.data.Photo
import de.bcc.fotos.ui.PreviewRetry.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewRetryTest {
    /** Solange die Kachel zu sehen ist, wird weiter versucht (NAS schläft, WLAN gewechselt). */
    @Test fun networkErrorsWaitLongerEachTimeAndNeverGiveUp() = assertEquals(
        listOf(1000L, 2000L, 4000L, 8000L, 15000L, 15000L, 15000L),
        (listOf(0, 1, 2, 3, 4, 5, 500)).map { previewRetry(it, Source.PREVIEW, local = false, missing = false)!!.waitMs },
    )

    @Test fun nothingThereGivesUp() {
        assertNull(previewRetry(0, Source.PREVIEW, local = false, missing = true))
        assertNull(previewRetry(7, Source.FILE, local = true, missing = false))
    }

    @Test fun phoneFileHelpsOut() {
        assertEquals(PreviewRetry(Source.FILE, 0, 0), previewRetry(0, Source.PREVIEW, local = true, missing = true))
        assertEquals(Source.PREVIEW, previewRetry(1, Source.PREVIEW, local = true, missing = false)!!.source)
        assertEquals(PreviewRetry(Source.FILE, 0, 2), previewRetry(2, Source.PREVIEW, local = true, missing = false))
    }

    private fun photo(mime: String, nas: Boolean = true) =
        Photo("n1", 0, "a", false, nas = if (nas) NasMedia(id = 1, mime = mime) else null)

    /** Das Foto, bei dem man stehen bleibt, wird immer scharf; beim schnellen Blättern und bei Handy-Dateien wird nichts geholt. */
    @Test fun originalForThePictureYouLookAt() {
        val jpg = photo("image/jpeg")
        fun w(p: Photo, active: Boolean, near: Boolean = false, zoomed: Boolean = false, metered: Boolean = false) = originalWanted(p, active, near, zoomed) { metered }
        assertNull(w(jpg, active = false))
        assertEquals(120L, w(jpg, active = true))
        assertEquals(500L, w(jpg, active = true, metered = true))
        assertEquals(0L, w(jpg, active = true, zoomed = true, metered = true))
        assertEquals(0L, w(photo("image/gif"), active = true, metered = true))
        assertNull(w(photo("image/jpeg", nas = false), active = true, zoomed = true))
    }

    @Test fun neighboursOnlyOnWifiAndNotHuge() {
        fun p(size: Long) = photo("image/jpeg").let { it.copy(nas = it.nas!!.copy(size = size)) }
        assertEquals(0L, originalWanted(p(5_000_000), active = false, near = true, zoomed = false) { false })
        assertNull(originalWanted(p(5_000_000), active = false, near = true, zoomed = false) { true })
        assertNull(originalWanted(p(30_000_000), active = false, near = true, zoomed = false) { false })
    }

    /** Liegt dieselbe Datei auf dem Handy, kommt nichts übers Netz. */
    @Test fun twinNeedsNoDownload() {
        val here = LocalMedia(7, "a.jpg", false, null, 1, 10, "image/jpeg")
        val list = mergeTimeline(listOf(NasMedia(id = 1, sha256 = "ab"), NasMedia(id = 2, sha256 = "cd")), listOf(here), mapOf(here.hashKey to "ab"))
        assertEquals(listOf(here, null), list.sortedBy { it.key }.map { it.twin })
        assertEquals(2, list.size)
        assertNull(list.first { it.twin != null }.local)      // zählt weiter als NAS-Foto (Löschen, „nur auf diesem Handy“)
        assertNull(originalWanted(list.first { it.twin != null }, active = true, near = false, zoomed = true) { false })
    }

    @Test fun videoTimes() {
        assertEquals("0:07", videoTime(7_900))
        assertEquals("1:05", videoTime(65_000))
        assertEquals("1:01:05", videoTime(3_665_000))
    }

    @Test fun videoErrorTexts() {
        assertEquals(R.string.video_error_net, videoError(2001))
        assertEquals(R.string.video_error_format, videoError(3003))
        assertEquals(R.string.video_error_broken, videoError(3001))
        assertEquals(R.string.video_error_format, videoError(4003))
        assertEquals(R.string.video_error, videoError(1000))
    }
}
