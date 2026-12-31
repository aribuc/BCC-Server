package de.bccfamilie.kalender

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption of the calendar. Only primitives that WebCrypto has too (the website comes later):
 * P-256 ECDH, AES-256-GCM, HKDF-SHA256, PBKDF2-HMAC-SHA256. Format: base64url without padding;
 * AES-GCM = nonce(12) || ciphertext+tag; ECIES = ephemeral public key (65, uncompressed) || nonce || ciphertext+tag.
 * Pure JVM code (no Android classes) so it is covered by unit tests.
 */
object Crypto {
    private val rnd = SecureRandom()
    const val PW_ROUNDS = 600_000
    const val RC_ROUNDS = 100_000
    private val WRAP_INFO = "bcc-cal-wrap-v1".toByteArray()
    private const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"   // Crockford base32: no I, L, O, U

    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
    fun newKey(): ByteArray = random(32)

    fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getUrlDecoder().decode(s.trimEnd('='))

    // ------------------------------------------------------------ AES-GCM
    fun seal(key: ByteArray, plain: ByteArray, aad: String): String {
        val nonce = random(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        return b64(nonce + c.doFinal(plain))
    }

    /** Throws (AEADBadTagException) when the key is wrong or the data was changed. */
    fun open(key: ByteArray, sealed: String, aad: String): ByteArray = openRaw(key, unb64(sealed), aad)

    private fun openRaw(key: ByteArray, raw: ByteArray, aad: String): ByteArray {
        require(raw.size > 28) { "zu kurz" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        c.updateAAD(aad.toByteArray())
        return c.doFinal(raw, 12, raw.size - 12)
    }

    // ------------------------------------------------------------ KDFs
    /** PBKDF2-HMAC-SHA256 over the UTF-8 bytes (own loop: Android's SecretKeyFactory handles non-ASCII differently). */
    fun pbkdf2(password: String, salt: ByteArray, rounds: Int): ByteArray {
        require(password.isNotEmpty()) { "leeres Passwort" }     // JCA refuses empty HMAC keys
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        val u = mac.doFinal()
        val out = u.copyOf()
        repeat(rounds - 1) {
            mac.update(u)
            mac.doFinal(u, 0)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }

    fun hkdf(ikm: ByteArray, info: ByteArray, salt: ByteArray = ByteArray(32)): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1)
        return mac.doFinal()
    }

    // ------------------------------------------------------------ P-256
    private val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), rnd) }.generateKeyPair()

    /** Uncompressed point (0x04 || X || Y), = WebCrypto "raw". */
    fun rawPublic(k: PublicKey): ByteArray {
        val w = (k as ECPublicKey).w
        fun fixed(i: BigInteger): ByteArray {
            val b = i.toByteArray()
            return when {
                b.size == 32 -> b
                b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
                else -> ByteArray(32 - b.size) + b
            }
        }
        return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)
    }

    fun publicFromRaw(raw: ByteArray): PublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "kein P-256-Schlüssel" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }

    fun privateFromPkcs8(b: ByteArray): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b))

    private fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }

    /** Wrap a key for the owner of `recipient` (ECIES). aad binds it to its use, e.g. "ck:<calendar id>". */
    fun wrapFor(recipient: PublicKey, key: ByteArray, aad: String, info: ByteArray = WRAP_INFO): String {
        val eph = newKeyPair()
        val kek = hkdf(ecdh(eph.private, recipient), info)
        return b64(rawPublic(eph.public) + unb64(seal(kek, key, aad)))
    }

    fun unwrap(priv: PrivateKey, wrapped: String, aad: String, info: ByteArray = WRAP_INFO): ByteArray {
        val raw = unb64(wrapped)
        require(raw.size > 65 + 28) { "zu kurz" }
        val kek = hkdf(ecdh(priv, publicFromRaw(raw.copyOfRange(0, 65))), info)
        return openRaw(kek, raw.copyOfRange(65, raw.size), aad)
    }

    /** Pairing of a new device (same as the BCC app, E2e.INFO_PAIR): the master key wrapped for the device's one-time key. */
    val PAIR_INFO = "bcc-pair-v1".toByteArray()

    /** Short fingerprint of a public key (shown when someone's key changes). */
    fun fingerprint(pubRaw: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(pubRaw).take(6).joinToString(" ") { "%02X".format(it) }

    // ------------------------------------------------------------ recovery code
    /** 24 characters (120 bits), shown as 6 groups of 4. */
    fun newRecoveryCode(): String = (1..24).map { CODE_ALPHABET[rnd.nextInt(32)] }.joinToString("")

    fun formatCode(code: String) = code.chunked(4).joinToString("-")

    /** Accepts lower case, spaces, dashes and the usual mix-ups (O/0, I/L/1). */
    fun normalizeCode(input: String): String = input.uppercase().filter { it.isLetterOrDigit() }
        .map { when (it) { 'O' -> '0'; 'I', 'L' -> '1'; 'U' -> 'V'; else -> it } }.joinToString("")

    fun validCode(code: String) = code.length == 24 && code.all { it in CODE_ALPHABET }
}

/** The person's keys after unlocking: master key, own key pair. */
class Identity(val mk: ByteArray, val priv: PrivateKey, val pubRaw: ByteArray) {
    val pub: PublicKey get() = Crypto.publicFromRaw(pubRaw)
}

