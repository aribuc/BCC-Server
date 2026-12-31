package de.bccfamilie.kalender

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * What stays on this phone: the login token and the master key, both sealed with a key in the Android Keystore
 * (it never leaves the phone's secure hardware). The key bundle from the server is stored as is (already encrypted).
 */
object Secure {
    private const val ALIAS = "bcc-kalender-local"
    @Volatile private var identity: Identity? = null

    fun prefs(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences("kalender", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return g.generateKey()
    }

    private fun seal(b: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return Crypto.b64(c.iv + c.doFinal(b))
    }

    private fun open(s: String): ByteArray? = runCatching {
        val raw = Crypto.unb64(s)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        c.doFinal(raw, 12, raw.size - 12)
    }.getOrNull()

    fun user(c: Context): String? = prefs(c).getString("user", null)
    fun token(c: Context): String? = prefs(c).getString("token", null)?.let { open(it) }?.let { String(it) }

    fun saveLogin(c: Context, user: String, token: String) {
        prefs(c).edit().putString("user", user).putString("token", seal(token.toByteArray())).apply()
    }

    fun bundle(c: Context): KeyBundle? = prefs(c).getString("bundle", null)?.let { runCatching { KeyBundle.of(JSONObject(it)) }.getOrNull() }

    fun saveBundle(c: Context, b: KeyBundle) {
        prefs(c).edit().putString("bundle", b.toJson().toString()).apply()
    }

    /** The master key held here, for the other BCC apps on this phone (KeyShare) and for unlocking again. */
    fun masterKey(c: Context): ByteArray? = identity(c)?.mk

    /** Random id of this phone in the calendar (listed under "Geräte" of the BCC-Schlüssel); survives logging out. */
    fun deviceId(c: Context): String {
        val p = c.applicationContext.getSharedPreferences("kalender-device", Context.MODE_PRIVATE)
        p.getString("id", null)?.let { return it }
        val id = Crypto.b64(Crypto.random(16))
        p.edit().putString("id", id).apply()
        return id
    }

    fun deviceName(): String = "${android.os.Build.MODEL} (BCC Kalender)"

    fun saveIdentity(c: Context, b: KeyBundle, id: Identity) {
        saveBundle(c, b)
        prefs(c).edit().putString("mk", seal(id.mk)).apply()
        identity = id
    }

    /** The unlocked keys of this phone, or null (not set up / logged out). */
    fun identity(c: Context): Identity? {
        identity?.let { return it }
        val b = bundle(c) ?: return null
        val mk = prefs(c).getString("mk", null)?.let { open(it) } ?: return null
        return runCatching { Keys.identity(b, mk) }.getOrNull()?.also { identity = it }
    }

    /** 401 from the server: the token is gone, the keys stay (logging in again is enough). */
    fun onLoggedOut(c: Context) {
        prefs(c).edit().remove("token").apply()
    }

    /** Log out on this phone: token, keys and the local copy go (all calendars stay on the server). */
    fun wipe(c: Context) {
        identity = null
        prefs(c).edit().clear().apply()
        c.deleteDatabase(Store.NAME)
    }
}
