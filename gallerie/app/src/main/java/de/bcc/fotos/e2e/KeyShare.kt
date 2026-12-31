// Kopie aus bcc-platform/android (net.bcc.app/KeyShare.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle

/**
 * BCC apps on the same phone (BCC-App, BCC Gallerie, BCC Kalender) share the person's BCC key, so it is unlocked once per phone:
 * an app without the key asks the others before it shows pairing. Only apps signed with the same BCC key get an
 * answer (signature permission + own check), and only for the person logged in there. The same file is in the gallery
 * (and in the calendar app).
 */
object KeyShare {
    const val PERMISSION = "de.bccfamilie.permission.BCC_KEY"
    val APPS = listOf("de.bccfamilie.app", "de.bccfamilie.fotos", "de.bccfamilie.kalender")

    fun sameSigner(c: Context, pkg: String): Boolean = try {
        c.packageManager.checkSignatures(c.packageName, pkg) == PackageManager.SIGNATURE_MATCH
    } catch (e: Exception) { false }

    /** The master key of [person] from another BCC app on this phone, or null. */
    fun fromOtherApps(c: Context, person: String): ByteArray? {
        for (pkg in APPS) {
            if (pkg == c.packageName || !sameSigner(c, pkg)) continue
            val mk = try {
                c.contentResolver.call(Uri.parse("content://$pkg.bcckey"), "mk", person, null)?.getByteArray("mk")
            } catch (e: Exception) { null }       // not installed, older version without sharing
            if (mk != null) return mk
        }
        return null
    }
}

/** Answers [KeyShare.fromOtherApps] of the other BCC apps. */
class KeyShareProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val c = context ?: return null
        val caller = callingPackage ?: return null
        // call() is not covered by android:permission -> check here
        if (method != "mk" || arg == null || caller == c.packageName || caller !in KeyShare.APPS ||
            c.checkCallingPermission(KeyShare.PERMISSION) != PackageManager.PERMISSION_GRANTED || !KeyShare.sameSigner(c, caller)) return null
        val prefs = de.bcc.fotos.data.Prefs(c)
        if (prefs.token == null || prefs.user != arg) return null    // nobody or another person logged in here
        val mk = Vault.get(c, "mk") ?: return null
        return Bundle().apply { putByteArray("mk", mk) }
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
