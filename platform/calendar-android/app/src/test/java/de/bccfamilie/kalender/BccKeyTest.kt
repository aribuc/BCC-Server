package de.bccfamilie.kalender

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A tiny stand-in for /api/calendar/me and /api/keys/... (same rules as server/bcc/routes_keys.py). */
private class FakeServer : KeyApi {
    var keys: JSONObject? = null                 // cal_keys row: pub, priv, mk_pw, mk_rc, kdf
    val devices = mutableListOf<String>()
    val pairs = mutableMapOf<String, JSONObject>()   // code -> device (+ wrap once approved)
    val calls = mutableListOf<String>()

    override suspend fun get(path: String): JSONObject {
        calls += "GET $path"
        return when {
            path == "/api/calendar/me" -> JSONObject().put("user", "anna").put("keys", keys ?: JSONObject.NULL)
            path == "/api/keys/me" -> JSONObject().put("keys", keys ?: JSONObject.NULL)
                .put("devices", JSONArray(devices.map { JSONObject().put("id", it) }))
            path.startsWith("/api/keys/pair/") && path.endsWith("/result") -> {
                val p = pairs[path.split("/")[4]] ?: throw ApiError(404, "Code unbekannt oder abgelaufen.")
                if (!p.has("wrap")) JSONObject().put("waiting", true)
                else { pairs.remove(path.split("/")[4]); devices += p.getString("id"); JSONObject().put("wrap", p.getString("wrap")) }
            }
            else -> throw ApiError(404, "?")
        }
    }

    override suspend fun post(path: String, body: JSONObject): JSONObject {
        calls += "POST $path"
        return when (path) {
            "/api/keys/pair" -> { val code = "ABCD2345"; pairs[code] = body.getJSONObject("device"); JSONObject().put("code", code) }
            "/api/keys/rc" -> { keys!!.put("mk_rc", body.getString("mk_rc")).put("kdf", body.getString("kdf")); JSONObject().put("ok", true) }
            else -> throw ApiError(404, "?")
        }
    }

    override suspend fun put(path: String, body: JSONObject): JSONObject {
        calls += "PUT $path"
        require(path == "/api/keys")
        val k = keys
        if (k != null && k.getString("pub") != body.getString("pub")) throw ApiError(409, "Schon ein BCC-Schlüssel")
        if (k == null) keys = JSONObject().put("pub", body.getString("pub")).put("priv", body.getString("priv"))
            .put("mk_pw", JSONObject.NULL).put("mk_rc", JSONObject.NULL).put("kdf", JSONObject.NULL)
        val id = body.getJSONObject("device").getString("id")
        if (id !in devices) devices += id
        return JSONObject().put("ok", true)
    }

    /** Another, already paired device (the BCC app) approves a pairing code. */
    fun approve(code: String, mk: ByteArray) {
        val d = pairs.getValue(code)
        d.put("wrap", Crypto.wrapFor(Crypto.publicFromRaw(Crypto.unb64(d.getString("pub"))), mk, "pair:$code", Crypto.PAIR_INFO))
    }
}

class BccKeyTest {
    @Test fun firstDeviceCreatesTheKeyWithoutPassword() = runBlocking {
        val s = FakeServer()
        val r = BccKey(s, "dev1", "Pixel (BCC Kalender)").load() as BccKey.Result.Ready
        assertTrue(r.createdNow)
        assertNull(r.bundle.mkPw)
        assertEquals(listOf("dev1"), s.devices)
        // what the server keeps opens with the master key the phone holds (as the BCC app would open it)
        val b = KeyBundle.of(s.keys)!!
        assertTrue(Keys.identity(b, r.identity.mk).pubRaw.contentEquals(r.identity.pubRaw))
    }

