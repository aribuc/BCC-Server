package de.bcc.fotos

import de.bcc.fotos.data.NasApi
import de.bcc.fotos.data.ServerTrust
import de.bcc.fotos.data.codeFits
import de.bcc.fotos.data.codeOf
import de.bcc.fotos.data.fullBase
import de.bcc.fotos.data.newServerRoot
import de.bcc.fotos.data.parseRoot
import de.bcc.fotos.data.pinnedClient
import de.bcc.fotos.data.serverCode
import de.bcc.fotos.data.serverQr
import de.bcc.fotos.data.unknownServer
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress

/** "Server-Code": other BCC servers, without trusting anything the person has not confirmed. */
class ServerCodeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val open = ArrayList<MockWebServer>()
    @After fun stop() = open.forEach { it.close() }

    private fun ca(name: String) = HeldCertificate.Builder().commonName(name).certificateAuthority(0).build()
    private fun leaf(ca: HeldCertificate, host: String = "127.0.0.1", till: Long? = null) =
        HeldCertificate.Builder().commonName("bcc").addSubjectAlternativeName(host).signedBy(ca).apply { if (till != null) validityInterval(till - 86_400_000, till) }.build()

    /** Server with a certificate of [ca], answers everything with [answer]. */
    private fun server(leaf: HeldCertificate, answer: () -> MockResponse = { MockResponse(body = "ok") }): MockWebServer = MockWebServer().also { s ->
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf).build().sslSocketFactory())
        s.dispatcher = object : mockwebserver3.Dispatcher() { override fun dispatch(request: mockwebserver3.RecordedRequest) = answer() }
        s.start(InetAddress.getByName("127.0.0.1"), 0)
        open += s
    }
    private fun url(s: MockWebServer) = "https://127.0.0.1:${s.port}"
    private fun get(c: OkHttpClient, s: MockWebServer): Throwable? =
        runCatching { c.newCall(Request.Builder().url(url(s)).build()).execute().use { it.body.string() } }.exceptionOrNull()

    @Test fun qrCodeOfTheServer() {
        val qr = serverQr(" bccserver:192.168.1.20/Y0HF-PZ1V-WJ9V-XVYB\n")!!
        assertEquals("https://192.168.1.20:8443", fullBase(qr.address))
        assertEquals("Y0HF-PZ1V-WJ9V-XVYB", qr.code)
        assertEquals("nas.example:9443", serverQr("BCCSERVER:nas.example:9443/y0hfpz1vwj9vxvyb")!!.address)
        for (other in listOf("", "http://192.168.1.20", "bccpair:ABCD-EFGH-1234", "bccserver:192.168.1.20", "bccserver:/Y0HF-PZ1V-WJ9V-XVYB",
            "bccserver:192.168.1.20/Y0HF-PZ1V-WJ9V", "bccserver:user@evil/Y0HF-PZ1V-WJ9V-XVYB", "bccserver:a/b/Y0HF-PZ1V-WJ9V-XVYB")) assertNull(other, serverQr(other))
    }

    @Test fun vector() {
        val sha = "f022fb7c3be493beefcbafaef1d36dac67c215054450ebf30d85b31149639d88".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals("Y0HF-PZ1V-WJ9V-XVYB", codeOf(sha))
        assertEquals("0000-0000-0000-0000", codeOf(ByteArray(32)))
        assertEquals("ZZZZ-ZZZZ-ZZZZ-ZZZZ", codeOf(ByteArray(32) { -1 }))
        assertEquals("only the first ten bytes count", codeOf(sha), codeOf(sha.copyOf(10) + ByteArray(22)))
    }

    @Test fun typing() {
        val root = ca("BCC Test").certificate
        val code = serverCode(root.encoded)
        assertTrue(Regex("([0-9A-HJKMNP-TV-Z]{4}-){3}[0-9A-HJKMNP-TV-Z]{4}").matches(code))
        assertTrue(codeFits(code, root))
        assertTrue(codeFits(" " + code.lowercase().replace("-", "") + " ", root))
        assertTrue(codeFits(code.replace('-', ' ').replace('0', 'o').replace('1', 'l'), root))
        assertTrue(codeFits(code.replace('0', 'O').replace('1', 'I'), root))
        assertFalse(codeFits("", root))
        assertFalse(codeFits(code.dropLast(1), root))
        assertFalse(codeFits(code + "0", root))
        assertFalse(codeFits(code.dropLast(1) + if (code.last() == 'A') 'B' else 'A', root))
        assertFalse(codeFits(code, ca("BCC Test").certificate))
    }

    @Test fun trusts_built_in_and_the_confirmed_one_only() {
        val first = ca("first"); val second = ca("second"); val third = ca("third")
        val file = File(tmp.root, "server-root.der")
        val trust = ServerTrust(listOf(first.certificate), file)
        val client = pinnedClient(trust)
        val a = server(leaf(first)); val b = server(leaf(second)); val c = server(leaf(third))
        assertNull(get(client, a))
        val e = get(client, b)
        assertTrue("$e", e is IOException && e.unknownServer())

        trust.save(second.certificate)
        assertNull("the client that is already in use gets on", get(client, b))
        assertNull(get(client, a))
        assertTrue(get(client, c)!!.unknownServer())
        // the next start of the app
        val again = pinnedClient(ServerTrust(listOf(first.certificate), file))
        assertNull(get(again, a)); assertNull(get(again, b)); assertNotNull(get(again, c))
        // another server: the earlier one is forgotten
        trust.save(third.certificate)
        val now = pinnedClient(ServerTrust(listOf(first.certificate), file))
        assertNull(get(now, c)); assertNull(get(now, a)); assertTrue(get(now, b)!!.unknownServer())
        // a broken file leaves the built-in one
        file.writeText("rubbish")
        val broken = pinnedClient(ServerTrust(listOf(first.certificate), file))
        assertNull(get(broken, a)); assertNotNull(get(broken, c))
    }

    @Test fun other_certificate_problems_are_no_question() {
        val own = ca("own"); val foreign = ca("foreign")
        val client = pinnedClient(ServerTrust(listOf(own.certificate)))
        val expired = get(client, server(leaf(own, till = System.currentTimeMillis() - 86_400_000)))
        assertTrue("$expired", expired != null && !expired.unknownServer())
        val name = get(client, server(leaf(own, host = "somewhere.else")))
        assertTrue("$name", name != null && !name.unknownServer())
        val both = get(client, server(leaf(foreign, till = System.currentTimeMillis() - 86_400_000)))
        assertTrue("$both", both != null && !both.unknownServer())
        assertFalse(IOException("connection refused").unknownServer())
    }

    @Test fun fetches_the_root_and_nothing_else() {
        val root = ca("new server")
        val nas = server(leaf(root))
        var asked = 0
        val site = server(leaf(root)) { asked++; MockResponse(body = root.certificatePem()) }
        assertEquals(root.certificate, newServerRoot(url(nas), site.port))
        assertEquals(1, asked)
        val r = site.takeRequest()
        assertEquals("/bcc-root-ca.crt", r.url.encodedPath)
        assertNull(r.headers["Authorization"]); assertNull(r.headers["Cookie"])
        // address with a slash, a path or a user name in it
        assertEquals(root.certificate, newServerRoot(url(nas) + "/", site.port))
        assertNull("http is never asked", newServerRoot("http://127.0.0.1:${nas.port}", site.port))
        assertNull(newServerRoot("nonsense", site.port))
    }

    @Test fun refuses_what_is_no_root_of_this_server() {
        val root = ca("new server"); val nas = server(leaf(root))
        fun from(body: String, code: Int = 200) = newServerRoot(url(nas), server(leaf(root)) { MockResponse(code = code, body = body) }.port)
        val good = root.certificatePem()
        assertNotNull(from(good))
        assertNull("not found", from(good, 404))
        assertNull("a redirect is not followed", newServerRoot(url(nas), server(leaf(root)) { MockResponse.Builder().code(302).setHeader("Location", url(nas)).build() }.port))
        assertNull("no certificate", from("<html>hello</html>"))
        assertNull("two certificates", from(good + ca("other").certificatePem()))
        assertNull("too large", from("#".repeat(17 * 1024) + "\n" + good))
        assertNull("not the one of this server", from(ca("other").certificatePem()))
        assertNull("may not sign others", from(leaf(root).certificatePem()))
        assertNull(parseRoot(ByteArray(0)))
        // signed by somebody else, although it may sign others
        val middle = HeldCertificate.Builder().commonName("middle").certificateAuthority(0).signedBy(ca("top").let { HeldCertificate.Builder().commonName("top2").certificateAuthority(1).build() }).build()
        assertNull(parseRoot(middle.certificatePem().toByteArray()))
        assertEquals(root.certificate, parseRoot(good.toByteArray()))
        assertEquals("DER as well", root.certificate, parseRoot(root.certificate.encoded))
    }

    @Test fun host_name_is_still_checked() {
        val root = ca("new server")
        val site = server(leaf(root)) { MockResponse(body = root.certificatePem()) }
        assertNull(newServerRoot(url(server(leaf(root, host = "other.host"))), site.port))
    }

    @Test fun sign_in_goes_on_after_the_code() {
        val old = ca("old"); val root = ca("new server")
        val nas = server(leaf(root)) { MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(Buffer().writeUtf8("""{"token":"t","user":"testa"}""")).build() }
        val site = server(leaf(root)) { MockResponse(body = root.certificatePem()) }
        val trust = ServerTrust(listOf(old.certificate)); val http = pinnedClient(trust)
        val api = NasApi(url(nas), http)
        val e = runCatching { api.login("testa", "geheim") }.exceptionOrNull()
        assertTrue("$e", e!!.unknownServer())
        assertEquals("the password never went there", 0, nas.requestCount)
        val got = newServerRoot(url(nas), site.port)!!
        assertTrue(codeFits(serverCode(root.certificate.encoded), got))
        trust.save(got)
        api.login("testa", "geheim")
        assertEquals("t", api.token)
    }
}
