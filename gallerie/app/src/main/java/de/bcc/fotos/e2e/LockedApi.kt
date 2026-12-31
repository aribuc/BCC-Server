package de.bcc.fotos.e2e

import org.json.JSONArray
import org.json.JSONObject
import java.security.PrivateKey
import java.security.PublicKey
import javax.crypto.KeyAgreement

/** Ein Gerät des gesperrten Ordners, wie der Server es kennt (`wrap` = null: wartet auf Freigabe). */
data class LockedDeviceInfo(val id: String, val name: String, val pub: String, val wrap: String?, val createdAt: Long)

/**
 * GET /api/store/locked: gibt es den Ordner, sein öffentlicher Schlüssel, die Geräte und die Notfallkopie.
 * [rcKdf] gesetzt = die Notfallkopie gehört noch zu einem älteren Code (so wird dessen Schlüssel gebildet);
 * [empty] = es liegt nichts darin, dann darf der Ordner neu eingerichtet werden.
 */
class LockedInfo(val exists: Boolean, val pub: String?, val devices: List<LockedDeviceInfo>, val rcWrap: String?,
                 val rcKdf: String? = null, val empty: Boolean = false)

/** Ein neues Geräte-Schlüsselpaar dieses Handys (der private Teil ist schon versiegelt auf dem Handy, siehe [LockedDevice]). */
class NewLockedDevice(val id: String, val pubRaw: ByteArray)

/**
 * Darf das Gerät [id] entfernt werden? Nicht, wenn es das letzte freigegebene ist und es keine Notfallkopie
 * (rc_wrap) gibt: dann käme niemand mehr an den Raumschlüssel, die gesperrten Fotos wären für immer verloren.
 * (Der Server verbietet das auch: 409.)
 */
fun lockedRemoveBlocked(devices: List<LockedDeviceInfo>, id: String, hasRecovery: Boolean): Boolean {
    if (hasRecovery) return false
    val target = devices.firstOrNull { it.id == id } ?: return false
    return target.wrap != null && devices.none { it.id != id && it.wrap != null }
}

