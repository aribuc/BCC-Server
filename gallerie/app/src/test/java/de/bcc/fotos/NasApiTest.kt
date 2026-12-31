package de.bcc.fotos

import de.bcc.fotos.data.ApiException
import de.bcc.fotos.data.LibraryCache
import de.bcc.fotos.data.NasApi
import de.bcc.fotos.data.NasJson
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Album
import de.bcc.fotos.data.Uploaded
import de.bcc.fotos.data.isAllowedBase
import de.bcc.fotos.data.pinnedClient
import de.bcc.fotos.data.uploadDir
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.Collections
import javax.net.ssl.SSLException

class NasApiTest {
    private lateinit var server: MockWebServer
    private val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    @Before
    fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun stop() = server.close()

    private fun api(token: String? = "geheim") =
        NasApi("http://127.0.0.1:${server.port}", OkHttpClient(), token)

    private fun reply(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return handler(request)
            }
        }
    }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

    @Test
    fun nullFieldsAreTreatedLikeMissing() {
        val m = NasJson.decodeFromString<NasMedia>(
            """{"id":1,"path":"a.jpg","mime":null,"kind":null,"space":null,"camera":null,"added":null,"favorite":null,"taken":null,"neu":42}""",
        )
        assertEquals(1L, m.id)
        assertEquals("", m.mime)
        assertEquals(0L, m.added)
        assertFalse(m.favorite)
        assertNull(m.taken)
        val up = NasJson.decodeFromString<Uploaded>("""{"path":null,"skipped":null,"id":null,"sha256":null}""")
        assertEquals("", up.path)
        assertFalse(up.skipped)
        val album = NasJson.decodeFromString<Album>("""{"id":3,"name":null,"mine":null,"shared":null,"count":null,"updated":null,"cover":null}""")
        assertEquals(3L, album.id)
        assertEquals("", album.name)
        assertEquals(0L, album.count)
    }

    @Test
    fun postsCarryBccHeaderAndBearerToken() {
        reply { json("""{"ok":true}""") }
        val api = api()
        api.logout()
        assertEquals(1, requests.size)
        requests.forEach {
            assertEquals("POST", it.method)
            assertEquals("1", it.headers["X-BCC-Request"])
        }
        assertEquals("Bearer geheim", requests[0].headers["Authorization"])
    }

    @Test
    fun oldAccountLogsInOnceTheOldWayAndThenSetsUpSrp() {
        reply {
            when (it.url.encodedPath) {
                "/api/auth/srp/start" -> json("""{"mode":"legacy"}""")
                "/api/photos/login" -> json("""{"user":"mia","token":"t0k"}""")
                else -> json("""{"ok":true}""")
            }
        }
        val api = api(token = null)
        assertEquals("mia", api.login("mia", "1234"))
        assertEquals("t0k", api.token)
        assertEquals(listOf("/api/auth/srp/start", "/api/photos/login", "/api/auth/srp/register"), requests.map { it.url.encodedPath })
        val login = requests[1]
        assertNull(login.headers["Authorization"])
        assertEquals("1", login.headers["X-BCC-Request"])
        assertEquals(JsonPrimitive("1234"), NasJson.parseToJsonElement(login.body!!.utf8()).jsonObject["password"])
        // die PIN-Prüfdaten gehen mit dem neuen Token, die PIN selbst nicht
        val reg = requests[2]
        assertEquals("Bearer t0k", reg.headers["Authorization"])
        val regBody = reg.body!!.utf8()
        assertFalse(regBody.contains("1234"))
        assertTrue(NasJson.parseToJsonElement(regBody).jsonObject.keys.containsAll(listOf("salt", "iter", "v")))
    }

    @Test
    fun srpLoginNeverSendsThePinAndChecksTheServer() {
        reply {
            when (it.url.encodedPath) {
                "/api/auth/srp/start" -> json("""{"mode":"srp","sid":"s1","salt":"AAAAAAAAAAAAAAAAAAAAAA","iter":1000,"B":"Ag"}""")
                else -> json("""{"user":"mia","token":"t0k","M2":"AAAA"}""")
            }
        }
        val api = api(token = null)
        try {
            api.login("Mia", "1234", device = "d1")
            fail()
        } catch (e: ApiException) {
            assertEquals(0, e.status)       // falsche Server-Antwort -> nicht angemeldet
        }
        assertNull(api.token)
        assertEquals(listOf("/api/auth/srp/start", "/api/auth/srp/finish"), requests.map { it.url.encodedPath })
        requests.forEach { assertFalse(it.body!!.utf8().contains("1234")) }
        val finish = NasJson.parseToJsonElement(requests[1].body!!.utf8()).jsonObject
        assertEquals(JsonPrimitive("d1"), finish["device"])
        assertEquals(JsonPrimitive("photos"), NasJson.parseToJsonElement(requests[0].body!!.utf8()).jsonObject["app"])
    }

    @Test
    fun errorDetailIsShown() {
        reply { json("""{"detail":"NAS-Platte nicht verbunden"}""", 503) }
        try {
            api().info()
            fail()
        } catch (e: ApiException) {
            assertEquals(503, e.status)
            assertEquals("NAS-Platte nicht verbunden", e.detail)
        }
        reply { json("kaputt", 507) }
        try {
            api().info()
            fail()
        } catch (e: ApiException) {
            assertEquals("Das NAS antwortet mit Fehler 507.", e.detail)
        }
    }

    @Test
    fun onlyHttpsOrLoopback() {
        assertTrue(isAllowedBase("https://192.168.178.89:8443"))
        assertTrue(isAllowedBase("http://127.0.0.1:1234"))
        assertFalse(isAllowedBase("http://192.168.178.89"))
        assertFalse(isAllowedBase("ftp://x"))
    }

    @Test
    fun uploadDirIsGalleryYearMonth() {
        assertEquals("Galerie/2024/05", uploadDir(2024, 5))
        assertEquals("Galerie/1999/12", uploadDir(1999, 12))
    }

    @Test
    fun pinnedClientRejectsOtherCas() {
        // Fremde CA (wie ein öffentliches oder untergeschobenes Zertifikat) → Handshake muss scheitern.
        val ca = HeldCertificate.Builder().certificateAuthority(0).build()
        val leaf = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName("127.0.0.1").build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build().sslSocketFactory())
        reply { json("""{"used":5}""") }
        val bundled = File("src/main/res/raw/bcc_ca.pem")
        val pinned = NasApi("https://127.0.0.1:${server.port}", pinnedClient(bundled.inputStream()), "t")
        try {
            pinned.info()
            fail("fremde CA akzeptiert")
        } catch (_: SSLException) {
        }
        // Mit der richtigen CA klappt es (Hostname-Prüfung inklusive).
        val trusting = NasApi("https://127.0.0.1:${server.port}", pinnedClient(ca.certificatePem().byteInputStream()), "t")
        assertEquals(5L, trusting.info().used)
    }
}
