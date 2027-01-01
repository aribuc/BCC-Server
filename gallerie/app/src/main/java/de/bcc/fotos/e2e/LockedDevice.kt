package de.bcc.fotos.e2e

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import androidx.activity.ComponentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.security.PrivateKey
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The keystore key of the locked folder is no longer valid (screen lock or fingerprints changed). */
class LockedInvalidated : Exception("Die Displaysperre oder die Fingerabdrücke wurden geändert. Dieses Handy muss für den " +
    "gesperrten Ordner neu angemeldet werden.")

/** The person has cancelled the prompt (fingerprint/PIN). */
class LockedCancelled : Exception("Abgebrochen.")

/**
 * The device key of this phone for the locked folder: a P-256 key pair in software. The private part
 * only lies sealed in the app's settings – with an AES key in the Android Keystore (alias `bcc-locked`) that
 * only works after a fingerprint or the phone's PIN (BiometricPrompt). Without this confirmation it cannot be opened,
 * not even by reading out the storage.
 *  - API ≥ 30: every use confirmed on its own (CryptoObject), BIOMETRIC_STRONG or the device PIN.
 *  - API 29: a confirmation is valid for 15 s (the device PIN only works without a CryptoObject there).
 * New device data is only "noted" at first and only taken over after the server's answer ([commit]).
 * Signing out (an expired session too) leaves the device data on the phone – it is often the only way to the
 * locked photos. It is only gone with "Dieses Gerät vergessen" when signing out, when removing the device or when
 * the keystore key has become invalid. It belongs to the person it was taken over for ([commit]).
 */
object LockedDevice {
    const val ALIAS = "bcc-locked"
    private const val PREFS = "locked_device"
    private const val KEYSTORE = "AndroidKeyStore"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** This phone has device data that was taken over (id + public key registered at the server). */
    fun hasKey(c: Context): Boolean = p(c).getString("pub", null) != null && p(c).getString("sealed", null) != null

    /** Who the device data taken over is valid for (null = from before this version, valid for every person). */
    fun person(c: Context): String? = p(c).getString("person", null)

    /** Does the device data taken over belong to a person other than [person]? */
    fun foreign(c: Context, person: String): Boolean = hasKey(c) && person(c).let { it != null && it != person }

    /** (Device id, public key b64) of the device data taken over or noted; null for somebody else's. */
    fun local(c: Context, person: String? = null): Pair<String, String>? {
        if (person != null && foreign(c, person)) return null
        return p(c).getString("pub", null)?.let { Vault.deviceId(c) to it }
    }
    fun staged(c: Context): Pair<String, String>? = p(c).getString("new_pub", null)?.let { Vault.deviceId(c) to it }

    /** Take over noted device data (the server has accepted it), for [person]. */
    fun commit(c: Context, person: String? = null) {
        val pr = p(c)
        val pub = pr.getString("new_pub", null) ?: return
        val sealed = pr.getString("new_sealed", null) ?: return
        val e = pr.edit().putString("pub", pub).putString("sealed", sealed).remove("new_pub").remove("new_sealed")
        if (person != null) e.putString("person", person)
        e.commit()
    }

    /** Discard noted device data (the server has not taken it). */
    fun dropStaged(c: Context) { p(c).edit().remove("new_pub").remove("new_sealed").commit() }

