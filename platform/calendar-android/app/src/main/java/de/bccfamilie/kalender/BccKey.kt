package de.bccfamilie.kalender

import org.json.JSONArray
import org.json.JSONObject

/** JSON calls to the BCC server (Api.keyApi in the app, a fake in tests). Errors: ApiError with the HTTP code. */
interface KeyApi {
    suspend fun get(path: String): JSONObject
    suspend fun post(path: String, body: JSONObject = JSONObject()): JSONObject
    suspend fun put(path: String, body: JSONObject): JSONObject
}

/**
 * The person's "BCC-Schlüssel" in the calendar: one key for all BCC apps, no own calendar password.
 * - no key yet: the calendar creates it (like the BCC app does on its first device),
 * - the key is on this phone in another BCC app (same person): taken from there ([sibling], KeyShare),
 * - otherwise: pairing with an 8-character code (approved in the BCC app on a paired device), the recovery code,
 *   or - only for keys made by older calendar versions - the old calendar password.
 */
class BccKey(private val api: KeyApi, private val deviceId: String, private val deviceName: String,
             private val sibling: suspend () -> ByteArray? = { null }) {
    sealed interface Result {
        data class Ready(val bundle: KeyBundle, val identity: Identity, val createdNow: Boolean) : Result
        data class Locked(val bundle: KeyBundle) : Result
    }

    private fun device(pub: String? = null) = JSONObject().put("id", deviceId).put("name", deviceName).apply { if (pub != null) put("pub", pub) }

    /** [localMk] = the master key this app already holds (null after a fresh login). */
    suspend fun load(localMk: ByteArray? = null): Result {
        val b = KeyBundle.of(api.get("/api/calendar/me").optJSONObject("keys"))
        if (b == null) {
            val (nb, id) = Keys.createKey()
            try {
                api.put("/api/keys", JSONObject().put("pub", nb.pub).put("priv", nb.priv).put("device", device()))
            } catch (e: ApiError) {
                if (e.code == 409) return load(localMk)      // another device was quicker
                throw e
            }
            return Result.Ready(nb, id, createdNow = true)
        }
        val mk = localMk?.takeIf { identity(b, it) != null } ?: sibling()
        val id = mk?.let { identity(b, it) } ?: return Result.Locked(b)
        register(b)
        return Result.Ready(b, id, createdNow = false)
    }

    /** Tries the other BCC apps on this phone again (e.g. the BCC app was unlocked meanwhile). */
    suspend fun fromSibling(b: KeyBundle): Identity? {
        val id = sibling()?.let { identity(b, it) } ?: return null
        register(b)
        return id
    }

    private fun identity(b: KeyBundle, mk: ByteArray): Identity? = runCatching { Keys.identity(b, mk) }.getOrNull()

    /** Lists this phone under "Geräte" (BCC app › BCC-Schlüssel) when it is not there yet. */
    suspend fun register(b: KeyBundle) {
        try {
            val devs = api.get("/api/keys/me").optJSONArray("devices") ?: JSONArray()
            if ((0 until devs.length()).none { devs.getJSONObject(it).optString("id") == deviceId })
                api.put("/api/keys", JSONObject().put("pub", b.pub).put("priv", b.priv).put("device", device()))
        } catch (e: ApiError) { if (e.code == 0 || e.code >= 500) throw e }   // older server without the device list: fine
    }

    // ---------------------------------------------------------------- pairing (this phone is new)
    class Pairing(val code: String, internal val priv: java.security.PrivateKey)

    suspend fun startPairing(): Pairing {
        val kp = Crypto.newKeyPair()
        val code = api.post("/api/keys/pair", JSONObject().put("device", device(Crypto.b64(Crypto.rawPublic(kp.public))))).getString("code")
        return Pairing(code, kp.private)
    }

    /** The identity once another device approved, else null (still waiting). ApiError 404 = code expired. */
    suspend fun pollPairing(b: KeyBundle, p: Pairing): Identity? {
        val r = api.get("/api/keys/pair/${p.code}/result")
        if (r.optBoolean("waiting")) return null
        val mk = Crypto.unwrap(p.priv, r.getString("wrap"), "pair:${p.code}", Crypto.PAIR_INFO)
        return identity(b, mk) ?: throw ApiError(0, "Der Schlüssel passt nicht – bitte neu koppeln.")
    }

    // ---------------------------------------------------------------- recovery code
    fun unlockWithCode(b: KeyBundle, input: String): Identity {
        val code = Crypto.normalizeCode(input)
        if (!Crypto.validCode(code)) throw ApiError(0, "Der Code hat 24 Zeichen (Buchstaben und Ziffern).")
        if (b.mkRc == null) throw ApiError(0, "Für deinen BCC-Schlüssel gibt es keinen Wiederherstellungs-Code.")
        return try { Keys.unlockWithCode(b, code) } catch (e: Exception) { throw ApiError(0, "Wiederherstellungs-Code falsch.") }
    }

    /** New recovery code (the old one stops working). Returns (code, updated bundle); the code is never stored. */
    suspend fun newRecoveryCode(b: KeyBundle, id: Identity): Pair<String, KeyBundle> {
        val code = Crypto.newRecoveryCode()
        val (mkRc, kdf) = Keys.recoveryWrap(b.kdf, id.mk, code)
        api.post("/api/keys/rc", JSONObject().put("mk_rc", mkRc).put("kdf", kdf))
        register(b)
        return code to b.copy(mkRc = mkRc, kdf = kdf)
    }
}
