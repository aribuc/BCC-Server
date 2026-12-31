package de.bcc.fotos

import de.bcc.fotos.backup.backupTodo
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.e2e.E2e
import de.bcc.fotos.e2e.E2eException
import de.bcc.fotos.e2e.JsonHttp
import de.bcc.fotos.e2e.LockedApi
import de.bcc.fotos.e2e.LockedInfo
import de.bcc.fotos.e2e.LockedSession
import de.bcc.fotos.e2e.LockedStore
import de.bcc.fotos.e2e.NewLockedDevice
import de.bcc.fotos.e2e.Node
import de.bcc.fotos.e2e.SpaceKey
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.Collections

/** Fotos in den gesperrten Ordner: erst „backup-skip“, dann der Umzug nach locked:<person> (parent null). */
class LockedMoveTest {
    private lateinit var server: MockWebServer
    private val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
    private val me = "anna"
    private val own = SpaceKey("own:$me", E2e.random(32).also { it[0] = 1 })
    private val lockedKey get() = SpaceKey("locked:$me", lockedD.copyOf())
    private val lockedD = E2e.scalar(E2e.newKeyPair().private)

    /** Was der Server hält: Einstellungen (versiegelt) und die zuletzt geschriebenen Knoten. */
    private val prefs = HashMap<String, String>()
    private val seqs = HashMap<String, Long>()
    private val nodes = LinkedHashMap<String, JSONObject>()
    private var failPrefs = false
    /** Was an den gesperrten Ordner selbst ging (Pfad, Inhalt); [refuse] = der Server lehnt ab (409). */
    private val posts: MutableList<Pair<String, JSONObject>> = Collections.synchronizedList(mutableListOf())
    private var refuse: String? = null
    /** Läuft vor dem nächsten PUT einer Einstellung (einmal): ein anderes Gerät schreibt dazwischen. */
    private var otherDevice: (() -> Unit)? = null

