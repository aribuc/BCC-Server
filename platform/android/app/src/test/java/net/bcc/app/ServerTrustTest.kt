package net.bcc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.cert.CertificateException

/** Certificates made only for this test. The server shows its code with the same rule (see the vector there). */
class ServerTrustTest {
    private val ca = """
-----BEGIN CERTIFICATE-----
MIIBbzCCARSgAwIBAgIUO/Qq+0647JizeLcJQuWK+H6Q5ywwCgYIKoZIzj0EAwIw
FDESMBAGA1UEAwwJVGVzdCBSb290MCAXDTI2MTIyNDE0NDkwMloYDzIxMjYxMTMw
MTQ0OTAyWjAUMRIwEAYDVQQDDAlUZXN0IFJvb3QwWTATBgcqhkjOPQIBBggqhkjO
PQMBBwNCAASy3n0Nxnyq4CutMt0dHZYbVIHFyEXxLVaDnCPNknpyi6j/uLd0Kytb
x/UyKDfFNN4LKrIE+PfzavvIGuIMZowso0IwQDAdBgNVHQ4EFgQU+WUNf2aTFd/+
DsDoN97mD+0+MRswDwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCAQYwCgYI
KoZIzj0EAwIDSQAwRgIhAIUNRSs2xbAXhTbEz7Hmw1gfPj7RDTJmT9yUxb9yIQRt
AiEA3Lp3xCZJRAcnnovp5e4olCraV877w3DZWwrFfg38HpU=
-----END CERTIFICATE-----
"""
    /** signed by the one above */
    private val below = """
-----BEGIN CERTIFICATE-----
MIIBQjCB6qADAgECAhRKIJvNdFbY6BbgJG+CY+yasCiYXTAKBggqhkjOPQQDAjAU
MRIwEAYDVQQDDAlUZXN0IFJvb3QwIBcNMjYxMjI0MTQ0OTAyWhgPMjEyNjExMzAx
NDQ5MDJaMBkxFzAVBgNVBAMMDlp3aXNjaGVuc3RlbGxlMFkwEwYHKoZIzj0CAQYI
KoZIzj0DAQcDQgAErxBpwHOOjBE+1VkduSpHbBMf2GfwyIQtMf5jzHdYXCZUZb1g
p7dPTuKFWZIajhYuLrGmxQZstCoLlnSoELQpYKMTMBEwDwYDVR0TAQH/BAUwAwEB
/zAKBggqhkjOPQQDAgNHADBEAiBzFbJiww/h7ggmuvkkkXKGU6tOX60PSBRugtkO
3HjyHgIgOYW9fWWTb2b1xHTsaBmF+nUGF/AgdoWkqzLmbU8odb8=
-----END CERTIFICATE-----
"""
    private val notForSigning = """
-----BEGIN CERTIFICATE-----
MIIBZzCCAQ2gAwIBAgIUNB4V6aS21PyNlv5eo4t5J89jd88wCgYIKoZIzj0EAwIw
GjEYMBYGA1UEAwwPS2VpbiBBdXNzdGVsbGVyMCAXDTI2MTIyNDE0NDkwMloYDzIx
MjYxMTMwMTQ0OTAyWjAaMRgwFgYDVQQDDA9LZWluIEF1c3N0ZWxsZXIwWTATBgcq
hkjOPQIBBggqhkjOPQMBBwNCAATvJ2Wmtg7Wi4oLuSFt5INjWghipno71zzASbMe
FdimVFXXMe1kC2VS/jYl4hA8JMsUM0yx29xIog+0Y1ZwX+zaoy8wLTAdBgNVHQ4E
FgQUGCQzP1jBhoSj1ikfvoDxN8GRk+kwDAYDVR0TAQH/BAIwADAKBggqhkjOPQQD
AgNIADBFAiAGVos3YhE1k+fsbMYIw8yXNXnfdd+G+Ud1OjWuV0x9UgIhANjkf461
M+iplFOWLjF4wKHQl5AXVc1/WRO8ptxzaUow
-----END CERTIFICATE-----
"""
    private fun cert(pem: String) = ServerTrust.root(pem.trim().toByteArray())