    @Test fun keyOfTheBccAppIsTakenFromTheSamephone() = runBlocking {
        val s = FakeServer()
        val bccApp = BccKey(s, "bcc-app", "Pixel (BCC-App)").load() as BccKey.Result.Ready
        val r = BccKey(s, "cal", "Pixel (BCC Kalender)", sibling = { bccApp.identity.mk }).load()
        r as BccKey.Result.Ready
        assertTrue(!r.createdNow && r.identity.mk.contentEquals(bccApp.identity.mk))
        assertEquals(listOf("bcc-app", "cal"), s.devices)       // the calendar shows up under "Geräte"
    }

    @Test fun otherPhonePairsWithACode() = runBlocking {
        val s = FakeServer()
        val first = BccKey(s, "bcc-app", "Pixel (BCC-App)").load() as BccKey.Result.Ready
        val cal = BccKey(s, "tablet", "Tablet (BCC Kalender)")
        val locked = cal.load() as BccKey.Result.Locked
        assertTrue(s.calls.none { it == "PUT /api/keys" && s.devices.contains("tablet") })   // nothing replaced
        val p = cal.startPairing()
        assertNull(cal.pollPairing(locked.bundle, p))              // still waiting
        s.approve(p.code, first.identity.mk)
        val id = cal.pollPairing(locked.bundle, p)!!
        assertTrue(id.mk.contentEquals(first.identity.mk))
        assertTrue("tablet" in s.devices)
        try { cal.pollPairing(locked.bundle, p); fail("used up") } catch (e: ApiError) { assertEquals(404, e.code) }
    }

    @Test fun wrongKeyInPairingIsRefused() = runBlocking {
        val s = FakeServer()
        BccKey(s, "bcc-app", "Pixel (BCC-App)").load()
        val cal = BccKey(s, "tablet", "Tablet (BCC Kalender)")
        val locked = cal.load() as BccKey.Result.Locked
        val p = cal.startPairing()
        s.approve(p.code, Crypto.newKey())
        try { cal.pollPairing(locked.bundle, p); fail("must not unlock") } catch (e: ApiError) { assertEquals(0, e.code) }
    }

    @Test fun recoveryCodeWorksInTheCalendarAndKeepsAnOldPassword() = runBlocking {
        val s = FakeServer()
        // key made by an older calendar version: calendar password + code
        val (old, oldId) = Keys.create("Sommer2026!", Crypto.newRecoveryCode())
        s.keys = old.toJson()
        val k = BccKey(s, "cal", "Pixel (BCC Kalender)")
        val locked = k.load() as BccKey.Result.Locked
        val (code, nb) = k.newRecoveryCode(locked.bundle, oldId)
        assertTrue(k.unlockWithCode(KeyBundle.of(s.keys)!!, Crypto.formatCode(code).lowercase()).mk.contentEquals(oldId.mk))
        assertTrue(Keys.unlockWithPassword(nb, "Sommer2026!").mk.contentEquals(oldId.mk))   // password part kept
        try { k.unlockWithCode(nb, Crypto.newRecoveryCode()); fail("wrong code") } catch (e: ApiError) { }
    }

    @Test fun keyWithoutRecoveryCodeSaysSo() = runBlocking {
        val s = FakeServer()
        BccKey(s, "bcc-app", "Pixel (BCC-App)").load()
        val b = KeyBundle.of(s.keys)!!
        try { BccKey(s, "x", "x").unlockWithCode(b, Crypto.newRecoveryCode()); fail() }
        catch (e: ApiError) { assertTrue(e.message!!.contains("keinen Wiederherstellungs-Code")) }
    }

    @Test fun storedBundleOfOlderVersionsStillReads() {
        val (b, _) = Keys.create("Sommer2026!", Crypto.newRecoveryCode())
        assertEquals(b, KeyBundle.of(JSONObject(b.toJson().toString())))
        val nopw = b.copy(mkPw = null, mkRc = null, kdf = null)
        assertEquals(nopw, KeyBundle.of(JSONObject(nopw.toJson().toString())))
    }
}
