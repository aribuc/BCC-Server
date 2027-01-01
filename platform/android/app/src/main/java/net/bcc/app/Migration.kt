package net.bcc.app

import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Move of the app to a new package name.
 *
 * Why: from 2027 Android only installs apps whose package name is registered with Google (developer verification).
 * The free "limited distribution" account only registers names that were never used before - net.bcc.app was,
 * so the app moves to [NEW].
 *
 * How: both apps are signed with the same key. The old app (from the "bridge" version on) offers its settings
 * through [MigrationProvider], which only an app with our signature may open. The new app reads them once on its
 * first start, then tells the old app to stop ("retire"); the old app then only shows "moved" and can be removed.
 * Android does not pass on permissions, the VPN permission and the access to backup folders - the new app asks
 * for those once on its welcome page.
 */
object Migration {
    const val OLD = "net.bcc.app"
    const val NEW = "de.bccfamilie.app"
    private const val PREFS = "migration"
    /** Settings files that move along (not: crash reports, this file). */
    private val MOVED = listOf("sync", "alerts", "homevpn", "ui")

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun uri(path: String) = Uri.parse("content://$OLD.migrate/$path")

    fun isOld(c: Context) = c.packageName == OLD
    fun installed(c: Context, pkg: String) = try { c.packageManager.getPackageInfo(pkg, 0); true } catch (e: PackageManager.NameNotFoundException) { false }