    @Before
    fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.url.encodedPath
                val body = request.body?.utf8()?.takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
                return when {
                    request.method == "GET" && path == "/api/store/prefs" ->
                        json(JSONObject().put("prefs", JSONObject(prefs as Map<*, *>)).put("seqs", JSONObject(seqs as Map<*, *>)).toString())
                    request.method == "PUT" && path.startsWith("/api/store/prefs/") -> {
                        if (failPrefs) return json("""{"detail":"kaputt"}""", 500)
                        otherDevice?.let { otherDevice = null; it() }
                        val k = path.substringAfterLast('/')
                        // wie der Server: mit "seq" nur schreiben, wenn es noch der erwartete Stand ist (0 = gibt es nicht)
                        if (body!!.has("seq") && body.getLong("seq") != (seqs[k] ?: 0L)) {
                            return json("""{"detail":"Die Einstellung wurde inzwischen geändert."}""", 409)
                        }
                        prefs[k] = body.getString("blob"); seqs[k] = (seqs[k] ?: 0L) + 1
                        json(JSONObject().put("ok", true).put("seq", seqs[k]).toString())
                    }
                    request.method == "PUT" && path.startsWith("/api/store/nodes/") -> {
                        val id = path.substringAfterLast('/')
                        nodes[id] = JSONObject(body.toString()).put("id", id).put("deleted_at", JSONObject.NULL)
                            .put("updated_at", 1).put("created_at", 1).put("by", me)
                        json("""{"ok":true,"created":false}""")
                    }
                    request.method == "GET" && path == "/api/store/changes" -> {
                        assertEquals("1", request.url.queryParameter("locked"))
                        json(JSONObject().put("nodes", JSONArray(nodes.values.toList())).put("seq", 5).put("more", false).put("purged", 0).toString())
                    }
                    request.method == "POST" && path.startsWith("/api/store/locked") -> {
                        posts += path to body!!
                        refuse?.let { json(JSONObject().put("detail", it).toString(), 409) } ?: json("""{"ok":true}""")
                    }
                    else -> json("""{"detail":"unbekannt"}""", 404)
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
    private fun store() = LockedStore(JsonHttp("http://127.0.0.1:${server.port}", OkHttpClient(), "t"), me)
    private fun api() = LockedApi(JsonHttp("http://127.0.0.1:${server.port}", OkHttpClient(), "t"), me)

    private fun ownPhoto(id: String, name: String, sha: String?, space: String = own.id) = Node(
        id, space, "galerie-dir", false, name, 5000, 1_700_000_000, "image/jpeg", sha, E2e.random(16), null, me, null,
        E2e.newKey(), "fp", 2, "rk", 1,
        JSONObject().put("n", name).put("s", 5000).put("m", 1_700_000_000).put("t", "image/jpeg").put("h", sha)
            .put("x", JSONObject().put("taken", 1_715_524_215L)),
    )

    private val sha1 = "ab".repeat(32)
    private val sha2 = "cd".repeat(32)

    @Test
    fun backupSkipIsWrittenBeforeTheNodeMovesToLockedWithoutParent() = runBlocking {
        val s = LockedSession(lockedKey)
        val photo = ownPhoto("n1", "geheim.jpg", sha1)
        store().moveIn(s, own, listOf(photo))

        val order = requests.map { "${it.method} ${it.url.encodedPath}" }
        val skipAt = order.indexOf("PUT /api/store/prefs/backup-skip")
        val moveAt = order.indexOf("PUT /api/store/nodes/n1")
        assertTrue("backup-skip fehlt: $order", skipAt >= 0)
        assertTrue("Umzug fehlt: $order", moveAt >= 0)
        assertTrue("backup-skip muss vor dem Umzug kommen: $order", skipAt < moveAt)

        // backup-skip: versiegelt mit dem eigenen Raum, JSON-Liste der SHA-256
        assertEquals(listOf(sha1), JSONArray(LockedApi.openPrefs(own, "backup-skip", prefs.getValue("backup-skip"))).let { a ->
            (0 until a.length()).map { a.getString(it) } })
        assertEquals(setOf(sha1), api().backupSkip(own))

        // der Knoten: locked:<ich>, ohne Ordner, Schlüssel und Name mit dem gesperrten Raum, Fingerabdruck des gesperrten Raums
        val body = nodes.getValue("n1")
        val lk = lockedKey
        assertEquals("locked:anna", body.getString("space"))
        assertTrue(body.isNull("parent"))
        assertEquals("file", body.getString("kind"))
        assertEquals(E2e.roundSize(5000), body.getLong("size"))
        assertEquals(2, body.getInt("chunks"))
        assertArrayEquals(photo.fk, lk.unwrapFk("n1", body.getString("fkwrap"), "rk"))
        assertEquals(E2e.fp(lk.fpKey, ByteArray(32) { 0xab.toByte() }), body.getString("fp"))
        val meta = JSONObject(String(E2e.open(photo.fk, body.getString("meta"), "meta:n1"), Charsets.UTF_8))
        assertEquals("geheim.jpg", meta.getString("n"))
        assertEquals(1_715_524_215L, meta.getJSONObject("x").getLong("taken"))

        // danach liest die Sitzung den Ordner mit locked=1 – nur im Speicher
        val n = s.node("n1")
        assertNotNull(n)
        assertEquals("geheim.jpg", n!!.name)
        assertEquals(sha1, n.sha)
    }

    @Test
    fun nothingMovesWhenBackupSkipCannotBeWritten() = runBlocking {
        failPrefs = true
        try {
            store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
            fail("hätte scheitern müssen")
        } catch (e: E2eException) { assertEquals(500, e.code) }
        assertTrue(requests.none { it.url.encodedPath.startsWith("/api/store/nodes/") })
    }

    @Test
    fun onlyOwnFilesCanBeLockedAndNothingIsSent() = runBlocking {
        try {
            store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("f1", "familie.jpg", sha1, space = "family")))
            fail("hätte scheitern müssen")
        } catch (e: E2eException) { assertEquals(400, e.code) }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun knownShaIsNotWrittenTwiceAndListIsKept() = runBlocking {
        api().putBackupSkip(own, listOf(sha2, sha1))
        requests.clear()
        store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
        assertTrue(requests.none { it.method == "PUT" && it.url.encodedPath == "/api/store/prefs/backup-skip" })
        store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n2", "b.jpg", "ef".repeat(32))))
        assertEquals(setOf(sha2, sha1, "ef".repeat(32)), api().backupSkip(own))
    }

