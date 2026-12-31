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

/** Der Keystore-Schlüssel des gesperrten Ordners gilt nicht mehr (Displaysperre oder Fingerabdrücke geändert). */
class LockedInvalidated : Exception("Die Displaysperre oder die Fingerabdrücke wurden geändert. Dieses Handy muss für den " +
    "gesperrten Ordner neu angemeldet werden.")

/** Die Person hat die Abfrage (Fingerabdruck/PIN) abgebrochen. */
class LockedCancelled : Exception("Abgebrochen.")

/**
 * Der Geräteschlüssel dieses Handys für den gesperrten Ordner: ein P-256-Schlüsselpaar in Software. Der private Teil
 * liegt nur versiegelt in den App-Einstellungen – mit einem AES-Schlüssel im Android Keystore (Alias `bcc-locked`), der
 * nur nach Fingerabdruck oder Handy-PIN arbeitet (BiometricPrompt). Ohne diese Bestätigung lässt er sich nicht öffnen,
 * auch nicht durch Auslesen des Speichers.
 *  - API ≥ 30: jede Nutzung einzeln bestätigt (CryptoObject), BIOMETRIC_STRONG oder Geräte-PIN.
 *  - API 29: Bestätigung gilt 15 s (dort geht Geräte-PIN nur ohne CryptoObject).
 * Neue Gerätedaten liegen erst „vorgemerkt“ und werden erst nach der Antwort des Servers übernommen ([commit]).
 * Abmelden (auch eine abgelaufene Sitzung) lässt die Gerätedaten auf dem Handy – sie sind oft der einzige Weg zu den
 * gesperrten Fotos. Weg sind sie nur mit „Dieses Gerät vergessen“ beim Abmelden, beim Entfernen des Geräts oder wenn
 * der Keystore-Schlüssel ungültig wurde. Sie gehören der Person, für die sie übernommen wurden ([commit]).
 */
object LockedDevice {
    const val ALIAS = "bcc-locked"
    private const val PREFS = "locked_device"
    private const val KEYSTORE = "AndroidKeyStore"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Dieses Handy hat übernommene Gerätedaten (id + öffentlicher Schlüssel beim Server angemeldet). */
    fun hasKey(c: Context): Boolean = p(c).getString("pub", null) != null && p(c).getString("sealed", null) != null

    /** Für wen die übernommenen Gerätedaten gelten (null = von vor dieser Version, gilt für jede Person). */
    fun person(c: Context): String? = p(c).getString("person", null)

    /** Gehören die übernommenen Gerätedaten einer anderen Person als [person]? */
    fun foreign(c: Context, person: String): Boolean = hasKey(c) && person(c).let { it != null && it != person }

    /** (Geräte-id, öffentlicher Schlüssel b64) der übernommenen bzw. der vorgemerkten Gerätedaten; null für fremde. */
    fun local(c: Context, person: String? = null): Pair<String, String>? {
        if (person != null && foreign(c, person)) return null
        return p(c).getString("pub", null)?.let { Vault.deviceId(c) to it }
    }
    fun staged(c: Context): Pair<String, String>? = p(c).getString("new_pub", null)?.let { Vault.deviceId(c) to it }

    /** Vorgemerkte Gerätedaten übernehmen (der Server hat sie angenommen), für [person]. */
    fun commit(c: Context, person: String? = null) {
        val pr = p(c)
        val pub = pr.getString("new_pub", null) ?: return
        val sealed = pr.getString("new_sealed", null) ?: return
        val e = pr.edit().putString("pub", pub).putString("sealed", sealed).remove("new_pub").remove("new_sealed")
        if (person != null) e.putString("person", person)
        e.commit()
    }

    /** Vorgemerkte Gerätedaten verwerfen (der Server hat sie nicht genommen). */
    fun dropStaged(c: Context) { p(c).edit().remove("new_pub").remove("new_sealed").commit() }

    /** Alles vergessen: Gerätedaten und den Keystore-Schlüssel („Dieses Gerät vergessen“, oder nach [LockedInvalidated]). */
    fun reset(c: Context) {
        p(c).edit().clear().commit()
        runCatching { KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS) }
    }

    /** Keystore-Fehler in die Fehler der App übersetzen (ungültiger Schlüssel -> [LockedInvalidated]). */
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
     * Neues Geräte-Schlüsselpaar: der private Teil wird nach Bestätigung versiegelt und vorgemerkt. Gibt den
     * öffentlichen Teil zurück (65 Bytes, 04||X||Y). Ein vorhandener Keystore-Schlüssel bleibt (übernommene Gerätedaten
     * bleiben lesbar), ein ungültig gewordener wird ersetzt.
     */
    suspend fun create(activity: ComponentActivity, person: String? = null): ByteArray {
        val app = activity.applicationContext
        if (person != null && foreign(app, person)) {
            // nie den Schlüssel einer anderen Person überschreiben: er ist vielleicht ihr einziger Weg zu ihren Fotos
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

    /** Fingerabdruck/PIN -> privater Geräteschlüssel (nur im Speicher; [staged] = die vorgemerkten Gerätedaten). */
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
                    // onAuthenticationFailed: ein falscher Finger – die Abfrage bleibt offen
                }
                val p = b.build()
                if (crypto != null) p.authenticate(crypto, cancel, a.mainExecutor, cb) else p.authenticate(cancel, a.mainExecutor, cb)
            }
        }
}