    fun openNew(c: Context) {
        c.packageManager.getLaunchIntentForPackage(NEW)?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** App info of the old app ("Deinstallieren" is there) - needs no extra permission, unlike uninstalling directly. */
    fun uninstallOld(c: Context) {
        try {
            c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$OLD")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- old app (bridge)
    fun retired(c: Context) = p(c).getBoolean("retired", false)

    /** Old app: "moved" page instead of the app - only while the new app is there (otherwise this app works normally again). */
    fun showMoved(c: Context): Boolean {
        if (!isOld(c) || !retired(c)) return false
        if (installed(c, NEW)) return true
        p(c).edit().putBoolean("retired", false).apply()
        return false
    }

    /** Old app: the new app is installed but was not opened yet (it takes over on its first start). */
    fun newAppWaiting(c: Context) = isOld(c) && !retired(c) && installed(c, NEW)

    /** Server log: this phone has the bridge version (must be true for every phone before the new app is published). Once. */
    fun reportBridge(c: Context) {
        if (!isOld(c) || p(c).getBoolean("bridge_reported", false)) return
        val s = SyncPrefs(c)
        Reports.info(c, "MIGRATION bridge installed (user ${s.user ?: "-"}, device ${s.device})") {
            p(c).edit().putBoolean("bridge_reported", true).apply()
        }
    }

    /** Settings of this app as JSON, with their types. */
    fun exportPrefs(c: Context): String {
        val out = JSONObject()
        for (name in MOVED) {
            val o = JSONObject()
            c.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k, v) ->
                when (v) {
                    is String -> o.put(k, JSONArray().put("s").put(v))
                    is Boolean -> o.put(k, JSONArray().put("b").put(v))
                    is Int -> o.put(k, JSONArray().put("i").put(v))
                    is Long -> o.put(k, JSONArray().put("l").put(v))
                    is Float -> o.put(k, JSONArray().put("f").put(v.toDouble()))
                    is Set<*> -> o.put(k, JSONArray().put("set").put(JSONArray(v.map { it.toString() })))
                }
            }
            out.put(name, o)
        }
        return out.toString()
    }

    /**
     * Called by the new app after it took everything over: stop all work here, the new app does it now.
     * No server logout - the logins moved to the new app and stay valid.
     */
    fun retire(c: Context) {
        p(c).edit().putBoolean("retired", true).commit()
        c.getSharedPreferences("alerts", Context.MODE_PRIVATE).edit().clear().commit()
        c.getSharedPreferences("sync", Context.MODE_PRIVATE).edit().remove("token").commit()
        SyncJob.cancelAll(c)
        HomeVpn.remove(c)
        try { c.stopService(Intent(c, AlertService::class.java)) } catch (e: Exception) { }
        try { c.getSystemService(NotificationManager::class.java).cancelAll() } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- new app
    /** New app, first start, old app still there, not logged in yet: take everything over. */
    fun needsImport(c: Context) = !isOld(c) && !p(c).getBoolean("done", false) && SyncPrefs(c).token == null && installed(c, OLD)

    /** The welcome page (permissions, remove the old app) is shown until "Fertig". */
    fun showWelcome(c: Context) = needsImport(c) || (!isOld(c) && p(c).getBoolean("welcome", false))
    fun finishWelcome(c: Context) = p(c).edit().putBoolean("welcome", false).apply()

    /** What was taken over ("" = nothing, the user logs in again). */
    fun summary(c: Context): String = p(c).getString("summary", "") ?: ""
    /** The hand-over did not work (old app without the bridge version, or an error). */
    fun failed(c: Context) = p(c).getBoolean("failed", false)

    /** Takes over login, backup settings, photo list, server messages and VPN from the old app. Runs once (background thread). */
    @Synchronized
    fun import(c: Context) {
        if (p(c).getBoolean("done", false)) return          // a second page (activity recreated) waits here and finds it done
        var summary = ""
        var failed = false
        try {
            val cr = c.contentResolver
            val prefs = cr.call(uri(""), "export", null, null)?.getString("prefs")
                ?: throw IllegalStateException("old app without the function for moving")
            // the photo list first (can be large, comes as a cursor), the login last
            var photos = 0
            cr.query(uri("photos"), null, null, null, null)?.use { cur ->
                val db = PhotoDb(c).writableDatabase
                db.beginTransaction()
                try {
                    while (cur.moveToNext()) {
                        db.execSQL("INSERT OR REPLACE INTO photos (id, path, size) VALUES (?, ?, ?)", arrayOf(cur.getLong(0), cur.getString(1), cur.getLong(2)))
                        photos++
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            importPrefs(c, prefs)
            try { cr.call(uri(""), "retire", null, null) } catch (e: Exception) { Reports.send(c, "Migration.retire", e) }
            val s = SyncPrefs(c)
            summary = listOfNotNull(
                s.user?.let { "sign-in as $it" },
                if (s.photos) "Photo backup ($photos photos known)" else null,
                s.folders.size.takeIf { it > 0 }?.let { if (it == 1) "1 backup folder" else "$it backup folders" },
                if (Alerts.enabled(c)) "Server messages" else null,
                if (HomeVpn.configured(c)) "Unterwegs-Zugang (VPN)" else null,
            ).joinToString(", ")
            Reports.info(c, "MIGRATION taken over: ${summary.ifEmpty { "nothing (not signed in)" }}")
        } catch (e: Exception) {
            failed = true
            Reports.send(c, "Migration.import", e)
        } finally {
            p(c).edit().putBoolean("done", true).putBoolean("welcome", true).putString("summary", summary).putBoolean("failed", failed).commit()
        }
    }

    private fun importPrefs(c: Context, json: String) {
        if (Server.host.isEmpty()) Server.set(c, Server.FIRST)    // the old app only knew this server
        val all = JSONObject(json)
        for (name in MOVED.sortedBy { it == "sync" }) {          // "sync" (the login) last
            val src = all.optJSONObject(name) ?: continue
            val e = c.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
            src.keys().forEach { k ->
                val a = src.getJSONArray(k)
                when (a.getString(0)) {
                    "s" -> e.putString(k, a.getString(1))
                    "b" -> e.putBoolean(k, a.getBoolean(1))
                    "i" -> e.putInt(k, a.getInt(1))
                    "l" -> e.putLong(k, a.getLong(1))
                    "f" -> e.putFloat(k, a.getDouble(1).toFloat())
                    "set" -> a.getJSONArray(1).let { s -> e.putStringSet(k, (0 until s.length()).map { s.getString(it) }.toSet()) }
                }
            }
            e.commit()
        }
    }
}

/**
 * Hand-over point of the old app. Only the new app with our signature gets in:
 * Android checks the signature permission, and the code checks package name and signature once more.
 */
class MigrationProvider : ContentProvider() {
    override fun onCreate() = true

    private fun check() {
        val c = context ?: throw SecurityException("no context")
        val caller = callingPackage
        val ok = c.packageName == Migration.OLD && caller == Migration.NEW &&
            c.packageManager.checkSignatures(c.packageName, Migration.NEW) == PackageManager.SIGNATURE_MATCH
        if (!ok) throw SecurityException("Moving is only for the new BCC app")
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        check()
        val c = context!!
        return when (method) {
            "export" -> Bundle().apply { putString("prefs", Migration.exportPrefs(c)) }
            "retire" -> { Migration.retire(c); Bundle() }
            else -> null
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        check()
        if (uri.lastPathSegment != "photos") return null
        return PhotoDb(context!!).readableDatabase.rawQuery("SELECT id, path, size FROM photos", null)
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
