package de.bcc.fotos.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Is [now] somebody other than the person who was signed in before ([before], empty = nobody yet)? */
fun otherPerson(before: String, now: String) = before.isNotEmpty() && !before.equals(now, ignoreCase = true)

/**
 * Settings. The sign-in token is stored AES-GCM encrypted with a key from the
 * Android Keystore (never leaves the device). The password is not stored anywhere.
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("bcc", Context.MODE_PRIVATE)

    /** Address of the server, empty before the first sign-in. */
    var base: String
        get() = sp.getString("base", null) ?: if (sp.contains("token")) DEFAULT_URL else ""
        set(value) = sp.edit { putString("base", value) }

    var user: String
        get() = sp.getString("user", null) ?: ""
        set(value) = sp.edit { putString("user", value) }

    /**
     * [name] has signed in. What is backed up from this phone and deleted afterwards was set by the previous person:
     * otherwise their photos would end up in another account, so both are off there at first. The same person finds everything as before.
     */
    fun signedIn(name: String) {
        if (otherPerson(user, name)) {
            backupEnabled = false
            autoDelete = false
            stayOnPhone = emptySet()
        }
        placesAdded = false
        user = name
    }

    var backupEnabled: Boolean
        get() = sp.getBoolean("backup", false)
        set(value) = sp.edit { putBoolean("backup", value) }

    /** Delete photos that are backed up from the phone automatically. */
    var autoDelete: Boolean
        get() = sp.getBoolean("auto_delete", false)
        set(value) = sp.edit { putBoolean("auto_delete", value) }

    /** "Speicher freigeben": only offer photos that are older than 30 days. */
    var freeOlder: Boolean
        get() = sp.getBoolean("free_older", true)
        set(value) = sp.edit { putBoolean("free_older", value) }

    /** Checksums of photos that were moved from the NAS to the phone on purpose → do not upload them again. */
    var noBackup: Set<String>
        get() = sp.getStringSet("no_backup", null)?.toSet() ?: emptySet()
        set(value) = sp.edit { putStringSet("no_backup", value) }

    /** Show photos from the family folder in the Gallerie (view only). */
    var showFamily: Boolean
        get() = sp.getBoolean("show_family", true)
        set(value) = sp.edit { putBoolean("show_family", value) }

    /** Show memories at the top of the timeline. */
    var showMemories: Boolean
        get() = sp.getBoolean("show_memories", true)
        set(value) = sp.edit { putBoolean("show_memories", value) }

    /** Asked once for permission to send notifications (progress of the backup). */
    var askedNotifications: Boolean
        get() = sp.getBoolean("asked_notifications", false)
        set(value) = sp.edit { putBoolean("asked_notifications", value) }

    /** "Ohne Anmeldung weiter": the app shows only the photos of this phone. */
    var phoneOnly: Boolean
        get() = sp.getBoolean("phoneOnly", false)
        set(value) = sp.edit { putBoolean("phoneOnly", value) }

    /** "Medienverwaltung" was offered once and answered: never again by itself. */
    var manageOffered: Boolean
        get() = sp.getBoolean("manageOffered", false)
        set(value) = sp.edit { putBoolean("manageOffered", value) }

    /** Asked once for reading the place of photos ([FilePlace]). */
    var askedPlace: Boolean
        get() = sp.getBoolean("askedPlace", false)
        set(value) = sp.edit { putBoolean("askedPlace", value) }

    /** Photos saved by older versions have got the place of the file on the phone ([FilePlace]). */
    var placesAdded: Boolean
        get() = sp.getBoolean("placesAdded", false)
        set(value) = sp.edit { putBoolean("placesAdded", value) }

    /** Media ids the person brought back to the phone: "Nach dem Sichern vom Handy löschen" leaves them alone. */
    var stayOnPhone: Set<String>
        get() = sp.getStringSet("stayOnPhone", null).orEmpty()
        set(value) = sp.edit { putStringSet("stayOnPhone", value) }

    /**
     * The server has already switched this person over to the encrypted store. Then never fall back to the old
     * (unencrypted) photo API – not even if the key cannot be loaded at the moment.
     */
    var storeSeen: Boolean
        get() = sp.getBoolean("store_seen", false)
        set(value) = sp.edit { putBoolean("store_seen", value) }

    /** The disk cache of the previews has been switched to the new keys (ThumbKeys) once. */
    var thumbCacheV2Cleared: Boolean
        get() = sp.getBoolean("thumb_cache_v2_cleared", false)
        set(value) = sp.edit { putBoolean("thumb_cache_v2_cleared", value) }

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", true)
        set(value) = sp.edit { putBoolean("wifi_only", value) }

    // Decrypted in memory, so that not every request for a picture bothers the keystore.
    @Volatile
    private var cachedToken: String? = null

    var token: String?
        get() = cachedToken ?: sp.getString("token", null)?.let { stored ->
            runCatching {
                val data = Base64.decode(stored, Base64.NO_WRAP)
                val cipher = Cipher.getInstance(AES)
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV))
                String(cipher.doFinal(data, IV, data.size - IV), Charsets.UTF_8)
            }.getOrNull()
        }.also { cachedToken = it }
        set(value) {
            cachedToken = value
            if (value == null) {
                sp.edit { remove("token") }
                return
            }
            val cipher = Cipher.getInstance(AES)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val data = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            sp.edit { putString("token", Base64.encodeToString(data, Base64.NO_WRAP)) }
        }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "bcc_token"
        const val AES = "AES/GCM/NoPadding"
        const val IV = 12
    }
}
