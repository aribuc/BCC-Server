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

/** Photos into the locked folder: first "backup-skip", then the move to locked:<person> (parent null). */
class LockedMoveTest {
    private lateinit var server: MockWebServer
    private val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
    private val me = "anna"
    private val own = SpaceKey("own:$me", E2e.random(32).also { it[0] = 1 })
    private val lockedKey get() = SpaceKey("locked:$me", lockedD.copyOf())
    private val lockedD = E2e.scalar(E2e.newKeyPair().private)

    /** What the server holds: settings (sealed) and the nodes written last. */
    private val prefs = HashMap<String, String>()
    private val seqs = HashMap<String, Long>()
    private val nodes = LinkedHashMap<String, JSONObject>()
    private var failPrefs = false
    /** What went to the locked folder itself (path, content); [refuse] = the server refuses (409). */
    private val posts: MutableList<Pair<String, JSONObject>> = Collections.synchronizedList(mutableListOf())
    private var refuse: String? = null
    /** Runs before the next PUT of a setting (once): another device writes in between. */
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
                        // like the server: with "seq" only write if it still is the expected state (0 = does not exist)
                        if (body!!.has("seq") && body.getLong("seq") != (seqs[k] ?: 0L)) {
                            return json("""{"detail":"The setting was changed in the meantime."}""", 409)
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
        assertTrue("backup-skip is missing: $order", skipAt >= 0)
        assertTrue("the move is missing: $order", moveAt >= 0)
        assertTrue("backup-skip must come before the move: $order", skipAt < moveAt)

        // backup-skip: sealed with one's own space, JSON list of the SHA-256
        assertEquals(listOf(sha1), JSONArray(LockedApi.openPrefs(own, "backup-skip", prefs.getValue("backup-skip"))).let { a ->
            (0 until a.length()).map { a.getString(it) } })
        assertEquals(setOf(sha1), api().backupSkip(own))

        // the node: locked:<me>, without a folder, key and name with the locked space, fingerprint of the locked space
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

        // after that the session reads the folder with locked=1 – only in memory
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
            fail("should have failed")
        } catch (e: E2eException) { assertEquals(500, e.code) }
        assertTrue(requests.none { it.url.encodedPath.startsWith("/api/store/nodes/") })
    }

    @Test
    fun onlyOwnFilesCanBeLockedAndNothingIsSent() = runBlocking {
        try {
            store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("f1", "familie.jpg", sha1, space = "family")))
            fail("should have failed")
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
            fail("should have failed")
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
        // between this phone's reading and writing another device adds sha3
        otherDevice = {
            prefs["backup-skip"] = LockedApi.sealPrefs(own, "backup-skip", JSONArray(listOf(sha2, sha3)).toString())
            seqs["backup-skip"] = seqs.getValue("backup-skip") + 1
        }
        store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
        assertEquals(setOf(sha2, sha3, sha1), api().backupSkip(own))
        val puts = requests.count { it.method == "PUT" && it.url.encodedPath == "/api/store/prefs/backup-skip" }
        assertEquals("first 409, then read again and merged", 2, puts)
        assertTrue(nodes.containsKey("n1"))
    }

    @Test
    fun backupSkipGivesUpAfterThreeConflictsAndNothingMoves() = runBlocking {
        var n = 0
        fun meddle() { seqs["backup-skip"] = (seqs["backup-skip"] ?: 0L) + 1; if (++n < 5) otherDevice = ::meddle }
        otherDevice = ::meddle
        try {
            store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
            fail("should have failed")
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
        val e = LocalMedia(5, "e.jpg", false, null, 10, 5, "image/jpeg")   // still without a checksum
        val hashes = mapOf(a.hashKey to "aa", b.hashKey to "BB", c.hashKey to "cc", d.hashKey to "dd")
        val todo = backupTodo(listOf(a, b, c, d, e), hashes, onNas = setOf("cc"), noBackup = setOf("dd"), locked = setOf("bb"))
        assertEquals(listOf(a), todo)
    }

    /** The server only takes a photo for the folder of today: every locked photo names its key. */
    @Test
    fun everyLockedPhotoNamesTheFolderItWasSealedFor() = runBlocking {
        store().moveIn(LockedSession(lockedKey), own, listOf(ownPhoto("n1", "a.jpg", sha1)))
        assertEquals(E2e.b64(E2e.publicFromScalar(lockedD)), nodes["n1"]!!.getString("skey"))
    }

    @Test
    fun setUpAnewSaysSoAndPassesOnWhyItIsRefused() = runBlocking {
        val dev = NewLockedDevice("phone-0001", E2e.rawPublic(E2e.newKeyPair().public))
        api().setup(dev, "Phone")
        assertTrue("the first folder never replaces one", !posts.last().second.has("replace"))
        val key = api().setup(dev, "Phone", anew = true)
        val sent = posts.last().second
        assertTrue(sent.getBoolean("replace"))
        assertEquals(E2e.b64(E2e.publicFromScalar(key.d)), sent.getString("pub"))
        refuse = "There still are photos in the locked folder. It can only be set up again when it is empty."
        assertEquals(refuse, try { api().setup(dev, "Phone", anew = true); "?" } catch (e: E2eException) { e.message })
        assertTrue(try { api().setup(dev, "Phone"); "?" } catch (e: E2eException) { e.message!! }.contains("already exists"))
    }

    /** New recovery code while the folder was closed: the emergency copy still opens with the code before it. */
    @Test
    fun theCodeBeforeTheNewOneStillOpensTheEmergencyCopy() = runBlocking {
        val code = E2e.newRecoveryCode()
        val salt = E2e.random(16)
        val kdf = JSONObject().put("v", 1).put("rc", JSONObject().put("salt", E2e.b64(salt)).put("rounds", 1000)).toString()
        val wrap = LockedApi.wrapRecovery(me, E2e.pbkdf2(code, salt, 1000), lockedD)
        val info = LockedInfo(true, E2e.b64(E2e.publicFromScalar(lockedD)), emptyList(), wrap, kdf)
        val dev = NewLockedDevice("phone-0002", E2e.rawPublic(E2e.newKeyPair().public))
        val typed = code.lowercase().chunked(4).joinToString("-")
        assertArrayEquals(lockedD, api().unlockWithRecovery(info, typed, { dev }, "Phone").d)
        assertEquals(listOf("/api/store/locked/devices", "/api/store/locked/devices/phone-0002/grant"), posts.map { it.first })
        assertEquals(LockedApi.OLDER_CODE,
            try { api().unlockWithRecovery(info, E2e.newRecoveryCode(), { dev }, "Phone"); "?" } catch (e: E2eException) { e.message })
        assertEquals("a wrong code signs nothing in", 2, posts.size)
    }
}