/**
 * What lies on the server (all base64url): public key, private key sealed with MK, MK wrapped with password and code.
 * kdf = JSON {"v":1,"pw":{"salt","rounds"},"rc":{"salt","rounds"}}.
 * Since the "BCC-Schlüssel" (one key for all BCC apps, made by the BCC app or here) there is no password (mkPw null)
 * and the recovery code is optional (mkRc null): the key comes from another BCC app on this phone or by pairing.
 */
data class KeyBundle(val pub: String, val priv: String, val mkPw: String?, val mkRc: String?, val kdf: String?) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("pub", pub).put("priv", priv)
        .put("mk_pw", mkPw ?: org.json.JSONObject.NULL).put("mk_rc", mkRc ?: org.json.JSONObject.NULL).put("kdf", kdf ?: org.json.JSONObject.NULL)

    companion object {
        private fun org.json.JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotEmpty() }

        fun of(o: org.json.JSONObject?): KeyBundle? = o?.let { KeyBundle(it.getString("pub"), it.getString("priv"), it.str("mk_pw"), it.str("mk_rc"), it.str("kdf")) }
    }
}

object Keys {
    /** A new BCC-Schlüssel without password: (pub, priv sealed with MK, identity). */
    fun createKey(): Pair<KeyBundle, Identity> {
        val mk = Crypto.newKey()
        val kp = Crypto.newKeyPair()
        val pubRaw = Crypto.rawPublic(kp.public)
        return KeyBundle(Crypto.b64(pubRaw), Crypto.seal(mk, kp.private.encoded, "priv"), null, null, null) to Identity(mk, kp.private, pubRaw)
    }

    /** New recovery-code wrapping; a calendar password part ("pw") of older keys stays. Returns (mkRc, kdf). */
    fun recoveryWrap(kdf: String?, mk: ByteArray, code: String): Pair<String, String> {
        val salt = Crypto.random(16)
        val o = kdf?.let { runCatching { org.json.JSONObject(it) }.getOrNull() } ?: org.json.JSONObject().put("v", 1)
        o.put("rc", org.json.JSONObject().put("salt", Crypto.b64(salt)).put("rounds", Crypto.RC_ROUNDS))
        return Crypto.seal(Crypto.pbkdf2(code, salt, Crypto.RC_ROUNDS), mk, "mk") to o.toString()
    }

    fun create(password: String, code: String): Pair<KeyBundle, Identity> {
        val mk = Crypto.newKey()
        val kp = Crypto.newKeyPair()
        val pubRaw = Crypto.rawPublic(kp.public)
        val pwSalt = Crypto.random(16)
        val rcSalt = Crypto.random(16)
        val kdf = kdfJson(pwSalt, rcSalt)
        val bundle = KeyBundle(
            pub = Crypto.b64(pubRaw),
            priv = Crypto.seal(mk, kp.private.encoded, "priv"),
            mkPw = Crypto.seal(Crypto.pbkdf2(password, pwSalt, Crypto.PW_ROUNDS), mk, "mk"),
            mkRc = Crypto.seal(Crypto.pbkdf2(code, rcSalt, Crypto.RC_ROUNDS), mk, "mk"),
            kdf = kdf,
        )
        return bundle to Identity(mk, kp.private, pubRaw)
    }

    fun kdfJson(pwSalt: ByteArray, rcSalt: ByteArray) =
        """{"v":1,"pw":{"salt":"${Crypto.b64(pwSalt)}","rounds":${Crypto.PW_ROUNDS}},"rc":{"salt":"${Crypto.b64(rcSalt)}","rounds":${Crypto.RC_ROUNDS}}}"""

    private fun salt(kdf: String?, which: String): Pair<ByteArray, Int> {
        val o = org.json.JSONObject(kdf ?: throw IllegalStateException("kein $which")).getJSONObject(which)
        return Crypto.unb64(o.getString("salt")) to o.getInt("rounds")
    }

    /** Throws when the password is wrong. */
    fun unlockWithPassword(b: KeyBundle, password: String): Identity {
        val (s, r) = salt(b.kdf, "pw")
        return identity(b, Crypto.open(Crypto.pbkdf2(password, s, r), b.mkPw ?: throw IllegalStateException("kein Passwort"), "mk"))
    }

    fun unlockWithCode(b: KeyBundle, code: String): Identity {
        val (s, r) = salt(b.kdf, "rc")
        return identity(b, Crypto.open(Crypto.pbkdf2(code, s, r), b.mkRc ?: throw IllegalStateException("kein Code"), "mk"))
    }

    fun identity(b: KeyBundle, mk: ByteArray): Identity =
        Identity(mk, Crypto.privateFromPkcs8(Crypto.open(mk, b.priv, "priv")), Crypto.unb64(b.pub))

    /** New wrappings of the same master key (new password and/or new code). Returns (mkPw?, mkRc?, kdf). */
    fun rewrap(b: KeyBundle, mk: ByteArray, password: String?, code: String?): Triple<String?, String?, String> {
        val old = org.json.JSONObject(b.kdf!!)
        val pwSalt = if (password != null) Crypto.random(16) else Crypto.unb64(old.getJSONObject("pw").getString("salt"))
        val rcSalt = if (code != null) Crypto.random(16) else Crypto.unb64(old.getJSONObject("rc").getString("salt"))
        return Triple(
            password?.let { Crypto.seal(Crypto.pbkdf2(it, pwSalt, Crypto.PW_ROUNDS), mk, "mk") },
            code?.let { Crypto.seal(Crypto.pbkdf2(it, rcSalt, Crypto.RC_ROUNDS), mk, "mk") },
            kdfJson(pwSalt, rcSalt),
        )
    }
}
