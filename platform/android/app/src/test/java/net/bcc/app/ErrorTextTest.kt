package net.bcc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

class ErrorTextTest {
    @Test fun networkAndServerTroubleInPlainWords() {
        for (e in listOf(ConnectException("Failed to connect to /192.168.178.89:8443"), SocketTimeoutException("timeout"),
            IOException("unexpected end of stream on https://192.168.178.89:8443/...")))
            assertTrue(errorText(e).startsWith("Keine Verbindung zum NAS."))
        for (code in listOf(500, 502, 503)) assertTrue(errorText(ApiException(code, "Fehler $code")).startsWith("Der Server ist gerade"))
    }

    @Test fun aNameNeverLeavesTheFolderOfOpenedFiles() {
        for (n in listOf("../../shared_prefs/bcc.xml", "a/b.pdf", "..", "")) assertTrue(java.io.File("/x", safeFileName(n)).canonicalFile.parent == "/x" && safeFileName(n).isNotBlank())
        assertEquals("Rechnung Mai.pdf", safeFileName("Rechnung Mai.pdf"))
        val long = safeFileName("ä".repeat(240) + ".pdf")
        assertTrue(long.endsWith(".pdf") && long.toByteArray().size <= 200)
    }

    @Test fun messagesOfTheServerStay() {
        assertEquals("Nicht gefunden.", errorText(ApiException(404, "Nicht gefunden.")))
        assertEquals("Speicher voll.", errorText(ApiException(507, "Speicher voll.")))
        assertEquals("Zielordner nicht gefunden.", errorText(IOException("Zielordner nicht gefunden.")))
    }
}
