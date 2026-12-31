package net.bcc.app

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import java.net.URL

/** Small client for the BCC NAS API (sync endpoints), authenticated with a Bearer token. */
class Api(private val c: Context, private val token: String?) {

    companion object {
        val BASE: String get() = "https://${MainActivity.HOST}:8443"
    }

    /** Server answered with an error (status + German message from the server). */
    class HttpError(val code: Int, message: String) : IOException(message)

    private fun open(method: String, path: String, query: Map<String, Any?> = emptyMap()): HttpsURLConnection {
        val qs = query.entries.filter { it.value != null }
            .joinToString("&") { "${it.key}=${URLEncoder.encode(it.value.toString(), "UTF-8").replace("+", "%20")}" }
        val conn = URL(BASE + path + (if (qs.isEmpty()) "" else "?$qs")).openConnection() as HttpsURLConnection
        conn.sslSocketFactory = ServerTrust.context(c).socketFactory
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("X-BCC-Request", "1")
        conn.setRequestProperty("User-Agent", userAgent(c))
        // no X-BCC-Background: every sync keeps the 30-day login alive
        token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
        return conn
    }

    private fun result(conn: HttpsURLConnection): JSONObject {
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val detail = try { JSONObject(text).optString("detail") } catch (e: Exception) { "" }
            throw HttpError(code, detail.ifBlank { "Fehler $code" })
        }
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    fun getJson(path: String, query: Map<String, Any?> = emptyMap()): JSONObject = result(open("GET", path, query))

    fun postJson(path: String, body: JSONObject): JSONObject {
        val conn = open("POST", path)
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        return result(conn)
    }
}
