package net.bcc.app

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/**
 * Verwaltung (admin website) inside the app. The website itself (HTML, JS, CSS, fonts) is built into the
 * app (assets/admin) – only the API calls (/api/...) go over the network.
 *
 * - Talks to the server directly by IP (no DNS setup on the phone needed).
 * - Trusts ONLY the root certificates of ServerTrust (the built-in one and a server confirmed with its code).
 *   The WebView itself does not know them, so every TLS error is checked here: the server's
 *   chain is verified against them, and only an identical certificate is accepted.
 */
class AdminActivity : Activity() {

    companion object {
        val HOST: String get() = Server.host
        val HOME: String get() = "https://$HOST:8444/"
        private const val FILE_REQUEST = 1
        private val NAME_MAP get() = mapOf(
            "bcc.home.arpa" to "https://$HOST",
            "nas.bcc.home.arpa" to "https://$HOST:8443",
            "admin.bcc.home.arpa" to "https://$HOST:8444",
        )
    }

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val verified = HashSet<String>()   // SHA-256 of certificates already checked

    private val sslContext: SSLContext get() = ServerTrust.context(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Session cookies end when the app is started fresh -> the Verwaltung asks for the password again
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            if (savedInstanceState == null) removeSessionCookies(null)
        }

        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(false)
            userAgentString = "$userAgentString BCCApp/${BuildConfigCompat.versionName(this@AdminActivity)}"
        }
        web.webViewClient = Client()
        web.webChromeClient = Chrome()
        web.setDownloadListener { url, _, contentDisposition, mimeType, _ -> download(url, contentDisposition, mimeType) }

        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(HOME)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ------------------------------------------------------------------ navigation + TLS
    private inner class Client : WebViewClient() {

        /** Website files come from the app itself; only /api/... goes to the server. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val u = request.url
            if (u.host != HOST || u.port != 8444 || request.method != "GET") return null
            val path = u.path ?: "/"
            if (path.startsWith("/api/")) return null
            val file = path.trimStart('/').ifEmpty { "index.html" }
            val name = if (file.contains('.') && assetExists("admin/$file")) file else "index.html"
            val mime = when (name.substringAfterLast('.')) {
                "html" -> "text/html"; "js" -> "text/javascript"; "css" -> "text/css"; "svg" -> "image/svg+xml"
                "woff2" -> "font/woff2"; "woff" -> "font/woff"; "png" -> "image/png"; "json" -> "application/json"
                else -> "application/octet-stream"
            }
            return WebResourceResponse(mime, "utf-8", assets.open("admin/$name"))
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            val host = uri.host ?: return false
            NAME_MAP[host]?.let { base ->
                // links like https://nas.bcc.home.arpa/... -> same page by IP
                view.loadUrl(base + (uri.encodedPath ?: "/") + (uri.encodedQuery?.let { "?$it" } ?: ""))
                return true
            }
            if (host == HOST) return false
            // everything else (external links) opens in the normal browser
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val uri = Uri.parse(error.url)
            val leaf = error.certificate.x509Certificate
            if (uri.host != HOST || leaf == null) {
                handler.cancel(); return
            }
            val fp = sha256(leaf.encoded)
            if (fp in verified) {
                handler.proceed(); return
            }
            val port = if (uri.port > 0) uri.port else 443
            thread {
                val ok = serverPresents(port, leaf)
                runOnUiThread {
                    if (ok) {
                        verified += fp
                        handler.proceed()
                    } else {
                        handler.cancel()
                        showMessage("Sicherheitswarnung", "Der Server hat sich nicht mit dem BCC-Zertifikat ausgewiesen. Verbindung abgebrochen.")
                    }
                }
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                showMessage("Server nicht erreichbar",
                    "Bist du im Heim-WLAN oder ist das FRITZ!Box-VPN eingeschaltet?")
            }
        }
    }

    /** Connect ourselves with the TLS context of the app (see ServerTrust) and compare the certificate. */
    private fun serverPresents(port: Int, expected: X509Certificate): Boolean = try {
        (sslContext.socketFactory.createSocket(HOST, port) as SSLSocket).use { s ->
            s.soTimeout = 8000
            s.startHandshake()   // throws if the chain does not lead to a trusted root
            val leaf = s.session.peerCertificates.firstOrNull() as? X509Certificate
            leaf != null && leaf.encoded.contentEquals(expected.encoded)
        }
    } catch (e: Exception) {
        false
    }

    private fun assetExists(path: String) = try { assets.open(path).close(); true } catch (e: Exception) { false }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun showMessage(title: String, text: String) {
        val html = """
            <html><head><meta name="viewport" content="width=device-width, initial-scale=1">
            <style>body{font-family:sans-serif;padding:32px 20px;text-align:center;color:#484653;background:#f8f7fd}
            h2{color:#22202b}a{display:inline-block;margin-top:18px;padding:12px 22px;border-radius:12px;color:#fff;
            background:#6231dd;text-decoration:none;font-weight:600}
            @media(prefers-color-scheme:dark){body{background:#16131e;color:#c4c3cb}h2{color:#eae9ee}a{background:#cdbbff;color:#2b0d77}}</style></head>
            <body><h2>$title</h2><p>$text</p><a href="$HOME">Erneut versuchen</a></body></html>
        """.trimIndent()
        web.loadDataWithBaseURL(HOME, html, "text/html", "utf-8", null)
    }

    // ------------------------------------------------------------------ uploads
    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = callback
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
            }
            return try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent.createChooser(intent, "Dateien auswählen"), FILE_REQUEST)
                true
            } catch (e: Exception) {
                fileCallback = null
                false
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_REQUEST) return
        val uris: Array<Uri>? = if (resultCode != RESULT_OK || data == null) null else {
            val clip = data.clipData
            when {
                clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                data.data != null -> arrayOf(data.data!!)
                else -> null
            }
        }
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    // ------------------------------------------------------------------ downloads
    private fun download(url: String, contentDisposition: String?, mimeType: String?) {
        if (!url.startsWith("https://$HOST")) {
            Toast.makeText(this, "Dieser Download ist in der App nicht möglich.", Toast.LENGTH_LONG).show()
            return
        }
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        Toast.makeText(this, "Lade „$name“ herunter …", Toast.LENGTH_SHORT).show()
        val cookie = CookieManager.getInstance().getCookie(url)
        thread {
            val result = try {
                val conn = URL(url).openConnection() as HttpsURLConnection
                conn.sslSocketFactory = sslContext.socketFactory
                conn.connectTimeout = 10000
                conn.readTimeout = 60000
                if (cookie != null) conn.setRequestProperty("Cookie", cookie)
                if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IllegalStateException("HTTP ${conn.responseCode}")
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType ?: conn.contentType ?: "application/octet-stream")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val target = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Speichern nicht möglich")
                conn.inputStream.use { input ->
                    contentResolver.openOutputStream(target)!!.use { out -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(target, values, null, null)
                "„$name“ gespeichert (Downloads)"
            } catch (e: Exception) {
                "Download fehlgeschlagen: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, result, Toast.LENGTH_LONG).show() }
        }
    }
}

/** versionName without BuildConfig (kept simple, no extra build features). */
object BuildConfigCompat {
    fun versionName(a: Activity): String = try {
        a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "1"
    } catch (e: Exception) {
        "1"
    }
}