/**
 * Der gesperrte Ordner `locked:<person>` auf dem Server (/api/store/locked, /api/store/prefs) und seine Formate.
 * Kotlin-Port von web/apps/nas/src/e2e/locked.ts und lockedKeys.ts (Vektoren: store.json, Abschnitt "locked").
 *  - Der Raumschlüssel wird nie mit dem Personenschlüssel verpackt, nur je Gerät (ECIES, Info bcc-locked-wrap-v1,
 *    AAD locked:<person>:<geräte-id>) und als Notfallkopie mit dem Wiederherstellungs-Code (AAD locked-rc:<person>).
 *  - Einstellungen (z. B. "backup-skip") liegen mit dem Namensschlüssel des eigenen Raums versiegelt auf dem Server.
 * Reiner JVM-Code; das Gerät selbst (Keystore, Fingerabdruck) steckt in [LockedDevice].
 * Schlägt ein Schritt fehl, bleibt kein Raumschlüssel zurück (die Bytes werden überschrieben).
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

    /** Wo dieses Handy steht; [local] = (Geräte-id, öffentlicher Schlüssel b64) der Gerätedaten hier. */
    fun state(info: LockedInfo, local: Pair<String, String>?): State {
        if (!info.exists) return State.NONE
        val d = local?.let { (id, pub) -> info.devices.firstOrNull { it.id == id && it.pub == pub } } ?: return State.UNREGISTERED
        return if (d.wrap != null) State.READY else State.PENDING
    }

    /**
     * Erstes Gerät: legt den Ordner an und gibt seinen Schlüssel zurück. 409 = gibt es schon (anderes Gerät war schneller).
     * [anew] = an Stelle des alten, den kein Gerät mehr öffnen kann: Der Server erlaubt das nur, solange nichts darin liegt.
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

    /** Weiteres Gerät: meldet sich an und wartet, bis ein freigeschaltetes Gerät es freigibt. */
    suspend fun register(dev: NewLockedDevice, name: String) = registerSlot(dev, name)

    /**
     * POST /locked/devices. Der Server ändert den Schlüssel eines freigegebenen Geräts nie (409). Hat dieses Handy dort
     * noch einen alten, nicht mehr nutzbaren Schlüssel (z. B. nach geänderter Displaysperre), wird dieser Platz zuerst
     * entfernt – das geht nicht, wenn es das letzte freigegebene Gerät ohne Notfallkopie ist.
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

    /** Entpackt den Raumschlüssel mit dem privaten Geräteschlüssel (nach Fingerabdruck) und prüft ihn gegen den Server. */
    fun open(info: LockedInfo, deviceId: String, devicePriv: PrivateKey): SpaceKey {
        val dev = info.devices.firstOrNull { it.id == deviceId } ?: throw E2eException(0, "Dieses Handy ist für den gesperrten Ordner nicht angemeldet.")
        val wrap = dev.wrap ?: throw E2eException(0, "Dieses Handy wartet noch auf die Freigabe.")
        val d = try { unwrapForDevice(me, deviceId, devicePriv, wrap) }
            catch (e: Exception) { throw E2eException(0, "Der Schlüssel dieses Handys passt nicht – bitte neu anmelden.") }
        check(d, info.pub)
        return SpaceKey(space, d)
    }

    /**
     * Gibt einem wartenden Gerät den Raumschlüssel (braucht den offenen Ordner hier). [pub] = der Schlüssel, dessen
     * Prüfzeichen die Person verglichen hat; hat der Server inzwischen einen anderen, wird nichts freigegeben.
     */
    suspend fun approve(key: SpaceKey, id: String, pub: String) {
        val dev = info().devices.firstOrNull { it.id == id } ?: throw E2eException(404, "Dieses Gerät gibt es nicht mehr.")
        if (dev.pub != pub) throw E2eException(409, "Der Schlüssel dieses Geräts hat sich geändert – bitte das Prüfzeichen neu vergleichen.")
        http.post("/api/store/locked/devices/$id/grant", JSONObject().put("wrap", wrapForDevice(me, id, E2e.unb64(dev.pub), key.d)))
    }

    suspend fun remove(id: String) { http.delete("/api/store/locked/devices/$id") }

    /**
     * pbkdf2(Code, kdf.rc.salt, kdf.rc.rounds), gegen mk_rc geprüft (ein falscher Code scheitert hier, nicht später).
     * Der Code wird nirgends gespeichert.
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

    /** Der Schlüssel eines älteren Codes. Prüfen kann ihn hier nichts mehr – ob er passt, zeigt die Notfallkopie selbst. */
    private fun olderCodeKey(input: String, kdf: String): ByteArray {
        val code = E2e.normalizeCode(input)
        if (!E2e.validCode(code)) throw E2eException(0, "Code ungültig.")
        return codeKey(code, kdf)
    }

    private fun codeKey(code: String, kdf: String): ByteArray {
        val rc = JSONObject(kdf).getJSONObject("rc")
        return E2e.pbkdf2(code, E2e.unb64(rc.getString("salt")), rc.getInt("rounds"))
    }

    /** Notfallkopie mit dem Wiederherstellungs-Code (einmal eingegeben, nie gespeichert). */
    suspend fun saveRecovery(key: SpaceKey, code: String) {
        val rcKey = recoveryKey(code)
        try { http.put("/api/store/locked/recovery", JSONObject().put("wrap", wrapRecovery(me, rcKey, key.d))) }
        finally { rcKey.fill(0) }
    }

    /**
     * Öffnet mit dem Wiederherstellungs-Code, meldet dieses Handy an und gibt es gleich frei. Der Schlüssel bleibt nur,
     * wenn beides geklappt hat; jeder Fehler vergisst ihn.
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
            // kein verwaister wartender Platz: der gerade angemeldete wird wieder entfernt (so gut es geht)
            registered?.let { id -> try { remove(id) } catch (x: Exception) { if (x is kotlinx.coroutines.CancellationException) throw x } }
            throw e
        }
        return SpaceKey(space, d)
    }

    // ---------------------------------------------------------------- Einstellungen (mit dem eigenen Raum versiegelt)
    suspend fun prefGet(own: SpaceKey, key: String): String? = StorePrefs.read(http, own, key).first

    /**
     * Lesen, ändern, mit Versionsprüfung schreiben ([StorePrefs.update]): schreibt ein anderes Gerät dazwischen, wird neu
     * gelesen und [change] auf den neuen Wert angewandt (höchstens 3 Mal). [change] gibt null zurück = nichts zu schreiben.
     */
    suspend fun prefUpdate(own: SpaceKey, key: String, change: (String?) -> String?): String? = StorePrefs.update(http, own, key, change)

    /** SHA-256 (hex, klein) der Fotos im gesperrten Ordner: die Sicherung lädt sie nicht wieder hoch. */
    suspend fun backupSkip(own: SpaceKey): Set<String> = StorePrefs.backupSkip(http, own)

    /** Ergänzt [add] und nimmt [remove] heraus (zusammengeführt mit dem, was ein anderes Gerät inzwischen schrieb). */
    suspend fun updateBackupSkip(own: SpaceKey, add: Collection<String> = emptyList(), remove: Collection<String> = emptyList()) {
        val plus = add.map { it.lowercase() }
        val minus = remove.mapTo(HashSet()) { it.lowercase() }
        prefUpdate(own, BACKUP_SKIP) { cur ->
            val have = StorePrefs.parseShas(cur)
            val next = LinkedHashSet(have).apply { addAll(plus); removeAll(minus) }
            if (next == have) null else JSONArray(next.toList()).toString()
        }
    }

    /** Setzt die ganze Liste (nur für Tests und Reparaturen; mit Versionsprüfung). */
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
         * Kurzes Prüfzeichen eines Geräteschlüssels, vor „Freigeben“ zu vergleichen: die ersten 6 Bytes von sha256(pub)
         * als Hex, „ab12 cd34 ef56“. Gleich wie die Website (locked.ts deviceFingerprint); Vektor store.json device_fp.
         */
        fun fingerprint(pubB64: String): String {
            val h = E2e.hex(E2e.sha256(E2e.unb64(pubB64))).take(12)
            return "${h.substring(0, 4)} ${h.substring(4, 8)} ${h.substring(8, 12)}"
        }

        /** SHA-256 (hex, klein) der Fotos, die in den gesperrten Ordner sollen; fehlt eine, wird nichts verschoben. */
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

        /** ECIES wie E2e.eciesWrap; [ephD]/[nonce] nur für die Vektoren-Tests fest. */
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

        /** [json] = der Wert als JSON-Text (so wie ihn die Website mit JSON.stringify schreibt). */
        fun sealPrefs(own: SpaceKey, key: String, json: String, nonce: ByteArray = E2e.random(12)): String =
            StorePrefs.seal(own, key, json, nonce)

        fun openPrefs(own: SpaceKey, key: String, blob: String): String = StorePrefs.open(own, key, blob)
    }
}
