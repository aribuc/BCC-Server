package net.bcc.app

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory stand-in for /api/keys and /api/store/spaces (same rules as server/bcc/routes_keys.py / routes_store.py). */
class FakeServer {
    val keys = mutableMapOf<String, JSONObject>()
    val devices = mutableMapOf<String, MutableList<JSONObject>>()
    val pairs = mutableMapOf<String, JSONObject>()
    val spaces = mutableMapOf<String, String>()                       // id -> pub
    val members = mutableMapOf<String, MutableMap<String, String>>()  // space -> member -> wrap
    val persons = mutableListOf<String>()
    var nextCode = 0

    fun client(user: String, session: String) = object : Http {
        override suspend fun get(path: String): JSONObject = when {
            path == "/api/keys/me" -> JSONObject().put("keys", keys[user] ?: JSONObject.NULL).put("devices", JSONArray(devices[user] ?: listOf<JSONObject>()))
            path == "/api/keys/devices" -> JSONObject().put("devices", JSONArray(devices[user] ?: listOf<JSONObject>()))
            path.endsWith("/result") -> {
                val p = pairs[path.split("/")[4]] ?: throw ApiException(404, "x")
                if (p.getString("session") != session) throw ApiException(404, "x")
                if (!p.has("wrap")) JSONObject().put("waiting", true)
                else { pairs.remove(p.getString("code")); devices.getOrPut(user) { mutableListOf() } += p.getJSONObject("device"); JSONObject().put("wrap", p.getString("wrap")) }
            }
            path.startsWith("/api/keys/pair/") -> JSONObject().put("device", (pairs[path.split("/")[4]] ?: throw ApiException(404, "x")).getJSONObject("device"))
            path == "/api/store/spaces" -> {
                val out = JSONArray()
                for ((id, pub) in spaces) {
                    val m = members[id] ?: continue
                    val w = m[user] ?: continue
                    val s = JSONObject().put("id", id).put("pub", pub).put("wrap", w).put("missing", JSONArray()).put("pending_devices", JSONArray())
                    if (id == "family") persons.filter { it !in m && keys[it] != null }.forEach { s.getJSONArray("missing").put(JSONObject().put("name", it).put("pub", keys[it]!!.getString("pub"))) }
                    out.put(s)
                }
                JSONObject().put("spaces", out).put("creatable", JSONArray(listOf("own:$user", "family").filter { it !in spaces }))
            }
            else -> error(path)
        }

        override suspend fun post(path: String, body: JSONObject): JSONObject = when {
            path == "/api/keys/pair" -> {
                val code = "CODE${nextCode++}"
                pairs[code] = JSONObject().put("code", code).put("session", session).put("device", body.getJSONObject("device"))
                JSONObject().put("code", code)
            }
            path.endsWith("/approve") -> {
                val p = pairs[path.split("/")[4]]!!
                if (p.getString("session") == session) throw ApiException(403, "x")
                p.put("wrap", body.getString("wrap")); JSONObject()
            }
            path == "/api/keys/rc" -> { keys[user]!!.put("mk_rc", body.getString("mk_rc")).put("kdf", body.getString("kdf")); JSONObject() }
            path == "/api/store/spaces" -> {
                val id = body.getString("id")
                if (id in spaces) throw ApiException(409, "x")
                spaces[id] = body.getString("pub"); members[id] = mutableMapOf(user to body.getString("wrap")); JSONObject()
            }
            path.endsWith("/grant") -> { members[path.split("/")[4]]!![body.getString("member")] = body.getString("wrap"); JSONObject() }
            else -> error(path)
        }

        override suspend fun put(path: String, body: JSONObject): JSONObject {
            check(path == "/api/keys")
            val old = keys[user]
            if (old != null && old.getString("pub") != body.getString("pub")) throw ApiException(409, "x")
            if (old == null) keys[user] = JSONObject().put("pub", body.getString("pub")).put("priv", body.getString("priv")).put("mk_rc", JSONObject.NULL).put("kdf", JSONObject.NULL)
            devices.getOrPut(user) { mutableListOf() } += body.getJSONObject("device")
            return JSONObject()
        }

        override suspend fun delete(path: String): JSONObject = JSONObject()
    }
}

