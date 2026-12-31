package de.bccfamilie.store

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.net.ssl.SSLException

/** Something the store is doing with an app right now. */
sealed interface Job {
    data class Downloading(val progress: Float) : Job
    data object Installing : Job
    /** Android wants the person to confirm; [confirm] opens that dialog again. */
    data class Confirm(val confirm: Intent) : Job
}

/**
 * Installs and updates apps: download over the trusted connection -> check SHA-256 and package name ->
 * Android's PackageInstaller (a session). Apps the store installed can later be updated without asking (Android 12+).
 */
object Installer {
    const val EXTRA_ID = "id"
    const val EXTRA_NAME = "name"
    const val EXTRA_FILE = "file"

    val jobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    /** Short texts for the snackbar. */
    val events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Bumps when apps were installed or removed (the screen reloads what is installed). */
    val changed = MutableStateFlow(0)
    @Volatile var visible = false
    /** Downloads belong to the store, not to its page: turning the phone builds the page anew and ended them without a word. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun set(id: String, j: Job?) = jobs.update { if (j == null) it - id else it + (id to j) }
    fun bump() = changed.update { it + 1 }

    fun canInstall(c: Context) = c.packageManager.canRequestPackageInstalls()

    fun allowInstallsIntent(c: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))

    /** Download + start the installation. false = did not start (error text went to [events] unless [quiet]). */
    suspend fun install(c: Context, app: StoreApp, quiet: Boolean = false): Boolean {
        if (jobs.value.containsKey(app.id)) return false
        set(app.id, Job.Downloading(0f))
        return try {
            val f = download(c, app) { set(app.id, Job.Downloading(it)) }
            if (!quiet && systemInstaller()) {
                set(app.id, null)
                viaSystemInstaller(c, f)
            } else {
                set(app.id, Job.Installing)
                withContext(Dispatchers.IO) { commit(c, app, f) }
            }
            true
        } catch (e: CancellationException) {
            set(app.id, null)
            throw e
        } catch (e: Exception) {
            set(app.id, null)
            File(dir(c), "${app.id}-${app.code}.apk").delete()        // half a file only takes space
            if (!quiet) events.tryEmit(errorText(e))
            false
        }
    }

    private fun dir(c: Context) = File(c.cacheDir, "apk").apply { mkdirs() }

    /** Leftovers of earlier runs (a file handed to the phone's own installer is kept for a while). */
    fun cleanup(c: Context) {
        val old = System.currentTimeMillis() - 60 * 60 * 1000L
        if (jobs.value.isEmpty()) dir(c).listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
    }

    /**
     * Xiaomi/Redmi/POCO (HyperOS, MIUI): their installer aborts installs that another store starts as a session
     * once Play Protect has scanned the app. Their own installer screen, opened with the file, works.
     */
    fun systemInstaller() = Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco")