    @Test
    fun photoWithoutShaIsRefusedAndNothingIsSent() = runBlocking {
        try {
            store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1), ownPhoto("n2", "ohne.jpg", null)))
            fail("hätte scheitern müssen")
        } catch (e: E2eException) {
            assertEquals(400, e.code)
            assertEquals(LockedApi.NO_SHA, e.message)
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun backupSkipWrittenMeanwhileByAnotherDeviceIsMergedNotLost() = runBlocking {
        api().putBackupSkip(own, listOf(sha2))
        requests.clear()
        val sha3 = "ef".repeat(32)
        // zwischen Lesen und Schreiben dieses Handys schreibt ein anderes Gerät sha3 dazu
        otherDevice = {
            prefs["backup-skip"] = LockedApi.sealPrefs(own, "backup-skip", JSONArray(listOf(sha2, sha3)).toString())
            seqs["backup-skip"] = seqs.getValue("backup-skip") + 1
        }
        store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
        assertEquals(setOf(sha2, sha3, sha1), api().backupSkip(own))
        val puts = requests.count { it.method == "PUT" && it.url.encodedPath == "/api/store/prefs/backup-skip" }
        assertEquals("erst 409, dann neu gelesen und zusammengeführt", 2, puts)
        assertTrue(nodes.containsKey("n1"))
    }

    @Test
    fun backupSkipGivesUpAfterThreeConflictsAndNothingMoves() = runBlocking {
        var n = 0
        fun meddle() { seqs["backup-skip"] = (seqs["backup-skip"] ?: 0L) + 1; if (++n < 5) otherDevice = ::meddle }
        otherDevice = ::meddle
        try {
            store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
            fail("hätte scheitern müssen")
        } catch (e: E2eException) { assertEquals(409, e.code) }
        assertEquals(3, requests.count { it.method == "PUT" && it.url.encodedPath == "/api/store/prefs/backup-skip" })
        assertTrue(requests.none { it.url.encodedPath.startsWith("/api/store/nodes/") })
    }

    @Test
    fun closedSessionForgetsKeyAndFiles() = runBlocking {
        val s = LockedSession(lockedKey)
        store().moveIn(s, own, listOf(ownPhoto("n1", "a.jpg", sha1)))
        val fk = s.node("n1")!!.fk
        s.close()
        assertTrue(s.files().isEmpty())
        assertTrue(s.key.d.all { it == 0.toByte() } && s.key.kw.all { it == 0.toByte() })
        assertTrue(fk.all { it == 0.toByte() })
        try { store().moveIn(s, own, listOf(ownPhoto("n2", "b.jpg", sha2))); fail() } catch (e: E2eException) { }
    }

    @Test
    fun backupSkipsShaInSkipList() {
        val a = LocalMedia(1, "a.jpg", false, null, 10, 5, "image/jpeg")
        val b = LocalMedia(2, "b.jpg", false, null, 10, 5, "image/jpeg")
        val c = LocalMedia(3, "c.jpg", false, null, 10, 5, "image/jpeg")
        val d = LocalMedia(4, "d.jpg", false, null, 10, 5, "image/jpeg")
        val e = LocalMedia(5, "e.jpg", false, null, 10, 5, "image/jpeg")   // noch ohne Prüfsumme
        val hashes = mapOf(a.hashKey to "aa", b.hashKey to "BB", c.hashKey to "cc", d.hashKey to "dd")
        val todo = backupTodo(listOf(a, b, c, d, e), hashes, onNas = setOf("cc"), noBackup = setOf("dd"), locked = setOf("bb"))
        assertEquals(listOf(a), todo)
    }

    /** Der Server nimmt ein Foto nur für den Ordner von heute: Jedes gesperrte Foto nennt dessen Schlüssel. */
    @Test
    fun everyLockedPhotoNamesTheFolderItWasSealedFor() = runBlocking {
        store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
        assertEquals(E2e.b64(E2e.publicFromScalar(lockedD)), nodes["n1"]!!.getString("skey"))
    }

    @Test
    fun setUpAnewSaysSoAndPassesOnWhyItIsRefused() = runBlocking {
        val dev = NewLockedDevice("phone-0001", E2e.rawPublic(E2e.newKeyPair().public))
        api().setup(dev, "Handy")
        assertTrue("the first folder never replaces one", !posts.last().second.has("replace"))
        val key = api().setup(dev, "Handy", anew = true)
        val sent = posts.last().second
        assertTrue(sent.getBoolean("replace"))
        assertEquals(E2e.b64(E2e.publicFromScalar(key.d)), sent.getString("pub"))
        refuse = "Im gesperrten Ordner liegen noch Fotos. Neu einrichten geht nur, wenn er leer ist."
        assertEquals(refuse, try { api().setup(dev, "Handy", anew = true); "?" } catch (e: E2eException) { e.message })
        assertTrue(try { api().setup(dev, "Handy"); "?" } catch (e: E2eException) { e.message!! }.contains("gibt es schon"))
    }

    /** Neuer Wiederherstellungs-Code, der Ordner war dabei zu: Die Notfallkopie geht weiter mit dem Code davor auf. */
    @Test
    fun theCodeBeforeTheNewOneStillOpensTheEmergencyCopy() = runBlocking {
        val code = E2e.newRecoveryCode()
        val salt = E2e.random(16)
        val kdf = JSONObject().put("v", 1).put("rc", JSONObject().put("salt", E2e.b64(salt)).put("rounds", 1000)).toString()
        val wrap = LockedApi.wrapRecovery(me, E2e.pbkdf2(code, salt, 1000), lockedD)
        val info = LockedInfo(true, E2e.b64(E2e.publicFromScalar(lockedD)), emptyList(), wrap, kdf)
        val dev = NewLockedDevice("phone-0002", E2e.rawPublic(E2e.newKeyPair().public))
        val typed = code.lowercase().chunked(4).joinToString("-")
        assertArrayEquals(lockedD, api().unlockWithRecovery(info, typed, { dev }, "Handy").d)
        assertEquals(listOf("/api/store/locked/devices", "/api/store/locked/devices/phone-0002/grant"), posts.map { it.first })
        assertEquals(LockedApi.OLDER_CODE,
            try { api().unlockWithRecovery(info, E2e.newRecoveryCode(), { dev }, "Handy"); "?" } catch (e: E2eException) { e.message })
        assertEquals("a wrong code signs nothing in", 2, posts.size)
    }
}
