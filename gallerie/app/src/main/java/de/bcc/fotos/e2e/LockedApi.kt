package de.bcc.fotos.e2e

import org.json.JSONArray
import org.json.JSONObject
import java.security.PrivateKey
import java.security.PublicKey
import javax.crypto.KeyAgreement

/** A device of the locked folder as the server knows it (`wrap` = null: waits for the approval). */
data class LockedDeviceInfo(val id: String, val name: String, val pub: String, val wrap: String?, val createdAt: Long)

/**
 * GET /api/store/locked: does the folder exist, its public key, the devices and the emergency copy.
 * [rcKdf] set = the emergency copy still belongs to an older code (this is how its key is made);
 * [empty] = there is nothing in it, then the folder may be set up again.
 */
class LockedInfo(val exists: Boolean, val pub: String?, val devices: List<LockedDeviceInfo>, val rcWrap: String?,
                 val rcKdf: String? = null, val empty: Boolean = false)

/** A new device key pair of this phone (the private part already lies sealed on the phone, see [LockedDevice]). */
class NewLockedDevice(val id: String, val pubRaw: ByteArray)

/**
 * May the device [id] be removed? Not if it is the last approved one and there is no emergency copy
 * (rc_wrap): then nobody could get at the space key any more, the locked photos would be lost for ever.
 * (The server forbids this too: 409.)
 */
fun lockedRemoveBlocked(devices: List<LockedDeviceInfo>, id: String, hasRecovery: Boolean): Boolean {
    if (hasRecovery) return false
    val target = devices.firstOrNull { it.id == id } ?: return false
    return target.wrap != null && devices.none { it.id != id && it.wrap != null }
}

/**
 * The locked folder `locked:<person>` on the server (/api/store/locked, /api/store/prefs) and its formats.
 * Kotlin port of web/apps/nas/src/e2e/locked.ts and lockedKeys.ts (vectors: store.json, section "locked").
 *  - The space key is never wrapped with the person's key, only per device (ECIES, info bcc-locked-wrap-v1,
 *    AAD locked:<person>:<device id>) and as an emergency copy with the recovery code (AAD locked-rc:<person>).
 *  - Settings (e.g. "backup-skip") lie on the server sealed with the name key of one's own space.
 * Pure JVM code; the device itself (keystore, fingerprint) is in [LockedDevice].
 * If a step fails, no space key is left behind (the bytes are overwritten).
 */
class LockedApi(private val http: Http, val me: String) {
    enum class State { NONE, READY, PENDING, UNREGISTERED }

    val space get() = "locked:$me"

    suspend fun info(): LockedInfo {
        val r = http.get("/api/store/locked")
        val a = r.optJSONArray("devices") ?: JSONArray()
        val devs = (0 until a.length()).map { a.getJSONObject(it) }.map {
            LockedDeviceInfo(it.getString("id"), it.optString("name"), it.getString("pub"), str(it, "wrap"), it.optLong("created_at"))
        }
        return LockedInfo(r.optBoolean("exists"), str(r, "pub"), devs, str(r, "rc_wrap"), str(r, "rc_kdf"), r.optBoolean("empty"))
    }

    /** Where this phone stands; [local] = (device id, public key b64) of the device data here. */
    fun state(info: LockedInfo, local: Pair<String, String>?): State {
        if (!info.exists) return State.NONE
        val d = local?.let { (id, pub) -> info.devices.firstOrNull { it.id == id && it.pub == pub } } ?: return State.UNREGISTERED
        return if (d.wrap != null) State.READY else State.PENDING
    }