    @Test
    fun qrCodeOfTheAdministration() {
        assertEquals("192.168.1.20" to "Y0HF-PZ1V-WJ9V-XVYB", serverQr("bccserver:192.168.1.20/Y0HF-PZ1V-WJ9V-XVYB"))
        assertEquals("server.home" to "y0hfpz1vwj9vxvyb", serverQr(" bccserver:server.home:8443/y0hfpz1vwj9vxvyb "))
        for (s in listOf("", "https://example.org", "bccserver:192.168.1.20", "bccserver:192.168.1.20/Y0HF", "bccserver:-x/Y0HF-PZ1V-WJ9V-XVYB",
            "bccserver:a/b/Y0HF-PZ1V-WJ9V-XVYB")) assertNull(s, serverQr(s))
    }

    @Test fun codeAsTheServerShowsIt() {
        val sha = "f022fb7c3be493beefcbafaef1d36dac67c215054450ebf30d85b31149639d88".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals("Y0HF-PZ1V-WJ9V-XVYB", ServerTrust.code(sha))
        assertEquals("0000-0000-0000-0000", ServerTrust.code(ByteArray(32)))
        assertEquals("ZZZZ-ZZZZ-ZZZZ-ZZZZ", ServerTrust.code(ByteArray(32) { -1 }))
    }

    @Test fun typedCode() {
        val c = cert(ca)!!
        val code = "YTDD-5AVR-1CMP-B4N5"
        for (t in listOf(code, code.lowercase(), code.replace("-", ""), code.replace("-", " "), " $code ", code.replace('0', 'O').replace('1', 'l')))
            assertTrue(t, ServerTrust.matches(t, c))
        val other = if (code[0] == 'A') 'B' else 'A'
        for (t in listOf("", code.dropLast(1), code + "0", other + code.drop(1), "Y0HF-PZ1V-WJ9V-XVYB")) assertFalse(t, ServerTrust.matches(t, c))
        assertTrue(ServerTrust.complete(code)); assertFalse(ServerTrust.complete(code.dropLast(1)))
    }

    @Test fun aLinkOnlyLeadsToTheHomeNetwork() {
        assertEquals("192.168.0.17" to "Y0HF-PZ1V-WJ9V-XVYB", ServerLink.parse("bccserver:192.168.0.17/Y0HF-PZ1V-WJ9V-XVYB"))
        assertNotNull(ServerLink.parse("bccserver:10.0.0.2/Y0HF-PZ1V-WJ9V-XVYB")); assertNotNull(ServerLink.parse("bccserver:172.16.0.2/Y0HF-PZ1V-WJ9V-XVYB"))
        for (s in listOf(null, "", "https://192.168.0.17", "bccserver:8.8.8.8/Y0HF-PZ1V-WJ9V-XVYB", "bccserver:10.boese.example/Y0HF-PZ1V-WJ9V-XVYB",
            "bccserver:192.168.0.17.boese.example/Y0HF-PZ1V-WJ9V-XVYB", "bccserver:172.32.0.1/Y0HF-PZ1V-WJ9V-XVYB")) assertNull(s, ServerLink.parse(s))
    }

    @Test fun onlyOneRootCertificate() {
        assertNotNull(cert(ca))
        for (bad in listOf("", "hallo", notForSigning, below, ca + below, ca.replace("MII", "MIJ"))) assertNull(cert(bad))
    }

    @Test fun trustsWhatIsConfirmedAndNothingElse() {
        val signed = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(below.trim().byteInputStream()) as java.security.cert.X509Certificate
        ServerTrust.trusting(listOf(cert(ca)!!)).checkClientTrusted(arrayOf(signed), "EC")
        val stranger = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(notForSigning.trim().byteInputStream()) as java.security.cert.X509Certificate
        try { ServerTrust.trusting(listOf(cert(ca)!!)).checkClientTrusted(arrayOf(stranger), "EC"); throw AssertionError("trusted a stranger") } catch (_: CertificateException) {}
    }

    @Test fun onlyPhonesFromBeforeKeepTheFirstServer() {
        assertEquals("", Server.first(installed = 5, updated = 5))
        assertEquals(Server.FIRST, Server.first(installed = 5, updated = 9))
    }
}
