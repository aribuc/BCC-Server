package net.bcc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The backup row of the account sheet: cloud, two lines and progress for everything a run can leave behind. */
class BackupLineTest {
    private val idle = BackupInfo(photos = true, access = true, folders = 0, missing = 0, running = false, progress = "", waiting = false,
        lastRun = 1, lastOk = true, lastResult = "Fotos: alle 12 gesichert")

    @Test fun everythingSaved() = assertEquals(BackupLine(true, "Alle Fotos sind auf dem NAS", "Alles gesichert", null), backupLine(idle))

    @Test fun missingPhotosAreCounted() {
        assertEquals("1 Foto noch nicht gesichert", backupLine(idle.copy(missing = 1)).title)
        val l = backupLine(idle.copy(missing = 7))
        assertEquals(BackupLine(false, "7 Fotos noch nicht gesichert", "Sichert von selbst, sobald WLAN da ist.", null), l)
        assertEquals("Startet, sobald WLAN da ist.", backupLine(idle.copy(missing = 7, waiting = true)).text)
        assertFalse(backupLine(idle.copy(missing = null)).done)                 // not counted yet: no check mark
    }

    @Test fun runningShowsHowFar() {
        val run = idle.copy(missing = 4, running = true, waiting = true)        // the running job still counts as pending
        assertEquals("Wird gesichert: 3 von 12", backupLine(run.copy(progress = "Fotos: 3 von 12")).text)
        assertEquals(2f / 12, backupLine(run.copy(progress = "Fotos: 3 von 12")).fraction!!, 0.001f)       // number 3 is being worked on
        assertEquals("„Musik: alt“ wird gesichert: 1 von 2", backupLine(run.copy(progress = "Musik: alt: 1 von 2")).text)
        assertEquals(0f, backupLine(run.copy(progress = "Musik: 1 von 0")).fraction ?: 0f, 0f)
        assertEquals("Verbinde …", backupLine(run.copy(progress = "Verbinde …")).text)
        assertNull(backupLine(run.copy(progress = "Verbinde …")).fraction)
        assertEquals("Wird gesichert …", backupLine(run.copy(progress = "")).text)
    }

    @Test fun nothingChosen() {
        val l = backupLine(idle.copy(photos = false, lastResult = "Alles aktuell."))
        assertFalse(l.done)
        assertEquals("Sicherung ist aus", l.title)
        assertTrue(idle.copy(photos = false).off)
        assertFalse(idle.copy(photos = false, folders = 1).off)
    }

    @Test fun onlyFolders() {
        val f = idle.copy(photos = false, access = false, folders = 2, missing = null, lastResult = "Musik: alles gesichert")
        assertEquals(BackupLine(true, "Handy-Ordner sind auf dem NAS", "Alles gesichert", null), backupLine(f))
        assertEquals("Handy-Ordner noch nicht gesichert", backupLine(f.copy(lastRun = 0, lastResult = "")).title)
        val gone = "Musik: kein Zugriff mehr – Ordner in der App neu hinzufügen."
        assertEquals(BackupLine(false, "Letzte Sicherung hatte Probleme", gone, null), backupLine(f.copy(lastResult = "Fotos: 1 gesichert\n$gone")))
    }

    /** "Alles gesichert" stood on the page although files were left, the key was missing or nothing was switched on. */
    @Test fun allSavedOnlyWhenItIsTrue() {
        fun t(r: String, ok: Boolean = true, off: Boolean = false) = statusTitle(off, false, 1, ok, r)
        assertEquals("Alles gesichert", t("Fotos: alle 12 gesichert\nMusik: aktuell (3 Dateien)"))
        assertEquals("Noch nicht alles gesichert", t("Fotos: 40 gesichert, 300 noch offen\nwird beim nächsten Mal fortgesetzt"))
        assertEquals("Noch nicht alles gesichert", t("Sicherung pausiert: BCC-Schlüssel auf diesem Handy freischalten (App öffnen → Konto → BCC-Schlüssel)."))
        assertEquals("Noch nicht alles gesichert", t("Fotos: Zugriff auf Fotos fehlt (in der App erlauben)."))
        assertEquals("Letzte Sicherung hatte Probleme", t("Fotos: 3 gesichert, 2 noch offen – dein Speicher auf dem NAS ist voll!"))
        assertEquals("Letzte Sicherung hatte Probleme", t("Musik: Ordner auf dem Handy nicht gefunden – gelöscht oder Speicherkarte entfernt?"))
        assertEquals("Sicherung ist aus", t("Alles aktuell.", off = true))
        val f = idle.copy(photos = false, access = false, folders = 2, missing = null, lastResult = "Musik: 5 gesichert, 7 noch offen")
        assertEquals(false to "Handy-Ordner noch nicht ganz gesichert", backupLine(f).let { it.done to it.title })
        assertFalse(backupLine(f.copy(photos = true, access = true, missing = 0)).text == "Alles gesichert")
    }

    @Test fun problemsAreNamed() {
        assertEquals("Kein Zugriff auf die Fotos", backupLine(idle.copy(access = false, missing = null)).title)
        assertFalse(backupLine(idle.copy(access = false, missing = 0)).done)
        assertTrue("BCC-Schlüssel" in backupLine(idle.copy(missing = 3, locked = true)).text)
        val offline = "Server nicht erreichbar – im Heim-WLAN oder mit VPN wird es erneut versucht."
        assertEquals(offline, backupLine(idle.copy(missing = 3, lastOk = false, lastResult = "Fotos: 2 gesichert\n$offline")).text)
        for (t in listOf("Fotos: 3 gesichert, 2 noch offen – dein Speicher auf dem NAS ist voll!",
            "Fotos: Die Liste der gesperrten Fotos war nicht lesbar – zur Sicherheit wurde nichts hochgeladen.",
            "Fotos: Verschlüsselung noch nicht bereit.",
            "Fotos: 0 gesichert Achtung: 300 Fotos fehlen am Handy – zur Sicherheit wurde auf dem NAS nichts gelöscht."))
            assertEquals(t, backupLine(idle.copy(missing = 2, lastResult = "$t\nMusik: alles gesichert")).text)
        // the note from the time before the key was unlocked says nothing about now
        assertEquals("Sichert von selbst, sobald WLAN da ist.",
            backupLine(idle.copy(missing = 2, lastResult = "Sicherung pausiert: BCC-Schlüssel auf diesem Handy freischalten (App öffnen → Konto → BCC-Schlüssel).")).text)
    }

    @Test fun anotherPersonStartsWithoutBackup() {
        assertTrue(otherPerson("anna", "ben"))
        assertFalse(otherPerson("anna", "anna"))
        assertFalse(otherPerson("Anna", "anna"))
        assertFalse(otherPerson(null, "anna"))                                  // first sign-in: nothing chosen yet
    }
}
