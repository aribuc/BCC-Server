package net.bcc.app

import java.io.IOException
import java.security.PrivateKey
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** JSON calls to the server (NasApi in the app, a fake in tests). Errors: ApiException with the HTTP code. */
interface Http {
    suspend fun get(path: String): JSONObject
    suspend fun post(path: String, body: JSONObject = JSONObject()): JSONObject
    suspend fun put(path: String, body: JSONObject): JSONObject
    suspend fun delete(path: String): JSONObject
}

/** Small secrets kept on this device only (Vault in the app). */
interface Secrets {
    fun get(name: String): ByteArray?
    fun put(name: String, value: ByteArray?)
}

/** The person's BCC key after unlocking: master key and own key pair. */
class Identity(val mk: ByteArray, val priv: PrivateKey, val pubRaw: ByteArray)

data class PairRequest(val code: String, val deviceId: String, val name: String, val pub: String)
data class FamilyDevice(val name: String, val pub: String)
data class Device(val id: String, val name: String, val pairedAt: Long, val lastSeen: Long?, val me: Boolean)

/**
 * The "BCC-Schlüssel" of one person on this device, without any password:
 * the first device creates it, further devices get the master key by pairing (QR + "Freigeben" on a paired device)
 * or with the recovery code. Space keys (own files, family folder) are wrapped for the person's key on the server.
 */
