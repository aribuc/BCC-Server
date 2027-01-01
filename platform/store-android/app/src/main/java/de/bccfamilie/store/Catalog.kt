package de.bccfamilie.store

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The BCC server. Only reachable at home or with the VPN of the BCC app; trusted certificates: ServerTrust. */
val BASE: String get() = "https://${Server.host}"   // changeable when the server is not reachable
const val SELF = "store"

/** One app in the store, as published on the server. */
data class StoreApp(
    val id: String,
    val name: String,
    val pkg: String,
    val oldPkgs: List<String>,
    val version: String,
    val code: Long,
    val sha256: String,
    val size: Long,
    val url: String,
    val notes: String,
    val minor: Boolean,
    val popupFrom: Long,
    val published: Long,
) {
    val about: String get() = ABOUT[id] ?: ""
    val self: Boolean get() = id == SELF
}

/** What is installed on this phone (pkg can be an old package name, e.g. net.bcc.app). */
data class Installed(val pkg: String, val code: Long, val version: String)

private val ABOUT = mapOf(
    "bcc" to "Phone backup, photo sync, your files on the server and the VPN for when you are out.",
    "fotos" to "Photos from the server and from this phone in one place – with search, albums and backup in the background.",
    "kalender" to "The calendar of the family: add events, share them and be reminded.",
    SELF to "Installs and updates the apps of the family directly from the BCC server.",
)

object Catalog {
    lateinit var app: Context   // set in App.onCreate
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder().sslSocketFactory(ServerTrust.context(app).socketFactory, ServerTrust.manager(app))
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    // own apps are always de.bccfamilie.<id> (the server only signs that name), so the id gives the package
    private val ID = Regex("^[a-z][a-z0-9]{1,30}$")

    private fun json(path: String): JSONObject? {
        check(Server.host.isNotEmpty()) { "Scan the QR code of the server or enter its address." }
        val req = Request.Builder().url(BASE + path).header("Cache-Control", "no-cache").build()
        http.newCall(req).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return JSONObject(r.body.string())
        }
    }

    /** Downloads must come from the same server (a relative path), never from somewhere else. */
    private fun local(url: String) = url.startsWith("/") && !url.startsWith("//") && !url.contains("..")

    suspend fun load(): List<StoreApp> = withContext(Dispatchers.IO) {
        val out = mutableListOf<StoreApp>()
        json("/updates/android.json")?.let { o ->
            val code = o.getLong("versionCode")
            val url = o.optString("url", "/bcc.apk")
            if (local(url)) out += StoreApp(
                "bcc", "BCC-App", "de.bccfamilie.app", listOf("net.bcc.app"), o.optString("versionName", code.toString()), code,
                o.getString("sha256"), o.optLong("size", 0), url, o.optString("notes"), o.optBoolean("minor"),
                o.optLong("popupFrom", code), o.optLong("published", 0),
            )
        }
        json("/updates/apps.json")?.optJSONArray("apps")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val id = a.optString("id")
                val m = a.optJSONObject("platforms")?.optJSONObject("android") ?: continue
                if (!ID.matches(id) || !local(m.optString("url"))) continue
                val code = m.getLong("code")
                out += StoreApp(
                    id, m.optString("name", a.optString("name", id)), "de.bccfamilie.$id", emptyList(), m.getString("version"), code,
                    m.getString("sha256"), m.optLong("size", 0), m.getString("url"), m.optString("notes"), m.optBoolean("minor"),
                    m.optLong("popupFrom", code), m.optLong("published", 0),
                )
            }
        }
        // BCC app first, the store itself last, the rest by name
        out.sortedWith(compareBy({ if (it.id == "bcc") 0 else if (it.self) 2 else 1 }, { it.name.lowercase() }))
    }

    fun installed(c: Context, app: StoreApp): Installed? {
        for (p in listOf(app.pkg) + app.oldPkgs) {
            try {
                val i = c.packageManager.getPackageInfo(p, 0)
                val code = if (Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()
                return Installed(p, code, i.versionName ?: code.toString())
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        return null
    }

    /** An update is there when the server has a newer code - or when the app still runs under its old package name. */
    fun hasUpdate(app: StoreApp, inst: Installed?): Boolean = inst != null && (app.code > inst.code || inst.pkg != app.pkg)
}
