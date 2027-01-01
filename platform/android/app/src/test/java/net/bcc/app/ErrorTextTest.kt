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
            assertTrue(errorText(e).startsWith("No connection to the server."))
        for (code in listOf(500, 502, 503)) assertTrue(errorText(ApiException(code, "Error $code")).startsWith("The server is busy"))
    }

    @Test fun aNameNeverLeavesTheFolderOfOpenedFiles() {
        for (n in listOf("../../shared_prefs/bcc.xml", "a/b.pdf", "..", "")) assertTrue(java.io.File("/x", safeFileName(n)).canonicalFile.parent == "/x" && safeFileName(n).isNotBlank())
        assertEquals("Rechnung Mai.pdf", safeFileName("Rechnung Mai.pdf"))
        val long = safeFileName("ä".repeat(240) + ".pdf")
        assertTrue(long.endsWith(".pdf") && long.toByteArray().size <= 200)
    }

    @Test fun messagesOfTheServerStay() {
        assertEquals("Not found.", errorText(ApiException(404, "Not found.")))
        assertEquals("Storage full.", errorText(ApiException(507, "Storage full.")))
        assertEquals("Target folder not found.", errorText(IOException("Target folder not found.")))
    }
}