    private fun viaSystemInstaller(a: Context, f: File) {
        val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", f)
        a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** A failed installation goes to the server log (journalctl -u bcc-api, "APP REPORT"), so it can be fixed. */
    fun report(text: String) {
        Thread {
            runCatching {
                val body = JSONObject().put("text", "BCC Store ${BuildConfig.VERSION_NAME} / Android ${Build.VERSION.RELEASE} / " +
                    "${Build.MANUFACTURER} ${Build.MODEL}\n$text").toString().toRequestBody("application/json".toMediaType())
                Catalog.http.newCall(Request.Builder().url("$BASE:8443/api/app/report").header("X-BCC-Request", "1").post(body).build())
                    .execute().close()
            }
        }.start()
    }

    private suspend fun download(c: Context, app: StoreApp, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val f = File(dir(c), "${app.id}-${app.code}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        Catalog.http.newCall(Request.Builder().url(BASE + app.url).build()).execute().use { r ->
            if (r.code == 404) throw IllegalStateException("Diese Version gibt es nicht mehr. Bitte oben auf Aktualisieren tippen und noch einmal versuchen.")
            if (!r.isSuccessful) throw IllegalStateException("Der Server ist gerade beschäftigt. Bitte gleich noch einmal versuchen.")
            val total = r.body.contentLength().takeIf { it > 0 } ?: app.size.coerceAtLeast(1)
            var done = 0L
            var last = 0f
            r.body.byteStream().use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        done += n
                        val p = (done.toFloat() / total).coerceIn(0f, 1f)
                        if (p - last >= 0.01f) { last = p; progress(p) }
                    }
                }
            }
        }
        val hash = md.digest().joinToString("") { "%02x".format(it) }
        if (!hash.equals(app.sha256, ignoreCase = true)) {
            f.delete()
            throw IllegalStateException("Die heruntergeladene Datei ist beschädigt. Bitte noch einmal versuchen.")
        }
        val pkg = c.packageManager.getPackageArchiveInfo(f.path, 0)?.packageName
        if (pkg != app.pkg) {
            f.delete()
            throw IllegalStateException("Diese Datei passt nicht zu „${app.name}“ – nicht installiert.")
        }
        f
    }

    private fun commit(c: Context, app: StoreApp, f: File) {
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.pkg)
            setSize(f.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sid = pi.createSession(params)
        try {
            pi.openSession(sid).use { s ->
                f.inputStream().use { input ->
                    s.openWrite("base.apk", 0, f.length()).use { out ->
                        input.copyTo(out, 256 * 1024)
                        s.fsync(out)
                    }
                }
                val i = Intent(c, InstallReceiver::class.java)
                    .putExtra(EXTRA_ID, app.id).putExtra(EXTRA_NAME, app.name).putExtra(EXTRA_FILE, f.path)
                // mutable: Android adds the result (status, confirm dialog) to this intent
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(c, sid, i, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { pi.abandonSession(sid) }
            f.delete()
            throw e
        }
    }

    fun open(c: Context, pkg: String): Boolean {
        val i = c.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    /** Android asks itself whether the app should really be removed. */
    fun uninstall(c: Context, pkg: String) {
        c.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The phone has no room (while loading, or Android refuses the installation): not a matter of the connection. */
    private fun phoneFull(e: Throwable) = generateSequence(e) { it.cause }.take(8).any { t ->
        listOf("ENOSPC", "No space left", "not enough space").any { t.message?.contains(it, ignoreCase = true) == true }
    }

    fun errorText(e: Throwable): String = when (e) {
        is IOException if phoneFull(e) -> "Nicht genug Speicher auf dem Handy. Bitte etwas Platz machen und noch einmal versuchen."
        is SSLException -> "Der Server konnte nicht als BCC-Server bestätigt werden."
        is IOException -> "Server nicht erreichbar – zuhause im WLAN oder mit eingeschaltetem VPN in der BCC-App versuchen."
        is IllegalStateException -> e.message ?: "Etwas ist schiefgelaufen. Bitte noch einmal versuchen."
        else -> "Etwas ist schiefgelaufen. Bitte noch einmal versuchen."
    }
}

/** Result of an installation session (sent by Android). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val id = i.getStringExtra(Installer.EXTRA_ID) ?: return
        val name = i.getStringExtra(Installer.EXTRA_NAME) ?: id
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
            if (confirm == null) { Installer.set(id, null); return }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            Installer.set(id, Job.Confirm(confirm))
            if (Installer.visible) runCatching { c.startActivity(confirm) }.onFailure { Notify.confirm(c, id, name, confirm) }
            else Notify.confirm(c, id, name, confirm)
            return
        }
        Installer.set(id, null)
        i.getStringExtra(Installer.EXTRA_FILE)?.let { java.io.File(it).delete() }
        Notify.cancel(c, id)
        Installer.bump()
        if (status != PackageInstaller.STATUS_SUCCESS)
            Installer.report("install $id: status $status – ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Installer.events.tryEmit("„$name“ ist installiert.")
            PackageInstaller.STATUS_FAILURE_ABORTED -> Installer.events.tryEmit("Abgebrochen.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> Installer.events.tryEmit("Nicht genug Speicher auf dem Handy für „$name“.")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                Installer.events.tryEmit("„$name“ passt nicht zur installierten Version. Bitte die alte App zuerst deinstallieren.")
            else -> Installer.events.tryEmit("„$name“ konnte nicht installiert werden.")
        }
    }
}
