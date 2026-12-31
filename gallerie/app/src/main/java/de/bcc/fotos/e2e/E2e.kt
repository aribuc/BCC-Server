// Kopie aus bcc-platform/android (net.bcc.app/E2e.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption of the BCC store. Same building blocks and format as the calendar (so one person has one
 * "BCC-Schlüssel" for all apps): P-256 ECDH, AES-256-GCM, HKDF-SHA256, PBKDF2-HMAC-SHA256, base64url without padding,
 * AES-GCM = nonce(12) || ct+tag, ECIES = ephemeral public key (65) || nonce || ct+tag.
 * Formats: platform/docs/verschluesselung.md; reference vectors: server/tests/vectors/store.json.
 * Pure JVM code (no Android classes) so unit tests cover it.
 */
object E2e {
    const val CHUNK = 4 * 1024 * 1024
    const val RC_ROUNDS = 100_000
    const val INFO_SPACE = "bcc-space-wrap-v1"
    const val INFO_PAIR = "bcc-pair-v1"
    const val INFO_FK_PUB = "bcc-fk-pub-v1"
    private const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"   // Crockford base32: no I, L, O, U
    private val rnd = SecureRandom()

    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
    fun newKey(): ByteArray = random(32)
    /** Node / album ids: 128 random bits. */
    fun newId(): String = b64(random(16))

    fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getUrlDecoder().decode(s.trimEnd('='))

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------ AES-GCM
    fun sealRaw(key: ByteArray, plain: ByteArray, aad: String, nonce: ByteArray = random(12)): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        return nonce + c.doFinal(plain)
    }

    fun seal(key: ByteArray, plain: ByteArray, aad: String): String = b64(sealRaw(key, plain, aad))

    /** Throws (AEADBadTagException) when the key is wrong or the data was changed. */
    fun open(key: ByteArray, sealed: String, aad: String): ByteArray = openRaw(key, unb64(sealed), aad)

    fun openRaw(key: ByteArray, raw: ByteArray, aad: String): ByteArray {
        require(raw.size > 28) { "zu kurz" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        c.updateAAD(aad.toByteArray())
        return c.doFinal(raw, 12, raw.size - 12)
    }

    // ------------------------------------------------------------ KDFs
    fun hkdf(ikm: ByteArray, info: String, salt: ByteArray = ByteArray(32)): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray())
        mac.update(1)
        return mac.doFinal()
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** PBKDF2-HMAC-SHA256 over the UTF-8 bytes (own loop: Android's SecretKeyFactory handles non-ASCII differently). */
    fun pbkdf2(password: String, salt: ByteArray, rounds: Int): ByteArray {
        require(password.isNotEmpty()) { "leeres Passwort" }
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

    // ------------------------------------------------------------ P-256
    private val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), rnd) }.generateKeyPair()

    private fun fixed32(i: BigInteger): ByteArray {
        val b = i.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    /** Uncompressed point (0x04 || X || Y), = WebCrypto "raw". */
    fun rawPublic(k: PublicKey): ByteArray = (k as ECPublicKey).w.let { byteArrayOf(4) + fixed32(it.affineX) + fixed32(it.affineY) }

    fun publicFromRaw(raw: ByteArray): PublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "kein P-256-Schlüssel" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }

    fun privateFromPkcs8(b: ByteArray): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b))

    /** Private scalar d, 32 bytes big-endian (= WebCrypto JWK "d"). */
    fun scalar(k: PrivateKey): ByteArray = fixed32((k as ECPrivateKey).s)

    fun privateFromScalar(d: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, d), params))

    /** Public key belonging to a private scalar (G * d), for checking a space key against the server's copy. */
    fun publicFromScalar(d: ByteArray): ByteArray {
        val p = params
        val q = mul(p.generator, BigInteger(1, d), p)
        return byteArrayOf(4) + fixed32(q.affineX) + fixed32(q.affineY)
    }

    // small affine double-and-add; only used once per space key, speed does not matter
    private fun mul(g: ECPoint, k: BigInteger, p: ECParameterSpec): ECPoint {
        val prime = (p.curve.field as java.security.spec.ECFieldFp).p
        val a = p.curve.a
        fun add(P: ECPoint, Q: ECPoint): ECPoint {
            if (P == ECPoint.POINT_INFINITY) return Q
            if (Q == ECPoint.POINT_INFINITY) return P
            val lambda = if (P.affineX == Q.affineX) {
                if ((P.affineY + Q.affineY).mod(prime) == BigInteger.ZERO) return ECPoint.POINT_INFINITY
                (P.affineX.pow(2).multiply(BigInteger.valueOf(3)) + a).multiply(P.affineY.shiftLeft(1).modInverse(prime)).mod(prime)
            } else (Q.affineY - P.affineY).multiply((Q.affineX - P.affineX).modInverse(prime)).mod(prime)
            val x = (lambda.pow(2) - P.affineX - Q.affineX).mod(prime)
            val y = (lambda.multiply(P.affineX - x) - P.affineY).mod(prime)
            return ECPoint(x, y)
        }
        var r = ECPoint.POINT_INFINITY
        var base = g
        for (i in 0 until k.bitLength()) {
            if (k.testBit(i)) r = add(r, base)
            base = add(base, base)
        }
        return r
    }

    private fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }

    /** Wrap a key for the owner of `recipient` (ECIES); `info` names the purpose, `aad` binds it to one object. */
    fun eciesWrap(recipient: PublicKey, key: ByteArray, info: String, aad: String): String {
        val eph = newKeyPair()
        val kek = hkdf(ecdh(eph.private, recipient), info)
        return b64(rawPublic(eph.public) + sealRaw(kek, key, aad))
    }

    fun eciesUnwrap(priv: PrivateKey, wrapped: String, info: String, aad: String): ByteArray {
        val raw = unb64(wrapped)
        require(raw.size > 65 + 28) { "zu kurz" }
        val kek = hkdf(ecdh(priv, publicFromRaw(raw.copyOfRange(0, 65))), info)
        return openRaw(kek, raw.copyOfRange(65, raw.size), aad)
    }

    // ------------------------------------------------------------ file content
    fun chunksFor(size: Long): Int = ((size + CHUNK - 1) / CHUNK).toInt()
    /** Size the server sees: rounded up to whole 4 KiB. */
    fun roundSize(size: Long): Long = (size + 4095) / 4096 * 4096

    private fun chunkNonce(prefix: ByteArray, n: Int) = prefix + byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    private fun chunkAad(id: String, n: Int, last: Boolean) = "chunk:$id:$n:${if (last) 1 else 0}"

    /** Encrypted chunk without nonce (the nonce follows from the file's prefix and n). */
    fun chunkSeal(fk: ByteArray, prefix: ByteArray, id: String, n: Int, last: Boolean, plain: ByteArray, len: Int = plain.size): ByteArray {
        require(prefix.size == 8)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fk, "AES"), GCMParameterSpec(128, chunkNonce(prefix, n)))
        c.updateAAD(chunkAad(id, n, last).toByteArray())
        return c.doFinal(plain, 0, len)
    }

    fun chunkOpen(fk: ByteArray, prefix: ByteArray, id: String, n: Int, last: Boolean, sealed: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(fk, "AES"), GCMParameterSpec(128, chunkNonce(prefix, n)))
        c.updateAAD(chunkAad(id, n, last).toByteArray())
        return c.doFinal(sealed)
    }

    /** Content fingerprint inside a space: same file in the same space -> same value; meaningless elsewhere. */
    fun fp(fpKey: ByteArray, sha256: ByteArray): String = hex(hmac(fpKey, sha256))

    // ------------------------------------------------------------ recovery code (same as the calendar)
    fun newRecoveryCode(): String = (1..24).map { CODE_ALPHABET[rnd.nextInt(32)] }.joinToString("")
    fun formatCode(code: String) = code.chunked(4).joinToString("-")
    fun normalizeCode(input: String): String = input.uppercase().filter { it.isLetterOrDigit() }
        .map { when (it) { 'O' -> '0'; 'I', 'L' -> '1'; 'U' -> 'V'; else -> it } }.joinToString("")
    fun validCode(code: String) = code.length == 24 && code.all { it in CODE_ALPHABET }

    /** Short fingerprint of a public key (shown when pairing / when someone's key changes). */
    fun keyFingerprint(pubRaw: ByteArray): String = sha256(pubRaw).take(6).joinToString(" ") { "%02X".format(it) }
}

