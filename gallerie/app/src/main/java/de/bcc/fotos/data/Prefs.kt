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

/** Ist [now] jemand anderes als die Person, die vorher angemeldet war ([before], leer = noch niemand)? */
fun otherPerson(before: String, now: String) = before.isNotEmpty() && !before.equals(now, ignoreCase = true)

/**
 * Einstellungen. Das Anmelde-Token liegt AES-GCM-verschlüsselt mit einem Schlüssel aus dem
 * Android Keystore (verlässt das Gerät nie). Das Passwort wird nirgends gespeichert.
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
     * [name] hat sich angemeldet. Was von diesem Handy gesichert und danach gelöscht wird, hat die vorige Person eingestellt:
     * In einem anderen Konto landeten sonst ihre Fotos, also ist beides dort erst einmal aus. Dieselbe Person findet alles wie vorher.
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

    /** Gesicherte Fotos automatisch vom Handy löschen. */
    var autoDelete: Boolean
        get() = sp.getBoolean("auto_delete", false)
        set(value) = sp.edit { putBoolean("auto_delete", value) }

    /** „Speicher freigeben“: nur Fotos anbieten, die älter als 30 Tage sind. */
    var freeOlder: Boolean
        get() = sp.getBoolean("free_older", true)
        set(value) = sp.edit { putBoolean("free_older", value) }

    /** Prüfsummen von Fotos, die bewusst vom NAS aufs Handy verschoben wurden → nicht wieder hochladen. */
    var noBackup: Set<String>
        get() = sp.getStringSet("no_backup", null)?.toSet() ?: emptySet()
        set(value) = sp.edit { putStringSet("no_backup", value) }

    /** Fotos aus dem Familienordner in der Gallerie zeigen (nur ansehen). */
    var showFamily: Boolean
        get() = sp.getBoolean("show_family", true)
        set(value) = sp.edit { putBoolean("show_family", value) }

    /** Rückblicke oben in der Zeitleiste zeigen. */
    var showMemories: Boolean
        get() = sp.getBoolean("show_memories", true)
        set(value) = sp.edit { putBoolean("show_memories", value) }

    /** Einmal nach der Erlaubnis für Benachrichtigungen gefragt (Fortschritt der Sicherung). */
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
     * Der Server hat diese Person schon auf den verschlüsselten Speicher umgestellt. Dann nie mehr auf die alte
     * (unverschlüsselte) Foto-API zurückfallen – auch nicht, wenn der Schlüssel gerade nicht geladen werden kann.
     */
    var storeSeen: Boolean
        get() = sp.getBoolean("store_seen", false)
        set(value) = sp.edit { putBoolean("store_seen", value) }

    /** Der Platten-Cache der Vorschaubilder wurde einmal auf die neuen Schlüssel (ThumbKeys) umgestellt. */
    var thumbCacheV2Cleared: Boolean
        get() = sp.getBoolean("thumb_cache_v2_cleared", false)
        set(value) = sp.edit { putBoolean("thumb_cache_v2_cleared", value) }

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", true)
        set(value) = sp.edit { putBoolean("wifi_only", value) }

    // Entschlüsselt im Speicher, damit nicht jede Bildanfrage den Keystore bemüht.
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