    /**
     * First device: creates the folder and returns its key. 409 = exists already (another device was faster).
     * [anew] = in place of the old one that no device can open any more: the server only allows this as long as nothing is in it.
     */
    suspend fun setup(dev: NewLockedDevice, name: String, anew: Boolean = false): SpaceKey {
        val room = E2e.newKeyPair()
        val d = E2e.scalar(room.private)
        try {
            val wrap = wrapForDevice(me, dev.id, dev.pubRaw, d)
            http.post("/api/store/locked", JSONObject().put("pub", E2e.b64(E2e.rawPublic(room.public)))
                .put("device", device(dev, name).put("wrap", wrap)).apply { if (anew) put("replace", true) })
        } catch (e: E2eException) {
            d.fill(0)
            if (e.code == 409 && !anew) throw E2eException(409, "Den gesperrten Ordner gibt es schon – bitte neu öffnen.")
            throw e
        } catch (e: Exception) { d.fill(0); throw e }
        return SpaceKey(space, d)
    }

    /** Further device: signs up and waits until an approved device approves it. */
    suspend fun register(dev: NewLockedDevice, name: String) = registerSlot(dev, name)

    /**
     * POST /locked/devices. The server never changes the key of an approved device (409). If this phone still has an
     * old key there that can no longer be used (e.g. after the screen lock was changed), this slot is removed
     * first – that is not possible if it is the last approved device without an emergency copy.
     */
    private suspend fun registerSlot(dev: NewLockedDevice, name: String) {
        try {
            http.post("/api/store/locked/devices", device(dev, name))
        } catch (e: E2eException) {
            if (e.code != 409) throw e
            try { remove(dev.id) } catch (x: E2eException) { throw E2eException(409, STALE) }
            http.post("/api/store/locked/devices", device(dev, name))
        }
    }

    /** Unwraps the space key with the private device key (after the fingerprint) and checks it against the server. */
    fun open(info: LockedInfo, deviceId: String, devicePriv: PrivateKey): SpaceKey {
        val dev = info.devices.firstOrNull { it.id == deviceId } ?: throw E2eException(0, "Dieses Handy ist für den gesperrten Ordner nicht angemeldet.")
        val wrap = dev.wrap ?: throw E2eException(0, "Dieses Handy wartet noch auf die Freigabe.")
        val d = try { unwrapForDevice(me, deviceId, devicePriv, wrap) }
            catch (e: Exception) { throw E2eException(0, "Der Schlüssel dieses Handys passt nicht – bitte neu anmelden.") }
        check(d, info.pub)
        return SpaceKey(space, d)
    }

    /**
     * Gives the space key to a waiting device (needs the folder open here). [pub] = the key whose
     * check characters the person has compared; if the server has another one by now, nothing is approved.
     */
    suspend fun approve(key: SpaceKey, id: String, pub: String) {
        val dev = info().devices.firstOrNull { it.id == id } ?: throw E2eException(404, "Dieses Gerät gibt es nicht mehr.")
        if (dev.pub != pub) throw E2eException(409, "Der Schlüssel dieses Geräts hat sich geändert – bitte das Prüfzeichen neu vergleichen.")
        http.post("/api/store/locked/devices/$id/grant", JSONObject().put("wrap", wrapForDevice(me, id, E2e.unb64(dev.pub), key.d)))
    }

    suspend fun remove(id: String) { http.delete("/api/store/locked/devices/$id") }

    /**
     * pbkdf2(code, kdf.rc.salt, kdf.rc.rounds), checked against mk_rc (a wrong code fails here, not later).
     * The code is not stored anywhere.
     */
    suspend fun recoveryKey(input: String): ByteArray {
        val code = E2e.normalizeCode(input)
        val k = http.get("/api/keys/me").optJSONObject("keys")
        if (k == null || !E2e.validCode(code) || k.isNull("mk_rc") || k.isNull("kdf")) throw E2eException(0, "Code ungültig.")
        val rcKey = codeKey(code, k.getString("kdf"))
        try { E2e.open(rcKey, k.getString("mk_rc"), "mk").fill(0) }
        catch (e: Exception) { rcKey.fill(0); throw E2eException(0, "Code falsch.") }
        return rcKey
    }

    /** The key of an older code. Nothing here can check it any more – whether it fits is shown by the emergency copy itself. */
    private fun olderCodeKey(input: String, kdf: String): ByteArray {
        val code = E2e.normalizeCode(input)
        if (!E2e.validCode(code)) throw E2eException(0, "Code ungültig.")
        return codeKey(code, kdf)
    }

