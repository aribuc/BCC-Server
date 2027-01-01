package net.bcc.app

import android.app.Application
import android.content.Context

/**
 * Address of the own BCC server. The server takes whatever address the router gives it, so the app does not
 * hard-code it: it is entered on the login screen and kept.
 * Read before any screen, job or VPN starts (BccApplication).
 */
object Server {
    const val FIRST = "192.168.178.89"
    private const val KEY = "server_host"
    private val VALID = Regex("^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$")

    @Volatile var host: String = ""                 // empty: not connected to a server yet
        internal set

    fun init(c: Context) {
        val p = c.getSharedPreferences("server", Context.MODE_PRIVATE)
        if (!p.contains(KEY)) {
            val app = c.packageManager.getPackageInfo(c.packageName, 0)
            p.edit().putString(KEY, first(app.firstInstallTime, app.lastUpdateTime)).apply()
        }
        host = p.getString(KEY, null)?.takeIf { valid(it) } ?: ""
    }

    /** What a phone without a saved address starts with. An app that was updated is from before the address was asked for: it stays with
     *  the first server. A new one has none until its person scans the QR code or types the address. */
    fun first(installed: Long, updated: Long) = if (updated > installed) FIRST else ""

    fun valid(h: String) = VALID.matches(h.trim())

    fun set(c: Context, h: String) {
        val v = h.trim().removePrefix("https://").removePrefix("http://").trimEnd('/').substringBefore(':')
        require(valid(v)) { "The address of the server is not valid" }
        c.getSharedPreferences("server", Context.MODE_PRIVATE).edit().putString(KEY, v).apply()
        host = v
    }

    private fun ipv4(h: String): List<Int>? =
        h.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull() ?: return null }?.takeIf { p -> p.all { it in 0..255 } }

    /** Home network the server is in (its /24, like every FRITZ!Box network). */
    val homeNet: String get() = ipv4(host)?.let { "${it[0]}.${it[1]}.${it[2]}.0/24" } ?: "192.168.178.0/24"

    /** The router (x.x.x.1 of the home network) - DNS fallback when the server sleeps. */
    val router: String get() = ipv4(host)?.let { "${it[0]}.${it[1]}.${it[2]}.1" } ?: "192.168.178.1"
}

class BccApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Server.init(this)
    }
}