class MemSecrets : Secrets {
    val m = mutableMapOf<String, ByteArray>()
    override fun get(name: String) = m[name]
    override fun put(name: String, value: ByteArray?) { if (value == null) m.remove(name) else m[name] = value }
}

class KeysTest {
    private val srv = FakeServer().apply { persons += listOf("anna", "ben") }

    private fun km(user: String, dev: String, s: MemSecrets = MemSecrets()) = KeyManager(srv.client(user, dev), s, dev, "Device $dev", user)

    @Test fun firstDeviceCreatesKeyAndSpaces() = runBlocking {
        val a = km("anna", "d1")
        assertEquals(KeyManager.Status.READY, a.load())
        assertTrue(a.createdNow)
        assertNotNull(a.own()); assertNotNull(a.spaces["family"])
        assertEquals(setOf("own:anna", "family"), srv.spaces.keys)
        assertEquals(1, srv.devices["anna"]!!.size)
    }

    @Test fun restartUnlocksFromLocalSecret() = runBlocking {
        val s = MemSecrets()
        km("anna", "d1", s).load()
        val again = km("anna", "d1", s)
        assertEquals(KeyManager.Status.READY, again.load())
        assertFalse(again.createdNow)
        assertNotNull(again.own())
    }

    @Test fun offlineStartUsesTheLastServerAnswers() = runBlocking {
        val s = MemSecrets()
        val online = km("anna", "d1", s)
        online.load()
        val offline = KeyManager(object : Http {
            override suspend fun get(path: String): JSONObject = throw java.io.IOException("offline")
            override suspend fun post(path: String, body: JSONObject): JSONObject = throw java.io.IOException("offline")
            override suspend fun put(path: String, body: JSONObject): JSONObject = throw java.io.IOException("offline")
            override suspend fun delete(path: String): JSONObject = throw java.io.IOException("offline")
        }, s, "d1", "Device d1", "anna")
        assertEquals(KeyManager.Status.READY, offline.loadOffline())
        assertArrayEquals(online.own()!!.d, offline.own()!!.d)
        assertArrayEquals(online.spaces["family"]!!.d, offline.spaces["family"]!!.d)
    }

    @Test fun offlineStartNeedsAnEarlierOnlineStart() {
        assertNull(km("anna", "d1").loadOffline())
    }

    @Test fun secondDevicePairsWithQrAndApproval() = runBlocking {
        val a = km("anna", "d1"); a.load()
        val b = km("anna", "d2")
        assertEquals(KeyManager.Status.LOCKED, b.load())
        val code = b.startPairing()
        assertFalse(b.pollPairing(code))
        val req = a.pairInfo("bccpair:$code")
        assertEquals("Device d2", req.name)
        a.approve(req)
        assertTrue(b.pollPairing(code))
        assertArrayEquals(a.identity!!.mk, b.identity!!.mk)
        assertArrayEquals(a.own()!!.d, b.own()!!.d)
        assertEquals(2, srv.devices["anna"]!!.size)
    }

    /** The Wi-Fi goes away while the QR code is shown, the code runs out, and it goes away again right after the key came. */
    @Test fun pairingWaitsThroughNetworkGapsAndTakesANewCode() = runBlocking {
        val a = km("anna", "d1"); a.load()
        val real = srv.client("anna", "d2")
        var gaps = 2; var cutAfterKey = true
        val shaky = object : Http by real {
            override suspend fun get(path: String): JSONObject {
                if (path.endsWith("/result") && gaps-- > 0) throw java.net.SocketTimeoutException("weg")
                if (path == "/api/store/spaces" && cutAfterKey) { cutAfterKey = false; throw java.net.SocketTimeoutException("weg") }
                return real.get(path)
            }
        }
        val b = KeyManager(shaky, MemSecrets(), "d2", "Device d2", "anna")
        assertEquals(KeyManager.Status.LOCKED, b.load())
        val codes = mutableListOf<String>(); val notes = mutableListOf<Exception?>(); var asked = 0
        b.pair({ codes += it }, { notes += it
            if (it == null && codes.size == 1 && ++asked == 2) srv.pairs.clear()                              // ran out
            if (it == null && codes.size == 2) runBlocking { a.approve(a.pairInfo(codes[1])) } }, pause = 1)
        assertEquals(2, codes.size)
        assertEquals(3, notes.count { it is java.net.SocketTimeoutException })
        assertArrayEquals(a.identity!!.mk, b.identity!!.mk)
        assertArrayEquals(a.own()!!.d, b.own()!!.d)
    }