    private fun codeKey(code: String, kdf: String): ByteArray {
        val rc = JSONObject(kdf).getJSONObject("rc")
        return E2e.pbkdf2(code, E2e.unb64(rc.getString("salt")), rc.getInt("rounds"))
    }

    /** Emergency copy with the recovery code (entered once, never stored). */
    suspend fun saveRecovery(key: SpaceKey, code: String) {
        val rcKey = recoveryKey(code)
        try { http.put("/api/store/locked/recovery", JSONObject().put("wrap", wrapRecovery(me, rcKey, key.d))) }
        finally { rcKey.fill(0) }
    }

    /**
     * Opens with the recovery code, signs this phone up and approves it right away. The key only stays
     * if both have worked; every error forgets it.
     */
    suspend fun unlockWithRecovery(info: LockedInfo, code: String, dev: suspend () -> NewLockedDevice, name: String): SpaceKey {
        val rcWrap = info.rcWrap ?: throw E2eException(0, "Es gibt keine Notfallkopie des gesperrten Ordners.")
        val rcKey = info.rcKdf?.let { olderCodeKey(code, it) } ?: recoveryKey(code)
        val d = try { unwrapRecovery(me, rcKey, rcWrap) }
            catch (e: Exception) { throw E2eException(0, if (info.rcKdf != null) OLDER_CODE else OTHER_CODE) }
            finally { rcKey.fill(0) }
        check(d, info.pub)
        var registered: String? = null
        try {
            val nd = dev()
            registerSlot(nd, name)
            registered = nd.id
            http.post("/api/store/locked/devices/${nd.id}/grant", JSONObject().put("wrap", wrapForDevice(me, nd.id, nd.pubRaw, d)))
        } catch (e: Exception) {
            d.fill(0)
            // no orphaned waiting slot: the one signed up just now is removed again (as well as possible)
            registered?.let { id -> try { remove(id) } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x } }
            throw e
        }
        return SpaceKey(space, d)
    }

    // ---------------------------------------------------------------- settings (sealed with one's own space)
    suspend fun prefGet(own: SpaceKey, key: String): String? = StorePrefs.read(http, own, key).first

    /**
     * Read, change, write with a version check ([StorePrefs.update]): if another device writes in between, it is read
     * again and [change] is applied to the new value (at most 3 times). [change] returns null = nothing to write.
     */
    suspend fun prefUpdate(own: SpaceKey, key: String, change: (String?) -> String?): String? = StorePrefs.update(http, own, key, change)

    /** SHA-256 (hex, lower case) of the photos in the locked folder: the backup does not upload them again. */
    suspend fun backupSkip(own: SpaceKey): Set<String> = StorePrefs.backupSkip(http, own)

    /** Adds [add] and takes [remove] out (merged with what another device has written meanwhile). */
    suspend fun updateBackupSkip(own: SpaceKey, add: Collection<String> = emptyList(), remove: Collection<String> = emptyList()) {
        val plus = add.map { it.lowercase() }
        val minus = remove.mapTo(HashSet()) { it.lowercase() }
        prefUpdate(own, BACKUP_SKIP) { cur ->
            val have = StorePrefs.parseShas(cur)
            val next = LinkedHashSet(have).apply { addAll(plus); removeAll(minus) }
            if (next == have) null else JSONArray(next.toList()).toString()
        }
    }

    /** Sets the whole list (only for tests and repairs; with a version check). */
    suspend fun putBackupSkip(own: SpaceKey, shas: Collection<String>) {
        prefUpdate(own, BACKUP_SKIP) { JSONArray(shas.map { it.lowercase() }).toString() }
    }

    private fun device(dev: NewLockedDevice, name: String) =
        JSONObject().put("id", dev.id).put("name", name.trim().take(60).ifEmpty { "Handy" }).put("pub", E2e.b64(dev.pubRaw))

    private fun check(d: ByteArray, pub: String?) {
        if (pub == null || E2e.b64(E2e.publicFromScalar(d)) != pub) {
            d.fill(0)
            throw E2eException(0, "Der Schlüssel passt nicht zum gesperrten Ordner.")
        }
    }

    companion object {
        const val INFO_LOCKED = "bcc-locked-wrap-v1"
        const val BACKUP_SKIP = StorePrefs.BACKUP_SKIP
        const val STALE = "Dieses Handy ist beim Server noch mit einem alten Schlüssel freigegeben. Entferne es auf einem " +
            "freigeschalteten Gerät unter „Geräte“ und melde es dann neu an."
        const val OLDER_CODE = "Dieser Code passt nicht. Der Ordner geht noch mit dem Code auf, der vor deinem neuen galt."
        const val OTHER_CODE = "Der Code stimmt, aber die Notfallkopie des Ordners stammt noch von einem älteren Code."
        const val NO_SHA = "Mindestens ein Foto hat keine Prüfsumme und lässt sich deshalb nicht sperren (die Handys würden " +
            "es sonst wieder hochladen)."

        /**
         * Short check characters of a device key, to compare before "Freigeben": the first 6 bytes of sha256(pub)
         * as hex, "ab12 cd34 ef56". Same as the website (locked.ts deviceFingerprint); vector store.json device_fp.
         */
        fun fingerprint(pubB64: String): String {
            val h = E2e.hex(E2e.sha256(E2e.unb64(pubB64))).take(12)
            return "${h.substring(0, 4)} ${h.substring(4, 8)} ${h.substring(8, 12)}"
        }

        /** SHA-256 (hex, lower case) of the photos that should go into the locked folder; if one is missing, nothing is moved. */
        fun lockShas(list: List<Node>): List<String> {
            if (list.any { it.sha.isNullOrBlank() }) throw E2eException(400, NO_SHA)
            return list.map { it.sha!!.lowercase() }
        }

        private fun str(o: JSONObject, k: String) = if (!o.has(k) || o.isNull(k)) null else o.getString(k).takeIf { it.isNotEmpty() }
        private fun deviceAad(person: String, deviceId: String) = "locked:$person:$deviceId"
        private fun recoveryAad(person: String) = "locked-rc:$person"
        private fun prefsAad(key: String) = "prefs:$key"

        private fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray =
            KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }

        /** ECIES like E2e.eciesWrap; [ephD]/[nonce] are only fixed for the tests with vectors. */
        fun wrapForDevice(person: String, deviceId: String, devicePub: ByteArray, d: ByteArray,
                          ephD: ByteArray? = null, nonce: ByteArray = E2e.random(12)): String {
            val (ephPriv, ephPub) = if (ephD != null) E2e.privateFromScalar(ephD) to E2e.publicFromScalar(ephD)
                else E2e.newKeyPair().let { it.private to E2e.rawPublic(it.public) }
            val kek = E2e.hkdf(ecdh(ephPriv, E2e.publicFromRaw(devicePub)), INFO_LOCKED)
            return E2e.b64(ephPub + E2e.sealRaw(kek, d, deviceAad(person, deviceId), nonce))
        }

        fun unwrapForDevice(person: String, deviceId: String, devicePriv: PrivateKey, wrap: String): ByteArray =
            E2e.eciesUnwrap(devicePriv, wrap, INFO_LOCKED, deviceAad(person, deviceId))

        fun wrapRecovery(person: String, rcKey: ByteArray, d: ByteArray, nonce: ByteArray = E2e.random(12)): String =
            E2e.b64(E2e.sealRaw(rcKey, d, recoveryAad(person), nonce))

        fun unwrapRecovery(person: String, rcKey: ByteArray, wrap: String): ByteArray = E2e.open(rcKey, wrap, recoveryAad(person))

        /** [json] = the value as JSON text (as the website writes it with JSON.stringify). */
        fun sealPrefs(own: SpaceKey, key: String, json: String, nonce: ByteArray = E2e.random(12)): String =
            StorePrefs.seal(own, key, json, nonce)

        fun openPrefs(own: SpaceKey, key: String, blob: String): String = StorePrefs.open(own, key, blob)
    }
}
