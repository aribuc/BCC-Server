package de.bccfamilie.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

class InstallerTest {
    /** A full phone was called "The server cannot be reached": people looked for the fault at the server. */
    @Test fun aFullPhoneIsNoMissingServer() {
        for (e in listOf(IOException("write failed: ENOSPC (No space left on device)"), IOException("Requested internal only, but not enough space"),
            IOException("write failed", IOException("ENOSPC (No space left on device)"))))
            assertTrue(Installer.errorText(e).startsWith("Not enough space"))
        assertTrue(Installer.errorText(ConnectException("Failed to connect")).startsWith("The server cannot be reached"))
    }

    /** An address copied from the browser was silently ignored, the store kept trying the old one. */
    @Test fun aPastedAddressCounts() {
        for (h in listOf("https://192.168.178.20", "http://192.168.178.20:8443/", " 192.168.178.20 ", "https://192.168.178.20/store/x")) {
            assertTrue(h, Server.valid(h))
            assertEquals("192.168.178.20", Server.plain(h))
        }
        for (h in listOf("", "https://", "192 168", "?")) assertFalse(h, Server.valid(h))
    }
}