    @Test fun otherBccAppOnSamePhoneGivesTheKey() = runBlocking {
        val a = km("anna", "d1"); a.load()
        val gallery = KeyManager(srv.client("anna", "d1g"), MemSecrets(), "d1g", "Gallerie", "anna", sibling = { a.identity!!.mk })
        assertEquals(KeyManager.Status.READY, gallery.load())
        assertFalse(gallery.createdNow)
        assertArrayEquals(a.own()!!.d, gallery.own()!!.d)
        assertEquals(2, srv.devices["anna"]!!.size)
        // a wrong key from another app is not kept
        val s = MemSecrets()
        val bad = KeyManager(srv.client("anna", "d9"), s, "d9", "x", "anna", sibling = { E2e.newKey() })
        assertEquals(KeyManager.Status.LOCKED, bad.load())
        assertNull(s.get("mk"))
    }

    @Test fun recoveryCodeUnlocks() = runBlocking {
        val a = km("anna", "d1"); a.load()
        val code = a.newRecoveryCode()
        val c = km("anna", "d3")
        assertEquals(KeyManager.Status.LOCKED, c.load())
        try { c.unlockWithCode("0000-0000-0000-0000-0000-0000"); error("wrong code accepted") } catch (e: ApiException) { }
        c.unlockWithCode(E2e.formatCode(code).lowercase())
        assertArrayEquals(a.identity!!.mk, c.identity!!.mk)
    }

    @Test fun recoveryCodeMadeAfterLoadUnlocks() = runBlocking {
        val a = km("anna", "d1"); a.load()
        a.newRecoveryCode()
        val c = km("anna", "d3")
        assertEquals(KeyManager.Status.LOCKED, c.load())
        srv.keys["anna"] = JSONObject(srv.keys["anna"]!!.toString())   // real server: every answer is a fresh copy
        val code = a.newRecoveryCode()          // new code made elsewhere (website) while this app waits
        c.unlockWithCode(code)
        assertArrayEquals(a.identity!!.mk, c.identity!!.mk)
    }

    @Test fun recoveryCodeKeepsCalendarPasswordPart() = runBlocking {
        val a = km("anna", "d1"); a.load()
        srv.keys["anna"]!!.put("kdf", """{"v":1,"pw":{"salt":"AAAA","rounds":600000},"rc":{"salt":"BBBB","rounds":100000}}""")
        val ka = km("anna", "d1", MemSecrets().apply { put("mk", a.identity!!.mk) }); ka.load()
        ka.newRecoveryCode()
        assertEquals("AAAA", JSONObject(srv.keys["anna"]!!.getString("kdf")).getJSONObject("pw").getString("salt"))
    }

    @Test fun newPersonGetsFamilyFolderFromMember() = runBlocking {
        val a = km("anna", "d1"); a.load()
        val b = km("ben", "e1"); b.load()
        assertNotNull(b.own()); assertEquals(null, b.spaces["family"])
        a.syncSpaces()                         // anna's app sees ben without access and grants it
        b.syncSpaces()
        assertArrayEquals(a.spaces["family"]!!.d, b.spaces["family"]!!.d)
    }

    @Test fun changedPersonKeyIsNotGrantedAutomatically() = runBlocking {
        val sa = MemSecrets()
        val a = km("anna", "d1", sa); a.load()
        srv.keys["ben"] = JSONObject().put("pub", E2e.b64(E2e.rawPublic(E2e.newKeyPair().public)))
        a.syncSpaces()                          // first time: remembered + granted
        srv.members["family"]!!.remove("ben")
        srv.keys["ben"]!!.put("pub", E2e.b64(E2e.rawPublic(E2e.newKeyPair().public)))   // server swapped the key
        a.syncSpaces()
        assertEquals(listOf("ben"), a.changedKeys)
        assertFalse("ben" in srv.members["family"]!!)
    }
}
