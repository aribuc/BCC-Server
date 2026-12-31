package net.bcc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Photo sync rules: locked photos (backup-skip) are not uploaded, gone store rows are never mirror-deleted. */
class SyncRulesTest {
    @Test fun skippedPhotosStayDoneWhileLocked() {
        val skip = setOf("ab")
        assertTrue(photoTodo(null, 5, skip))                                   // new
        assertTrue(photoTodo(STORE + "n1" to 4L, 5, skip))                     // changed
        assertFalse(photoTodo(STORE + "n1" to 5L, 5, skip))                    // backed up
        assertFalse(photoTodo(SKIPPED + "ab" to 5L, 5, skip))                  // still locked
        assertTrue(photoTodo(SKIPPED + "ab" to 5L, 5, emptySet()))             // taken out of the locked folder: look again
    }

    @Test fun photoTakenOutOfLockedFolderIsNotUploadedAgain() {
        // schon in Handy-Backup: dieser Eintrag
        assertEquals(STORE + "b1", existingEntry(null, "b1") { "g1" })
        // herausgeholt (war „skip:“), liegt jetzt in Galerie/…: nicht erneut hochladen, nicht spiegel-löschen
        assertEquals(ELSEWHERE + "g1", existingEntry(SKIPPED + "ab", null) { "g1" })
        assertFalse(mirrorable(ELSEWHERE + "g1") { true })
        assertFalse(photoTodo(ELSEWHERE + "g1" to 5L, 5, emptySet()))
        // neues Foto: nur Handy-Backup zählt (eine Kopie in Galerie bleibt eigenständig)
        assertEquals(null, existingEntry(null, null) { "g1" })
        assertEquals(null, existingEntry(SKIPPED + "ab", null) { null })
    }

    @Test fun onlyExistingStoreEntriesAreMirrorDeleted() {
        val there = setOf("n1")
        assertTrue(mirrorable(STORE + "n1") { it in there })
        assertFalse(mirrorable(STORE + "n2") { it in there })                 // tombstone (locked) or purged: just forget it
        assertFalse(mirrorable(SKIPPED + "ab") { true })
        assertEquals(false, mirrorable("old/path.jpg") { true })
    }

    /** A photo moved to another folder of the phone has a new number there, a copy has its own: both point to the one file on the NAS. */
    @Test fun photoStillOnThePhoneUnderAnotherNumberIsNotDeleted() {
        assertFalse(mirrorable(STORE + "n1", here = setOf(STORE + "n1")) { true })
        assertTrue(mirrorable(STORE + "n1", here = setOf(STORE + "n2")) { true })
    }

    /** Moved from the camera folder into an album: that is not "deleted on the phone". */
    @Test fun photoMovedIntoAnAlbumIsNotDeleted() {
        val known = mapOf(1L to (STORE + "n1" to 100L), 2L to (STORE + "n2" to 200L), 3L to (STORE + "n3" to 300L), 4L to (STORE + "n4" to 400L))
        assertEquals(setOf(4L), leftPhone(known, present = setOf(1L), other = mapOf(2L to 200L, 77L to 300L)).keys)
    }

    /** One broken file used to end the whole backup with "Server nicht erreichbar", again in every run. */
    @Test fun aBrokenFileIsNoMissingServer() {
        val broken = object : java.io.InputStream() { override fun read(): Int = throw java.io.IOException("read failed: EIO (I/O error)") }
        val e = runCatching { phoneFile { broken }().read(ByteArray(4)) }.exceptionOrNull()
        assertTrue(e is FileTrouble && e.unreadable)
        assertTrue(runCatching { phoneFile { throw SecurityException("x") }() }.exceptionOrNull() is FileTrouble)
        assertTrue(runCatching { phoneFile { throw java.io.FileNotFoundException() }() }.exceptionOrNull() is java.io.FileNotFoundException)
        assertEquals(3, phoneFile { byteArrayOf(1, 2, 3).inputStream() }().readBytes().size)
    }
}
