package de.bccfamilie.kalender

import android.content.Context
import android.util.Base64
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Which servers this app trusts: the root certificate built into the app, and the root certificate of a server the person has
 * confirmed by typing its "Server-Code" (a server set up with the installer makes its own certificate). Nothing else, in
 * particular not the certificates of the phone. All connections of the app use [manager] or [context].
 * The same file is in every app of the family; only the package and BUILT_IN differ.
 */
object ServerTrust {
    private val BUILT_IN = R.raw.bcc_ca
    private const val KEY = "server_root"
    private const val MAX = 16 * 1024
    private const val WAIT = 8_000
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"   // the one of the recovery codes

    @Volatile private var roots: X509TrustManager? = null
    @Volatile private var ctx: SSLContext? = null

    private fun prefs(c: Context) = c.getSharedPreferences("server", Context.MODE_PRIVATE)

    private fun roots(c: Context): X509TrustManager = roots ?: synchronized(this) {
        roots ?: trusting(listOfNotNull(parse(c.resources.openRawResource(BUILT_IN).use { it.readBytes() }), saved(c))).also { roots = it }
    }

    private fun saved(c: Context): X509Certificate? = prefs(c).getString(KEY, null)?.let { parse(Base64.decode(it, Base64.NO_WRAP)) }

    internal fun trusting(cas: List<X509Certificate>): X509TrustManager {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            cas.forEachIndexed { i, ca -> setCertificateEntry("bcc-$i", ca) }
        }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            .trustManagers.first { it is X509TrustManager } as X509TrustManager
    }

    /** Looks up what is trusted at every handshake: connections made before a new server was confirmed know it as well. */
    fun manager(c: Context): X509TrustManager = object : X509TrustManager {
        private val app = c.applicationContext
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = roots(app).checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("Diese App ist kein Server.")
        override fun getAcceptedIssuers(): Array<X509Certificate> = roots(app).acceptedIssuers
    }

    fun context(c: Context): SSLContext = ctx ?: synchronized(this) {
        ctx ?: SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager(c)), null) }.also { ctx = it }
    }

    /**
     * Only on the sign-in screen, after a connection failed because of the certificate: the root certificate of a server the
     * app does not know yet, or null (no BCC server, or one that is trusted already: then something else is wrong).
     * This one connection checks nothing, so it sends nothing, and the answer is only data until the person has typed the code.
     */
    fun unknown(c: Context, host: String): X509Certificate? = try {
        val anyone = object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val conn = URL("https://$host/bcc-root-ca.crt").openConnection() as HttpsURLConnection
        conn.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(anyone), null) }.socketFactory
        conn.setHostnameVerifier { _, _ -> true }
        conn.connectTimeout = WAIT
        conn.readTimeout = WAIT
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        val until = System.nanoTime() + WAIT * 1_000_000L
        val data = ByteArray(MAX + 1)
        var n = 0
        try {
            if (conn.responseCode == 200) conn.inputStream.use { s ->
                while (n < data.size && System.nanoTime() < until) { val r = s.read(data, n, data.size - n); if (r < 0) break; n += r }
            }
        } finally { conn.disconnect() }
        if (n > MAX) null else root(data.copyOf(n))?.takeIf { ca -> roots(c).acceptedIssuers.none { it == ca } }
    } catch (_: Exception) { null }

    /** Exactly one certificate (PEM or DER). */
    private fun parse(data: ByteArray): X509Certificate? =
        CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(data)).singleOrNull() as? X509Certificate

    /** A certificate that is allowed to sign others and is signed by itself. */
    internal fun root(data: ByteArray): X509Certificate? = try {
        parse(data)?.takeIf {
            it.checkValidity()
            it.verify(it.publicKey)
            it.basicConstraints >= 0 && it.subjectX500Principal == it.issuerX500Principal
        }
    } catch (_: Exception) { null }

    /** 16 characters = the first 80 bits of the certificate's SHA-256, as the server shows it. */
    internal fun code(sha256: ByteArray): String = BigInteger(1, sha256.copyOf(10)).let { n ->
        (0 until 16).map { ALPHABET[n.shiftRight(75 - 5 * it).toInt() and 31] }.joinToString("").chunked(4).joinToString("-")
    }

    private fun plain(code: String) = code.uppercase().replace('O', '0').replace('I', '1').replace('L', '1').filter { it.isLetterOrDigit() }

    fun matches(typed: String, ca: X509Certificate): Boolean {
        val want = code(MessageDigest.getInstance("SHA-256").digest(ca.encoded))
        return MessageDigest.isEqual(plain(typed).toByteArray(), plain(want).toByteArray())
    }

    /** Is it as long as a code? (for the button) */
    fun complete(typed: String) = plain(typed).length == 16

    /** After the right code: from now on this server is trusted, next to the built-in one. */
    fun save(c: Context, ca: X509Certificate) {
        prefs(c).edit().putString(KEY, Base64.encodeToString(ca.encoded, Base64.NO_WRAP)).apply()
        synchronized(this) { roots = null }
    }
}
