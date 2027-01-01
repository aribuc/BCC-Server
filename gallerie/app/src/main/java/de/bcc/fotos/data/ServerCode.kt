package de.bcc.fotos.data

import android.annotation.SuppressLint
import de.bcc.fotos.e2e.E2e
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/*
 * "Server-Code": lets the finished app work with another BCC server than the one it was built for. Such a server has its own
 * root certificate. The person types the code of it once at the sign-in; from then on the app trusts the built-in root and
 * this one, nothing else (never the certificates of the system).
 */

/** Start page of a BCC server; there it hands out its root certificate. */
const val SITE_PORT = 443
private const val ROOT_PATH = "/bcc-root-ca.crt"
private const val ROOT_MAX = 16 * 1024L
private const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

/** Code of a root certificate (DER): the first 80 bits of its SHA-256, five per character. */
fun serverCode(der: ByteArray): String = codeOf(MessageDigest.getInstance("SHA-256").digest(der))

internal fun codeOf(sha: ByteArray): String {
    val bits = java.math.BigInteger(1, sha.copyOf(10))
    return (15 downTo 0).map { CODE_ALPHABET[bits.shiftRight(5 * it).toInt() and 31] }.joinToString("").chunked(4).joinToString("-")
}

/** Is [typed] the code of [root]? Upper and lower case, dashes and O/0, I/L/1 do not matter; compared in constant time. */
fun codeFits(typed: String, root: X509Certificate): Boolean =
    MessageDigest.isEqual(E2e.normalizeCode(typed).toByteArray(), E2e.normalizeCode(serverCode(root.encoded)).toByteArray())

/** What the QR code in the administration of a server says: "bccserver:192.168.1.20/XXXX-XXXX-XXXX-XXXX" (docs/server-code.md). */
class ServerQr(val address: String, val code: String)

private val SERVER_QR = Regex("bccserver:([a-z0-9.-]{1,253}(?::[0-9]{1,5})?)/((?:[0-9a-z]{4}-?){4})", RegexOption.IGNORE_CASE)

/** null = some other QR code */
fun serverQr(text: String): ServerQr? = SERVER_QR.matchEntire(text.trim())?.let { ServerQr(it.groupValues[1], it.groupValues[2]) }

/** The certificate is fine in itself, but no root this app trusts has signed it. */
class UnknownServerException(cause: Throwable) : CertificateException("Unknown root certificate", cause)

fun Throwable.unknownServer(): Boolean = generateSequence(this) { it.cause }.take(12).any { it is UnknownServerException }

fun readCerts(pem: InputStream): List<X509Certificate> =
    pem.use { CertificateFactory.getInstance("X.509").generateCertificates(it) }.filterIsInstance<X509Certificate>()

/** Exactly one certificate that may sign others and that is signed by itself, otherwise null. */
fun parseRoot(data: ByteArray): X509Certificate? = runCatching {
    readCerts(data.inputStream()).single().also { c ->
        require(c.basicConstraints >= 0 && c.subjectX500Principal == c.issuerX500Principal)
        c.verify(c.publicKey)
    }
}.getOrNull()

/** Trusts [builtIn] (empty in the app for everybody) and the one root that was confirmed with its code ([file] keeps it). */
@SuppressLint("CustomX509TrustManager")
class ServerTrust(private val builtIn: List<X509Certificate>, private val file: File? = null) : X509TrustManager {
    @Volatile private var roots = builtIn + listOfNotNull(file?.takeIf { it.isFile }?.let { f -> runCatching { f.readBytes() }.getOrNull() }?.let(::parseRoot))
    @Volatile private var checker = checker(roots)

    /** From now on [root] is trusted too, in place of one that was confirmed earlier. */
    @Synchronized
    fun save(root: X509Certificate) {
        file?.let { f ->
            val tmp = File(f.path + ".part")
            tmp.writeBytes(root.encoded)
            tmp.renameTo(f)
        }
        roots = builtIn + root
        checker = checker(roots)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        try {
            if (roots.isEmpty()) throw CertificateException("No server confirmed yet")
            checker.checkServerTrusted(chain, authType)
        } catch (e: CertificateException) {
            throw if (unknown(chain)) UnknownServerException(e) else e
        }
    }

    /** Not expired or otherwise broken, only signed by somebody this app does not know. */
    private fun unknown(chain: Array<out X509Certificate>): Boolean =
        chain.isNotEmpty() && runCatching { chain[0].checkValidity() }.isSuccess &&
            chain.none { c -> roots.any { r -> c == r || runCatching { c.verify(r.publicKey) }.isSuccess } }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw CertificateException("No client certificates")

    override fun getAcceptedIssuers(): Array<X509Certificate> = roots.toTypedArray()

    private companion object {
        fun checker(certs: List<X509Certificate>): X509TrustManager {
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                certs.forEachIndexed { i, cert -> setCertificateEntry("bcc$i", cert) }
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().single()
        }
    }
}

/**
 * Root certificate of the BCC server at [base], null = there is none or it is not the one its certificate was signed with.
 * It is fetched without checking anything (nothing else ever goes over this connection) and proves nothing by itself: only
 * the code the person types does. Before that it has to fit the server, with address and dates checked as always.
 */
fun newServerRoot(base: String, port: Int = SITE_PORT): X509Certificate? {
    val nas = runCatching { base.trim().trimEnd('/').toHttpUrl() }.getOrNull()?.takeIf { it.isHttps } ?: return null
    val open = uncheckedClient()
    val root = try {
        val url = nas.newBuilder().port(port).encodedPath(ROOT_PATH).query(null).fragment(null).username("").password("").build()
        open.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val src = r.body.source()
            if (src.request(ROOT_MAX + 1)) return null
            parseRoot(src.readByteArray())
        }
    } catch (e: java.io.IOException) {
        null
    } finally {
        open.connectionPool.evictAll()
        open.dispatcher.executorService.shutdown()
    } ?: return null
    val check = pinnedClient(ServerTrust(listOf(root)))
    return try {
        check.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
            .newCall(Request.Builder().url(nas.newBuilder().encodedPath("/").build()).build()).execute().close()
        root
    } catch (e: java.io.IOException) {
        null
    } finally {
        check.connectionPool.evictAll()
        check.dispatcher.executorService.shutdown()
    }
}

/** Only for [newServerRoot]: accepts every certificate, keeps no cookies, follows nothing. */
@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager", "BadHostnameVerifier")
private fun uncheckedClient(): OkHttpClient {
    val anybody = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(anybody), null) }
    return OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, anybody).hostnameVerifier { _, _ -> true }
        .followRedirects(false).followSslRedirects(false).callTimeout(8, TimeUnit.SECONDS).build()
}
