package de.bcc.fotos.ui

import de.bcc.fotos.R
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupStatusTextTest {
    @Test fun doneWithNothingLeftSaysAllSaved() =
        assertEquals(R.string.backup_done, backupStatusText(BackupStatus.Done, notBackedUp = 0, on = true))

    @Test fun doneButNewPhotosWaitingDoesNotSayAllSaved() =
        assertEquals(R.string.backup_idle, backupStatusText(BackupStatus.Done, notBackedUp = 6, on = true))

    @Test fun failedStaysFailed() =
        assertEquals(R.string.backup_failed, backupStatusText(BackupStatus.Failed, notBackedUp = 6, on = true))

    /** Ausgeschaltet verspricht die Zeile keine Sicherung; "Jetzt sichern" von Hand zeigt weiter, was daraus wurde. */
    @Test fun switchedOffPromisesNothing() {
        assertEquals(R.string.backup_off, backupStatusText(BackupStatus.Idle, notBackedUp = 6, on = false))
        assertEquals(R.string.backup_off, backupStatusText(BackupStatus.Done, notBackedUp = 6, on = false))
        assertEquals(R.string.backup_done, backupStatusText(BackupStatus.Done, notBackedUp = 0, on = false))
        assertEquals(R.string.backup_failed, backupStatusText(BackupStatus.Failed, notBackedUp = 6, on = false))
        assertEquals(R.string.backup_waiting, backupStatusText(BackupStatus.Waiting, notBackedUp = 6, on = false))
    }
}