/** Key of one space (own:<person> or family): private scalar d and the keys derived from it. */
class SpaceKey(val id: String, val d: ByteArray) {
    val kw: ByteArray = E2e.hkdf(d, "bcc-fk-wrap-v1")
    val nk: ByteArray = E2e.hkdf(d, "bcc-rk-meta-v1")
    val fpKey: ByteArray = E2e.hkdf(d, "bcc-rk-fp-v1")
    val priv: PrivateKey by lazy { E2e.privateFromScalar(d) }

    fun wrapFk(nodeId: String, fk: ByteArray): String = E2e.seal(kw, fk, "node:$nodeId")

    /** kind "rk" = normal; "pub" = wrapped by the server during the changeover (repacked by the device afterwards). */
    fun unwrapFk(nodeId: String, wrapped: String, kind: String): ByteArray =
        if (kind == "pub") E2e.eciesUnwrap(priv, wrapped, E2e.INFO_FK_PUB, "node:$nodeId") else E2e.open(kw, wrapped, "node:$nodeId")

    /** Wrapped for a member (person key or family device key). */
    fun wrapFor(member: PublicKey): String = E2e.eciesWrap(member, d, E2e.INFO_SPACE, "space:$id")

    companion object {
        fun create(id: String): Pair<SpaceKey, String> {
            val kp = E2e.newKeyPair()
            return SpaceKey(id, E2e.scalar(kp.private)) to E2e.b64(E2e.rawPublic(kp.public))
        }
        fun unwrap(id: String, wrapped: String, person: PrivateKey) = SpaceKey(id, E2e.eciesUnwrap(person, wrapped, E2e.INFO_SPACE, "space:$id"))
    }
}