class KeyManager(private val http: Http, private val secrets: Secrets, private val deviceId: String,
                 private val deviceName: String, val me: String,
                 /** The master key from another BCC app on this phone (same person), if one has it (KeyShare). */
                 private val sibling: suspend () -> ByteArray? = { null },
                 /** Gallery: also shared albums (album:* spaces, list with v=2). The BCC app leaves it off. */
                 private val albums: Boolean = false) {
    enum class Status { READY, LOCKED }

    var identity: Identity? = null; private set
    val spaces: MutableMap<String, SpaceKey> = java.util.concurrent.ConcurrentHashMap()
    /** Shared albums I am in (server list): owner and members. */
    @Volatile var albumSpaces: Map<String, AlbumSpace> = emptyMap(); private set
    /** When the request behind [albumSpaces] started (System.nanoTime); 0 = not loaded yet (the store drops no album). */
    @Volatile var albumsAt = 0L; private set
    /** Set when this device created the key just now -> offer the recovery code once. */
    var createdNow = false; private set
    var hasRecovery = false; private set
    var familyDevices: List<FamilyDevice> = emptyList(); private set
    /** Persons whose public key changed since last time (not granted automatically). */
    var changedKeys: List<String> = emptyList(); private set
    private var keys: JSONObject? = null

    private companion object {
        /** The server's last answers (keys/me, space list): the offline start uses them. */
        const val KEYS_SEEN = "keys_seen"
        const val SPACES_SEEN = "spaces_seen"
    }

    private fun device(pub: String? = null) = JSONObject().put("id", deviceId).put("name", deviceName).apply { if (pub != null) put("pub", pub) }

    /** Loads or creates the key; READY = usable on this device, LOCKED = needs pairing or the recovery code. */
    suspend fun load(): Status {
        val meJson = http.get("/api/keys/me")
        keys = meJson.optJSONObject("keys")
        keys?.let { secrets.put(KEYS_SEEN, it.toString().toByteArray()) }
        if (keys == null) {
            val mk = E2e.newKey()
            val kp = E2e.newKeyPair()
            val pub = E2e.b64(E2e.rawPublic(kp.public))
            val priv = E2e.seal(mk, kp.private.encoded, "priv")
            try {
                http.put("/api/keys", JSONObject().put("pub", pub).put("priv", priv).put("device", device()))
            } catch (e: ApiException) {
                if (e.code == 409) return load()     // another device was quicker
                throw e
            }
            secrets.put("mk", mk)
            identity = Identity(mk, kp.private, E2e.rawPublic(kp.public))
            keys = JSONObject().put("pub", pub).put("priv", priv).put("mk_rc", JSONObject.NULL)
            secrets.put(KEYS_SEEN, keys.toString().toByteArray())
            createdNow = true
            syncSpaces()
            return Status.READY
        }
        val k = keys!!
        hasRecovery = !k.isNull("mk_rc")
        // not unlocked in this app yet: another BCC app on this phone may already have it (no pairing needed then)
        val mk = secrets.get("mk") ?: sibling()?.also { secrets.put("mk", it) }
        if (mk != null && unlock(mk)) {
            val devs = meJson.optJSONArray("devices") ?: JSONArray()
            if ((0 until devs.length()).none { devs.getJSONObject(it).getString("id") == deviceId })
                http.put("/api/keys", JSONObject().put("pub", k.getString("pub")).put("priv", k.getString("priv")).put("device", device()))
            syncSpaces()
            return Status.READY
        }
        if (mk != null) secrets.put("mk", null)       // the key was replaced -> pair again
        return Status.LOCKED
    }

    /**
     * No network: the key and the space keys from the last online start (the server's answers, kept in [secrets];
     * the space keys inside only open with my own key). null = never online here yet, or the key does not fit.
     */
    fun loadOffline(): Status? {
        val k = secrets.get(KEYS_SEEN)?.let { JSONObject(String(it)) } ?: return null
        val list = secrets.get(SPACES_SEEN)?.let { JSONObject(String(it)) } ?: return null
        val mk = secrets.get("mk") ?: return null
        keys = k
        hasRecovery = !k.isNull("mk_rc")
        if (!unlock(mk)) return null
        applySpaces(list, t0 = 0)
        return Status.READY
    }

    private fun unlock(mk: ByteArray): Boolean {
        val k = keys ?: return false
        return try {
            identity = Identity(mk, E2e.privateFromPkcs8(E2e.open(mk, k.getString("priv"), "priv")), E2e.unb64(k.getString("pub")))
            true
        } catch (e: Exception) { false }
    }

    private suspend fun ready(mk: ByteArray) {
        if (!unlock(mk)) throw ApiException(0, "Der Schlüssel passt nicht.")
        secrets.put("mk", mk)
        syncSpaces()
    }

    // ---------------------------------------------------------------- this device is new
    /** Returns the short code (also shown as QR "bccpair:<code>"). */
    suspend fun startPairing(): String {
        val kp = E2e.newKeyPair()
        secrets.put("pair_d", E2e.scalar(kp.private))
        val code = http.post("/api/keys/pair", JSONObject().put("device", device(E2e.b64(E2e.rawPublic(kp.public))))).getString("code")
        secrets.put("pair_code", code.toByteArray())
        return code
    }

    /**
     * Waits until another device has approved this one. A gap in the Wi-Fi does not end it, and a code that ran out
     * (after 10 minutes) is replaced by a new one. [note] = what holds it up just now, null = nothing.
     */
    suspend fun pair(show: (String) -> Unit, note: (Exception?) -> Unit, pause: Long = 3000) {
        while (true) {
            val code = try { startPairing() } catch (e: IOException) {
                if (!passes(e)) throw e
                note(e); delay(pause)
                continue
            }
            show(code); note(null)
            while (true) {
                delay(pause)
                try { if (pollPairing(code)) return; note(null) }
                catch (e: IOException) {
                    if (e is ApiException && e.code == 404) break
                    if (!passes(e)) throw e
                    note(e)
                }
            }
        }
    }

    /** No network, or a server that is busy or just starting again. */
    private fun passes(e: IOException) = e !is ApiException || e.code == 429 || e.code >= 500

    /** true when another device approved; then the key is ready here. */
    suspend fun pollPairing(code: String): Boolean {
        // the key came with the last answer, only the network was gone before the list of areas: the server gives the key out once
        if (identity != null && secrets.get("pair_d") == null) { syncSpaces(); return true }
        val r = http.get("/api/keys/pair/$code/result")
        if (r.optBoolean("waiting")) return false
        val d = secrets.get("pair_d") ?: throw ApiException(0, "Kopplung abgebrochen – bitte neu starten.")
        val mk = E2e.eciesUnwrap(E2e.privateFromScalar(d), r.getString("wrap"), E2e.INFO_PAIR, "pair:$code")
        secrets.put("pair_d", null); secrets.put("pair_code", null)
        ready(mk)
        return true
    }

    suspend fun unlockWithCode(input: String) {
        // fresh from the server: the code may be newer than this app's start (e.g. made on the website just now)
        http.get("/api/keys/me").optJSONObject("keys")?.let { keys = it; hasRecovery = !it.isNull("mk_rc") }
        val k = keys ?: throw ApiException(0, "Kein Schlüssel.")
        val code = E2e.normalizeCode(input)
        if (!E2e.validCode(code) || k.isNull("mk_rc")) throw ApiException(0, "Code ungültig.")
        val rc = JSONObject(k.getString("kdf")).getJSONObject("rc")
        val mk = try { E2e.open(E2e.pbkdf2(code, E2e.unb64(rc.getString("salt")), rc.getInt("rounds")), k.getString("mk_rc"), "mk") }
            catch (e: Exception) { throw ApiException(0, "Code falsch.") }
        ready(mk)
    }

    // ---------------------------------------------------------------- this device approves another one
    suspend fun pairInfo(code: String): PairRequest {
        val c = code.trim().uppercase().removePrefix("BCCPAIR:")
        val d = http.get("/api/keys/pair/$c").getJSONObject("device")
        return PairRequest(c, d.getString("id"), d.getString("name"), d.getString("pub"))
    }

    suspend fun approve(req: PairRequest) {
        val id = identity ?: throw ApiException(0, "Schlüssel gesperrt.")
        val wrap = E2e.eciesWrap(E2e.publicFromRaw(E2e.unb64(req.pub)), id.mk, E2e.INFO_PAIR, "pair:${req.code}")
        http.post("/api/keys/pair/${req.code}/approve", JSONObject().put("wrap", wrap))
    }

    // ---------------------------------------------------------------- recovery code, devices
    /** New recovery code (the old one stops working). Returned once for showing; never stored on the device. */
    suspend fun newRecoveryCode(): String {
        val id = identity ?: throw ApiException(0, "Schlüssel gesperrt.")
        val code = E2e.newRecoveryCode()
        val salt = E2e.random(16)
        val kdf = keys?.optString("kdf")?.takeIf { it.isNotBlank() && it != "null" }?.let { JSONObject(it) } ?: JSONObject().put("v", 1)
        kdf.put("rc", JSONObject().put("salt", E2e.b64(salt)).put("rounds", E2e.RC_ROUNDS))   // a calendar password part ("pw") stays
        val mkRc = E2e.seal(E2e.pbkdf2(code, salt, E2e.RC_ROUNDS), id.mk, "mk")
        http.post("/api/keys/rc", JSONObject().put("mk_rc", mkRc).put("kdf", kdf.toString()))
        keys?.put("mk_rc", mkRc)?.put("kdf", kdf.toString())
        hasRecovery = true
        return code
    }

    suspend fun devices(): List<Device> {
        val a = http.get("/api/keys/devices").getJSONArray("devices")
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            Device(it.getString("id"), it.getString("name"), it.optLong("paired_at"), if (it.isNull("last_seen")) null else it.getLong("last_seen"), it.getString("id") == deviceId)
        }
    }

    suspend fun removeDevice(id: String) { http.delete("/api/keys/devices/$id") }

    // ---------------------------------------------------------------- spaces
    /** Unwraps my space keys, creates missing ones (own folder, family folder) and gives the family key to persons without it. */
    suspend fun syncSpaces() {
        val id = identity ?: return
        val list = if (albums) "/api/store/spaces?v=2" else "/api/store/spaces"
        val t0 = System.nanoTime()
        val r = http.get(list)
        val creatable = r.optJSONArray("creatable") ?: JSONArray()
        var created = false
        for (i in 0 until creatable.length()) {
            val sid = creatable.getString(i)
            val (sk, pub) = SpaceKey.create(sid)
            try {
                http.post("/api/store/spaces", JSONObject().put("id", sid).put("pub", pub).put("wrap", sk.wrapFor(E2e.publicFromRaw(id.pubRaw))))
                created = true
            } catch (e: ApiException) { if (e.code != 409) throw e }   // someone else was quicker -> loaded below
        }
        val all = if (created || creatable.length() > 0) http.get(list) else r
        secrets.put(SPACES_SEEN, all.toString().toByteArray())
        val family = applySpaces(all, t0) ?: return
        for ((name, pub) in family.grant)
            try { http.post("/api/store/spaces/family/grant", JSONObject().put("member", name).put("wrap", family.key.wrapFor(E2e.publicFromRaw(E2e.unb64(pub))))) }
            catch (e: ApiException) { }
    }

    private class FamilyGrant(val key: SpaceKey, val grant: List<Pair<String, String>>)

    /**
     * Takes my space keys from a server list. Returns the family key and the trusted persons without it (only
     * online they get it, see [syncSpaces]). `t0` 0 = an old list (offline): the store then drops no shared album.
     */
    private fun applySpaces(all: JSONObject, t0: Long): FamilyGrant? {
        val id = identity ?: return null
        var family: FamilyGrant? = null
        val next = HashMap<String, SpaceKey>()
        val alb = HashMap<String, AlbumSpace>()
        val a = all.getJSONArray("spaces")
        var fam = emptyList<FamilyDevice>()
        val changed = mutableListOf<String>()
        for (i in 0 until a.length()) {
            val s = a.getJSONObject(i)
            val sk = try { SpaceKey.unwrap(s.getString("id"), s.getString("wrap"), id.priv) } catch (e: Exception) { continue }
            if (!E2e.publicFromScalar(sk.d).contentEquals(E2e.unb64(s.getString("pub")))) continue   // does not belong to this space
            next[sk.id] = sk
            if (sk.id.startsWith("album:")) {
                val ms = s.optJSONArray("members") ?: JSONArray()
                alb[sk.id] = AlbumSpace(s.optString("owner"), (0 until ms.length()).map { ms.getString(it) })
            }
            if (sk.id == "family") {
                val missing = s.optJSONArray("missing") ?: JSONArray()
                val grant = mutableListOf<Pair<String, String>>()
                for (j in 0 until missing.length()) {
                    val p = missing.getJSONObject(j)
                    val name = p.getString("name"); val pub = p.optString("pub")
                    if (pub.isBlank() || pub == "null") continue
                    if (!trusted(name, pub)) { changed += name; continue }
                    grant += name to pub
                }
                family = FamilyGrant(sk, grant)
                val pd = s.optJSONArray("pending_devices") ?: JSONArray()
                fam = (0 until pd.length()).map { pd.getJSONObject(it) }.map { FamilyDevice(it.getString("name"), it.getString("pub")) }
            }
        }
        // swap without a moment where a key is missing (the store drops shared albums whose key is gone)
        spaces.putAll(next); spaces.keys.retainAll(next.keys)
        albumSpaces = alb
        albumsAt = t0
        familyDevices = fam
        changedKeys = changed
        return family
    }

    /** Remembers each person's public key the first time; a later different key is not trusted automatically. */
    fun trusted(name: String, pub: String): Boolean {
        val known = secrets.get("known_pubs")?.let { JSONObject(String(it)) } ?: JSONObject()
        val old = known.optString(name)
        if (old.isNotEmpty()) return old == pub
        known.put(name, pub)
        secrets.put("known_pubs", known.toString().toByteArray())
        return true
    }

    suspend fun approveFamilyDevice(d: FamilyDevice) {
        val sk = spaces["family"] ?: throw ApiException(0, "Kein Zugang zum Familienordner.")
        http.post("/api/store/spaces/family/grant", JSONObject().put("member", "dev:${d.name}").put("wrap", sk.wrapFor(E2e.publicFromRaw(E2e.unb64(d.pub)))))
        familyDevices = familyDevices - d
    }

    fun own(): SpaceKey? = spaces["own:$me"]
}

/** A shared album I am in: who made it and who is in it. */
data class AlbumSpace(val owner: String, val members: List<String>)
