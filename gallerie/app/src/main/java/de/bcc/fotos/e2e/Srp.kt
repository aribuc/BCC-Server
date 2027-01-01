// Copy from platform/android (net.bcc.app/Srp.kt) - change it there first, then copy it here.
package de.bcc.fotos.e2e

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SRP-6a client: proves the PIN to the server without sending it (server: server/bcc/srp.py, vectors: server/tests/vectors/srp.json).
 * RFC 5054 3072-bit group, g = 5, SHA-256, numbers padded to 384 bytes, x = PBKDF2-HMAC-SHA256(pin, salt || name, iter, 32).
 */
object Srp {
    val N = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16)
    val G: BigInteger = BigInteger.valueOf(5)
    const val NBYTES = 384
    const val ITER = 210_000
    private val rnd = SecureRandom()

    fun pad(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == NBYTES -> b
            b.size > NBYTES -> b.copyOfRange(b.size - NBYTES, b.size)
            else -> ByteArray(NBYTES - b.size) + b
        }
    }

    fun h(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }
    private fun int(b: ByteArray) = BigInteger(1, b)

    val k: BigInteger by lazy { int(h(pad(N), pad(G))) }

    fun x(name: String, pin: String, salt: ByteArray, iter: Int): BigInteger =
        int(E2e.pbkdf2(pin, salt + name.toByteArray(Charsets.UTF_8), iter))

    fun verifier(name: String, pin: String, salt: ByteArray, iter: Int): BigInteger = G.modPow(x(name, pin, salt, iter), N)

    class Proof(val A: BigInteger, val m1: ByteArray, val key: ByteArray) {
        fun expectedM2(): ByteArray = h(pad(A), m1, key)
    }

    /** Client side of one login. `a` only for tests. */
    fun proof(name: String, pin: String, salt: ByteArray, iter: Int, B: BigInteger, a: BigInteger = BigInteger(256, rnd)): Proof {
        require(B.mod(N) != BigInteger.ZERO) { "The answer of the server is not valid" }
        val A = G.modPow(a, N)
        val u = int(h(pad(A), pad(B)))
        require(u != BigInteger.ZERO) { "The answer of the server is not valid" }
        val x = x(name, pin, salt, iter)
        val base = (B - k.multiply(G.modPow(x, N))).mod(N)
        val S = base.modPow(a + u.multiply(x), N)
        val key = h(pad(S))
        return Proof(A, h(pad(A), pad(B), key), key)
    }

    /** Data for POST /api/auth/srp/register (new verifier for the PIN just typed). */
    fun registration(name: String, pin: String): Triple<String, Int, String> {
        val salt = E2e.random(16)
        return Triple(E2e.b64(salt), ITER, E2e.b64(pad(verifier(name, pin, salt, ITER))))
    }

    fun b64(n: BigInteger) = E2e.b64(pad(n))
    fun unb64(s: String) = int(E2e.unb64(s))
}
