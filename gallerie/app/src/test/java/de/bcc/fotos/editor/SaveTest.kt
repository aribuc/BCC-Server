package de.bcc.fotos.editor

import de.bcc.fotos.data.EditPlan
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.SPACE_FAMILY
import de.bcc.fotos.data.SPACE_SHARED
import de.bcc.fotos.e2e.SPACE_GALLERY
import de.bcc.fotos.data.canEditHere
import de.bcc.fotos.data.photoTools
import de.bcc.fotos.data.canEditVideoHere
import de.bcc.fotos.data.canFrameHere
import de.bcc.fotos.data.frameName
import de.bcc.fotos.data.editPlan
import de.bcc.fotos.data.editedName
import de.bcc.fotos.data.withEdits
import org.junit.Assert.assertEquals
import org.junit.Test

/** Same cases as bcc-platform/web/apps/nas/src/photos/gallery.test.ts ("edit: …"). */
class SaveTest {
    private fun p(id: Long, orig: Long? = null, hiddenBy: Long? = null) = NasMedia(id = id, name = "$id.jpg", orig = orig, hiddenBy = hiddenBy)

    @Test fun editedNames() {
        assertEquals("IMG_1_bearbeitet.jpg", editedName("IMG_1.HEIC", emptySet()))
        assertEquals("IMG_1_bearbeitet_2.jpg", editedName("IMG_1.jpg", setOf("img_1_bearbeitet.jpg")))
        assertEquals("IMG_1_bearbeitet_3.jpg", editedName("IMG_1.jpg", setOf("img_1_bearbeitet.jpg", "img_1_bearbeitet_2.jpg")))
        assertEquals("IMG_1_bearbeitet_2.jpg", editedName("IMG_1_bearbeitet.jpg", setOf("img_1_bearbeitet.jpg")))
        assertEquals("noext_bearbeitet.jpg", editedName("noext", emptySet()))
    }

    /** Same cases as gallery.test.ts "video: names, who may edit, who may save a still". */
    @Test fun videoNamesAndWhoMayEdit() {
        assertEquals("a_bearbeitet.mp4", editedName("a.MOV", emptySet(), "mp4"))
        assertEquals("a_bearbeitet_2.mp4", editedName("a_bearbeitet.mp4", setOf("a_bearbeitet.mp4"), "mp4"))
        assertEquals("a_standbild_2.jpg", frameName("a.mp4", setOf("a_standbild.jpg")))
        assertEquals("clip_standbild.jpg", frameName("clip.mov", emptySet()))
        fun v(space: String = SPACE_GALLERY, mime: String = "video/mp4") = NasMedia(id = 1, name = "v.mp4", space = space, kind = "video", mime = mime)
        assertEquals(true, canEditVideoHere(v()))
        assertEquals(true, canEditVideoHere(v(mime = "video/quicktime")))
        assertEquals(false, canEditVideoHere(v(mime = "video/x-msvideo")))
        assertEquals(false, canEditVideoHere(v(space = SPACE_FAMILY)))
        assertEquals(false, canEditVideoHere(v(space = "locked:anna")))
        assertEquals(false, canEditVideoHere(NasMedia(id = 2, name = "f.jpg", space = SPACE_GALLERY, kind = "photo", mime = "image/jpeg")))
        assertEquals(false, canEditVideoHere(null))
        assertEquals(false, canFrameHere(v(space = "locked:anna")))     // gesperrter Ordner: nur ansehen und verschieben
        assertEquals(true, canFrameHere(v()))
        assertEquals(false, canFrameHere(v(space = SPACE_FAMILY)))
        assertEquals(false, canFrameHere(NasMedia(id = 2, name = "f.jpg", space = SPACE_GALLERY, kind = "photo", mime = "image/jpeg")))
    }

    @Test fun hiddenOriginalNotShownAndEditCanGoBack() {
        val out = withEdits(listOf(p(1, hiddenBy = 2), p(2, orig = 1)))
        assertEquals(listOf(2L), out.map { it.id })
        assertEquals(true, out[0].canRevert)
    }

    @Test fun originalInTrashEditStaysNoWayBack() {
        val out = withEdits(listOf(p(2, orig = 1)))
        assertEquals(listOf(2L), out.map { it.id })
        assertEquals(false, out[0].canRevert)
    }

    @Test fun editInTrashOriginalShowsAgain() {
        assertEquals(listOf(1L), withEdits(listOf(p(1, hiddenBy = 2))).map { it.id })
    }

    @Test fun replacedTwice() {
        val out = withEdits(listOf(p(1, hiddenBy = 3), p(3, orig = 1)))
        assertEquals(listOf(3L to 1L), out.map { it.id to it.orig })
        val mid = withEdits(listOf(p(1, hiddenBy = 3), p(2, orig = 1), p(3, orig = 1)))
        assertEquals(listOf(2L, 3L), mid.map { it.id })
    }

    @Test fun planPlainPhoto() {
        assertEquals(EditPlan(1, 1, null), editPlan(p(1), true))
        assertEquals(EditPlan(1, null, null), editPlan(p(1), false))
    }

    @Test fun planVersionWithOriginal() {
        val v = p(2, orig = 1).copy(canRevert = true)
        assertEquals(EditPlan(1, 1, 2), editPlan(v, true))
        assertEquals(EditPlan(1, null, null), editPlan(v, false))
    }

    @Test fun planOriginalInTrashVersionIsBase() {
        assertEquals(EditPlan(2, 2, null), editPlan(p(2, orig = 1), true))
    }

    @Test fun familyPhotosNotEditedHere() {
        val own = NasMedia(id = 1, space = SPACE_GALLERY, mime = "image/jpeg", kind = "image")
        assertEquals(true, canEditHere(own))
        assertEquals(false, canEditHere(own.copy(space = SPACE_FAMILY)))
        assertEquals(false, canEditHere(own.copy(space = "locked:anna")))
        assertEquals(false, canEditHere(own.copy(mime = "image/heic")))
        assertEquals(false, canEditHere(own.copy(kind = "video", mime = "video/mp4")))
        assertEquals(false, canEditHere(null))
    }

    /** Fotos in einem geteilten Album gehören dem Album: hier nicht bearbeiten (Server sagt sonst 403). */
    @Test fun sharedAlbumPhotosAreNotEditedHere() {
        val shared = NasMedia(id = 9, name = "a.jpg", kind = "image", mime = "image/jpeg", space = SPACE_SHARED)
        assertEquals(false, canEditHere(shared))
        assertEquals(false, canEditVideoHere(shared.copy(kind = "video", mime = "video/mp4")))
        assertEquals(false, canFrameHere(shared.copy(kind = "video", mime = "video/mp4")))
        // Album, Archiv, Sperren, Löschen: nur für eigene Fotos, nicht im geteilten Album und nicht ohne NAS
        assertEquals(false, photoTools(shared))
        assertEquals(true, photoTools(shared.copy(space = SPACE_GALLERY)))
        assertEquals(false, photoTools(null))
    }
}
