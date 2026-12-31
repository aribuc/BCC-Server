// Kopie aus bcc-platform/android (net.bcc.app/Vault.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets that stay on this phone: the master key (MK) of the BCC key and the space keys. Sealed with a key in the
 * Android Keystore that never leaves the phone's secure hardware; the sealed bytes sit in private app settings.
 */
object Vault {
    private const val ALIAS = "bcc-fotos-vault"
    private const val PREFS = "vault"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Random id of this app installation (pairing, device list). */
    fun deviceId(c: Context): String = p(c).getString("device_id", null) ?: E2e.newId().also { p(c).edit().putString("device_id", it).apply() }

    fun deviceName(): String = "${android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${android.os.Build.MODEL} (BCC Gallerie)"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    fun sealLocal(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return c.iv + c.doFinal(plain)
    }

    fun openLocal(sealed: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12)) }
        return c.doFinal(sealed, 12, sealed.size - 12)
    }

    fun put(c: Context, name: String, value: ByteArray?) {
        p(c).edit().apply { if (value == null) remove(name) else putString(name, E2e.b64(sealLocal(value))) }.apply()
    }

    fun get(c: Context, name: String): ByteArray? = p(c).getString(name, null)?.let {
        try { openLocal(E2e.unb64(it)) } catch (e: Exception) { null }
    }

    /** Logout: the keys go, the device id stays (so the device list does not fill up). */
    fun clear(c: Context) {
        val id = deviceId(c)
        p(c).edit().clear().putString("device_id", id).apply()
    }
}
