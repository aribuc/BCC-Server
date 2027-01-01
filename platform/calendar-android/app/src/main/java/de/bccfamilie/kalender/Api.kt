package de.bccfamilie.kalender

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** The BCC server (NAS site): only at home or with the VPN of the BCC app; trusted certificates: ServerTrust. */
val ROOT: String get() = "https://${Server.host}:8443"   // address entered at login (router decides it)
val BASE: String get() = "$ROOT/api/calendar"

class ApiError(val code: Int, message: String, val body: JSONObject? = null) : IOException(message)

/** Thrown when the server can't be reached (away from home without VPN, server asleep). */
class Offline(cause: Throwable) : IOException("The server cannot be reached – only at home or with the VPN.", cause)

object Api {
    @Volatile private var client: OkHttpClient? = null
    private fun http(c: Context): OkHttpClient = client ?: synchronized(this) {
        client ?: OkHttpClient.Builder().sslSocketFactory(ServerTrust.context(c).socketFactory, ServerTrust.manager(c)).connectTimeout(6, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()
            .also { client = it }
    }
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val UA = "BCC-Kalender/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE}; ${Build.MODEL})"

    private suspend fun call(c: Context, method: String, path: String, body: JSONObject? = null, auth: Boolean = true): JSONObject =
        withContext(Dispatchers.IO) {
            // "/api/..." = other parts of the BCC server (SRP login, BCC key), everything else = /api/calendar
            val b = Request.Builder().url((if (path.startsWith("/api/")) ROOT else BASE) + path).header("X-BCC-Request", "1").header("User-Agent", UA)
            val token = if (auth) Secure.token(c) ?: throw ApiError(401, "Not signed in.") else null
            if (token != null) b.header("Authorization", "Bearer $token")
            b.method(method, body?.toString()?.toRequestBody(JSON) ?: if (method == "GET" || method == "DELETE") null else "{}".toRequestBody(JSON))
            val resp = try { http(c).newCall(b.build()).execute() } catch (e: IOException) { throw Offline(e) }
            resp.use { r ->
                val text = try { r.body.string() } catch (e: IOException) { throw Offline(e) }      // broke off in the middle
                val o = runCatching { JSONObject(text) }.getOrNull()
                if (!r.isSuccessful) {
                    val d = o?.opt("detail")
                    val msg = when (d) {
                        is String -> d
                        is JSONObject -> d.optString("message", "Error ${r.code}")
                        else -> "Error ${r.code}"
                    }
                    if (r.code == 401 && token != null && token == Secure.token(c)) Secure.onLoggedOut(c)      // not the sign-in that came meanwhile
                    throw ApiError(r.code, msg, d as? JSONObject)
                }
                o ?: JSONObject()
            }
        }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /**
     * Login without sending the PIN (SRP, like the BCC app). Accounts without SRP data log in the old way once and
     * store their SRP verifier right after, so from then on the PIN never leaves the phone. Returns {user, token}.
     */
    suspend fun login(c: Context, name: String, pin: String): JSONObject {
        val start = try { call(c, "POST", "/api/auth/srp/start", JSONObject().put("name", name).put("app", "calendar"), auth = false) }
            catch (e: ApiError) { if (e.code == 404) JSONObject().put("mode", "legacy") else throw e }
        if (start.optString("mode") == "srp") {
            val p = withContext(Dispatchers.Default) {
                Srp.proof(name, pin, Crypto.unb64(start.getString("salt")), start.getInt("iter"), Srp.unb64(start.getString("B")))
            }
            val o = call(c, "POST", "/api/auth/srp/finish", JSONObject().put("sid", start.getString("sid")).put("A", Srp.b64(p.A))
                .put("M1", Crypto.b64(p.m1)).put("device", Secure.deviceId(c)), auth = false)
            // the server proves it knows the verifier too (protects against a fake server in between)
            if (!java.security.MessageDigest.isEqual(Crypto.unb64(o.getString("M2")), p.expectedM2())) throw ApiError(0, "The answer of the server is not valid.")
            return o
        }
        val o = call(c, "POST", "/login", JSONObject().put("name", name).put("password", pin), auth = false)
        Secure.saveLogin(c, o.getString("user"), o.getString("token"))
        try {
            val (salt, iter, v) = withContext(Dispatchers.Default) { Srp.registration(o.getString("user"), pin) }
            call(c, "POST", "/api/auth/srp/register", JSONObject().put("salt", salt).put("iter", iter).put("v", v))
        } catch (e: Exception) { }   // next login tries again
        return o
    }

    /** The BCC key endpoints (/api/keys/...), for [BccKey]. */
    fun keyApi(c: Context) = object : KeyApi {
        override suspend fun get(path: String) = call(c, "GET", path)
        override suspend fun post(path: String, body: JSONObject) = call(c, "POST", path, body)
        override suspend fun put(path: String, body: JSONObject) = call(c, "PUT", path, body)
    }

    suspend fun logout(c: Context) = call(c, "POST", "/logout")
    suspend fun me(c: Context) = call(c, "GET", "/me")
    suspend fun people(c: Context) = call(c, "GET", "/people")

    suspend fun createCalendar(c: Context, id: String, blob: String, key: String) =
        call(c, "POST", "/calendars", JSONObject().put("id", id).put("blob", blob).put("key", key))

    suspend fun updateCalendar(c: Context, id: String, blob: String) = call(c, "PUT", "/calendars/${enc(id)}", JSONObject().put("blob", blob))
    suspend fun deleteCalendar(c: Context, id: String) = call(c, "DELETE", "/calendars/${enc(id)}")
    suspend fun share(c: Context, id: String, user: String, role: String, key: String) =
        call(c, "PUT", "/calendars/${enc(id)}/members/${enc(user)}", JSONObject().put("role", role).put("key", key))
    suspend fun unshare(c: Context, id: String, user: String) = call(c, "DELETE", "/calendars/${enc(id)}/members/${enc(user)}")

    suspend fun sync(c: Context, since: Long, calendar: String? = null) =
        call(c, "GET", "/sync?since=$since" + (calendar?.let { "&calendar=" + enc(it) } ?: ""))

    suspend fun putEvent(c: Context, id: String, calendar: String, blob: String, base: Long?) = call(c, "PUT", "/events/${enc(id)}",
        JSONObject().put("calendar", calendar).put("blob", blob).apply { base?.let { put("base", it) } })

    suspend fun deleteEvent(c: Context, id: String) = call(c, "DELETE", "/events/${enc(id)}")
}