    /** Forget everything: device data and the keystore key ("Dieses Gerät vergessen", or after [LockedInvalidated]). */
    fun reset(c: Context) {
        p(c).edit().clear().commit()
        runCatching { KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS) }
    }

    /** Translate keystore errors into errors of the app (invalid key -> [LockedInvalidated]). */
    fun mapError(e: Throwable): Throwable {
        var x: Throwable? = e
        while (x != null) {
            if (x is KeyPermanentlyInvalidatedException) return LockedInvalidated()
            if (x is UserNotAuthenticatedException) return E2eException(0, "Bitte noch einmal bestätigen.")
            x = x.cause
        }
        return e
    }

    private inline fun <T> keystore(block: () -> T): T = try { block() } catch (e: Exception) { throw mapError(e) }

    private fun secure(c: Context) {
        if (!c.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            throw E2eException(0, "Bitte zuerst eine Displaysperre (PIN, Muster oder Fingerabdruck) einrichten.")
        }
    }

    private fun stored(): SecretKey? = KeyStore.getInstance(KEYSTORE).apply { load(null) }.getKey(ALIAS, null) as? SecretKey

    private fun newSecret(): SecretKey {
        val b = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= 30) {
            b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
        } else {
            @Suppress("DEPRECATION") b.setUserAuthenticationValidityDurationSeconds(15)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply { init(b.build()) }.generateKey()
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    /**
     * New device key pair: the private part is sealed after the confirmation and noted. Returns the
     * public part (65 bytes, 04||X||Y). An existing keystore key stays (device data taken over can
     * still be read), one that has become invalid is replaced.
     */
    suspend fun create(activity: ComponentActivity, person: String? = null): ByteArray {
        val app = activity.applicationContext
        if (person != null && foreign(app, person)) {
            // never overwrite another person's key: it may be their only way to their photos
            throw E2eException(0, "Auf diesem Handy ist der gesperrte Ordner schon für eine andere Person eingerichtet.")
        }
        secure(app)
        var secret = withContext(Dispatchers.IO) { stored() ?: newSecret() }
        val kp = E2e.newKeyPair()
        val d = E2e.scalar(kp.private)
        try {
            val sealed = if (Build.VERSION.SDK_INT >= 30) {
                val ci = try { cipher().apply { init(Cipher.ENCRYPT_MODE, secret) } } catch (e: KeyPermanentlyInvalidatedException) {
                    withContext(Dispatchers.IO) { reset(app); secret = newSecret() }
                    cipher().apply { init(Cipher.ENCRYPT_MODE, secret) }
                }
                val r = prompt(activity, "Gesperrten Ordner einrichten", BiometricPrompt.CryptoObject(ci))
                val c2 = r.cryptoObject?.cipher ?: ci
                keystore { c2.iv + c2.doFinal(d) }
            } else {
                prompt(activity, "Gesperrten Ordner einrichten", null)
                keystore { cipher().apply { init(Cipher.ENCRYPT_MODE, secret) }.let { it.iv + it.doFinal(d) } }
            }
            val pub = E2e.rawPublic(kp.public)
            p(app).edit().putString("new_pub", E2e.b64(pub)).putString("new_sealed", E2e.b64(sealed)).commit()
            return pub
        } finally { d.fill(0) }
    }

    /** Fingerprint/PIN -> private device key (only in memory; [staged] = the noted device data). */
    suspend fun unlock(activity: ComponentActivity, staged: Boolean = false): PrivateKey {
        val app = activity.applicationContext
        val raw = p(app).getString(if (staged) "new_sealed" else "sealed", null)?.let { E2e.unb64(it) }
            ?: throw E2eException(0, "Dieses Handy hat noch keinen Schlüssel für den gesperrten Ordner.")
        secure(app)
        val secret = withContext(Dispatchers.IO) { keystore { stored() } } ?: throw LockedInvalidated()
        val iv = GCMParameterSpec(128, raw, 0, 12)
        val d = if (Build.VERSION.SDK_INT >= 30) {
            val ci = keystore { cipher().apply { init(Cipher.DECRYPT_MODE, secret, iv) } }
            val r = prompt(activity, "Gesperrten Ordner öffnen", BiometricPrompt.CryptoObject(ci))
            val c2 = r.cryptoObject?.cipher ?: ci
            keystore { c2.doFinal(raw, 12, raw.size - 12) }
        } else {
            prompt(activity, "Gesperrten Ordner öffnen", null)
            keystore { cipher().apply { init(Cipher.DECRYPT_MODE, secret, iv) }.doFinal(raw, 12, raw.size - 12) }
        }
        try { return E2e.privateFromScalar(d) } finally { d.fill(0) }
    }

    private suspend fun prompt(a: ComponentActivity, title: String, crypto: BiometricPrompt.CryptoObject?): BiometricPrompt.AuthenticationResult =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                val b = BiometricPrompt.Builder(a).setTitle(title).setSubtitle("Mit Fingerabdruck oder Handy-PIN bestätigen")
                if (Build.VERSION.SDK_INT >= 30) {
                    b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                } else {
                    @Suppress("DEPRECATION") b.setDeviceCredentialAllowed(true)
                }
                val cb = object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (cont.isActive) cont.resume(result)
                    }
                    override fun onAuthenticationError(code: Int, msg: CharSequence) {
                        if (!cont.isActive) return
                        cont.resumeWithException(when (code) {
                            BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> LockedCancelled()
                            BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL ->
                                E2eException(0, "Bitte zuerst eine Displaysperre (PIN, Muster oder Fingerabdruck) einrichten.")
                            else -> E2eException(0, msg.toString().ifBlank { "Bestätigung fehlgeschlagen." })
                        })
                    }
                    // onAuthenticationFailed: a wrong finger – the prompt stays open
                }
                val p = b.build()
                if (crypto != null) p.authenticate(crypto, cancel, a.mainExecutor, cb) else p.authenticate(cancel, a.mainExecutor, cb)
            }
        }
}
