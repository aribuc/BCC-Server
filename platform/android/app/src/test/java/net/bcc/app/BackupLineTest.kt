package net.bcc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The backup row of the account sheet: cloud, two lines and progress for everything a run can leave behind. */
class BackupLineTest {
    private val idle = BackupInfo(photos = true, access = true, folders = 0, missing = 0, running = false, progress = "", waiting = false,
        lastRun = 1, lastOk = true, lastResult = "Photos: all 12 backed up")

    @Test fun everythingSaved() = assertEquals(BackupLine(true, "All photos are on the server", "Everything is backed up", null), backupLine(idle))

    @Test fun missingPhotosAreCounted() {
        assertEquals("1 photo not backed up yet", backupLine(idle.copy(missing = 1)).title)
        val l = backupLine(idle.copy(missing = 7))
        assertEquals(BackupLine(false, "7 photos not backed up yet", "Backs up by itself as soon as there is Wi-Fi.", null), l)
        assertEquals("Starts as soon as there is Wi-Fi.", backupLine(idle.copy(missing = 7, waiting = true)).text)
        assertFalse(backupLine(idle.copy(missing = null)).done)                 // not counted yet: no check mark
    }

    @Test fun runningShowsHowFar() {
        val run = idle.copy(missing = 4, running = true, waiting = true)        // the running job still counts as pending
        assertEquals("Backing up: 3 of 12", backupLine(run.copy(progress = "Photos: 3 of 12")).text)
        assertEquals(2f / 12, backupLine(run.copy(progress = "Photos: 3 of 12")).fraction!!, 0.001f)       // number 3 is being worked on
        assertEquals("Backing up “Music: old”: 1 of 2", backupLine(run.copy(progress = "Music: old: 1 of 2")).text)
        assertEquals(0f, backupLine(run.copy(progress = "Music: 1 of 0")).fraction ?: 0f, 0f)
        assertEquals("Connecting …", backupLine(run.copy(progress = "Connecting …")).text)
        assertNull(backupLine(run.copy(progress = "Connecting …")).fraction)
        assertEquals("Backing up …", backupLine(run.copy(progress = "")).text)
    }

    @Test fun nothingChosen() {
        val l = backupLine(idle.copy(photos = false, lastResult = "Everything is up to date."))
        assertFalse(l.done)
        assertEquals("The backup is off", l.title)
        assertTrue(idle.copy(photos = false).off)
        assertFalse(idle.copy(photos = false, folders = 1).off)
    }

    @Test fun onlyFolders() {
        val f = idle.copy(photos = false, access = false, folders = 2, missing = null, lastResult = "Music: 3 backed up")
        assertEquals(BackupLine(true, "The folders of the phone are on the server", "Everything is backed up", null), backupLine(f))
        assertEquals("The folders of the phone are not backed up yet", backupLine(f.copy(lastRun = 0, lastResult = "")).title)
        val gone = "Music: no access any more – add the folder again in the app."
        assertEquals(BackupLine(false, "The last backup had problems", gone, null), backupLine(f.copy(lastResult = "Photos: 1 backed up\n$gone")))
    }

    /** "Everything is backed up" stood on the page although files were left, the key was missing or nothing was switched on. */
    @Test fun allSavedOnlyWhenItIsTrue() {
        fun t(r: String, ok: Boolean = true, off: Boolean = false) = statusTitle(off, false, 1, ok, r)
        assertEquals("Everything is backed up", t("Photos: all 12 backed up\nMusic: up to date (3 files)"))
        assertEquals("Not everything is backed up yet", t("Photos: 40 backed up, 300 still to do\ncontinues the next time"))
        assertEquals("Not everything is backed up yet", t("Backup paused: approve the BCC key on this phone (open the app → Account → BCC key)."))
        assertEquals("Not everything is backed up yet", t("Photos: the access to the photos is missing (allow it in the app)."))
        assertEquals("The last backup had problems", t("Photos: 3 backed up, 2 still to do – your storage on the server is full!"))
        assertEquals("The last backup had problems", t("Music: folder not found on the phone – deleted, or memory card removed?"))
        assertEquals("The backup is off", t("Everything is up to date.", off = true))
        val f = idle.copy(photos = false, access = false, folders = 2, missing = null, lastResult = "Music: 5 backed up, 7 still to do")
        assertEquals(false to "The folders of the phone are not completely backed up yet", backupLine(f).let { it.done to it.title })
        assertFalse(backupLine(f.copy(photos = true, access = true, missing = 0)).text == "Everything is backed up")
    }

    @Test fun problemsAreNamed() {
        assertEquals("No access to the photos", backupLine(idle.copy(access = false, missing = null)).title)
        assertFalse(backupLine(idle.copy(access = false, missing = 0)).done)
        assertTrue("BCC key" in backupLine(idle.copy(missing = 3, locked = true)).text)
        val offline = "The server cannot be reached – it tries again in the Wi-Fi at home or with the VPN."
        assertEquals(offline, backupLine(idle.copy(missing = 3, lastOk = false, lastResult = "Photos: 2 backed up\n$offline")).text)
        for (t in listOf("Photos: 3 backed up, 2 still to do – your storage on the server is full!",
            "Photos: the list of the locked photos cannot be read – to be safe, nothing was uploaded.",
            "Photos: the encryption is not ready yet.",
            "Photos: 0 backed up Careful: 300 photos are missing on the phone – to be safe, nothing was deleted on the server."))
            assertEquals(t, backupLine(idle.copy(missing = 2, lastResult = "$t\nMusic: 3 backed up")).text)
        // the note from the time before the key was unlocked says nothing about now
        assertEquals("Backs up by itself as soon as there is Wi-Fi.",
            backupLine(idle.copy(missing = 2, lastResult = "Backup paused: approve the BCC key on this phone (open the app → Account → BCC key).")).text)
    }

    @Test fun anotherPersonStartsWithoutBackup() {
        assertTrue(otherPerson("anna", "ben"))
        assertFalse(otherPerson("anna", "anna"))
        assertFalse(otherPerson("Anna", "anna"))
        assertFalse(otherPerson(null, "anna"))                                  // first sign-in: nothing chosen yet
    }
}
