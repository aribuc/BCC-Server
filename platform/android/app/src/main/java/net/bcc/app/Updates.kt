@file:kotlin.OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * App updates from the own server: https://192.168.178.89/updates/android.json
 * {"versionCode": 123, "versionName": "1.0.123", "sha256": "...", "url": "/bcc.apk", "notes": "Was ist neu", "popupFrom": 120}
 * The popup only comes when popupFrom is newer than the installed app: small changes ("minor") wait for the next real update.
 * The APK is downloaded over the trusted connection, its SHA-256 is checked, then Android's installer is opened.
 * Downloaded files are removed on the next start (no leftovers).
 */
object AppUpdate {
    private val BASE: String get() = "https://${MainActivity.HOST}"
    data class Info(val code: Long, val name: String, val sha256: String, val url: String, val notes: String = "")

    private fun dir(c: Context) = File(c.cacheDir, "updates")

    /** Remove downloaded installers and old "open with" copies. */
    fun cleanup(c: Context) {
        dir(c).listFiles()?.forEach { it.delete() }
        File(c.cacheDir, "open").listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3600_000 }?.forEach { it.delete() }
    }

    fun ownCode(c: Context): Long = try {
        val p = c.packageManager.getPackageInfo(c.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    } catch (e: Exception) { 0 }

    /** With the BCC Store installed, the store does the updates - the app does not ask itself. */
    fun storeInstalled(c: Context): Boolean = try { c.packageManager.getPackageInfo(STORE, 0); true } catch (e: Exception) { false }
    private const val STORE = "de.bccfamilie.store"

    suspend fun check(c: Context, api: NasApi): Info? = withContext(Dispatchers.IO) {
        if (storeInstalled(c)) return@withContext null
        try {
            api.client.newCall(Request.Builder().url("$BASE/updates/android.json").build()).execute().use { r ->
                if (!r.isSuccessful) return@withContext null
                val o = JSONObject(r.body!!.string())
                val info = Info(o.getLong("versionCode"), o.optString("versionName"), o.getString("sha256"), o.optString("url", "/bcc.apk"),
                    o.optString("notes"))
                val popupFrom = o.optLong("popupFrom", info.code)
                if (info.code > ownCode(c) && popupFrom > ownCode(c)) info else null
            }
        } catch (e: Exception) { null }
    }

    suspend fun download(c: Context, api: NasApi, info: Info, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val d = dir(c).apply { mkdirs() }
        val f = File(d, "bcc-${info.code}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        api.client.newCall(Request.Builder().url(BASE + info.url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Download fehlgeschlagen (${r.code})")
            val total = r.body!!.contentLength().coerceAtLeast(1)
            var done = 0L
            r.body!!.byteStream().use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n)
                        done += n; progress(done.toFloat() / total)
                    }
                }
            }
        }
        val hash = md.digest().joinToString("") { "%02x".format(it) }
        if (!hash.equals(info.sha256, ignoreCase = true)) { f.delete(); throw IllegalStateException("Prüfsumme falsch – Update verworfen") }
        f
    }

    /** Package name inside a downloaded APK (differs from ours when the app moved to its new name). */
    fun packageOf(c: Context, f: File): String? = try { c.packageManager.getPackageArchiveInfo(f.path, 0)?.packageName } catch (e: Exception) { null }

    /** Opens Android's installer (asks once for "install unknown apps" permission). */
    fun install(c: Context, f: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", f)
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}

/** Popup at app start when a newer version is on the server. */
@Composable
fun UpdateDialog(api: NasApi) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<AppUpdate.Info?>(null) }
    var progress by remember { mutableFloatStateOf(-1f) }
    var error by remember { mutableStateOf<String?>(null) }
    var file by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(Unit) {
        AppUpdate.cleanup(c)
        info = AppUpdate.check(c, api)
    }
    val i = info ?: return
    // the app moved to a new package name: the update installs as a new app, which takes everything over from this one
    val moving = remember(file) { file?.let { AppUpdate.packageOf(c, it).let { p -> p != null && p != c.packageName } } ?: false }
    AlertDialog(
        onDismissRequest = { if (progress < 0) info = null },
        title = { Text(if (moving) "Die BCC-App zieht um" else "Update verfügbar") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(when {
                    moving -> "Heruntergeladen und geprüft. Die neue BCC-App wird als eigene App installiert. Tippe danach auf „Öffnen“ – " +
                        "sie übernimmt Anmeldung, Backup, Server-Nachrichten und VPN von selbst. Diese alte App kannst du danach entfernen."
                    file != null -> "Heruntergeladen und geprüft. Jetzt installieren – die App startet danach neu."
                    else -> "Version ${i.name} ist da. Jetzt herunterladen und installieren? Deine Daten und Einstellungen bleiben erhalten."
                })
                if (file == null && i.notes.isNotBlank()) {
                    Text("Was ist neu", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                    Text(i.notes, style = MaterialTheme.typography.bodyMedium)
                }
                if (progress >= 0 && file == null) LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                error?.let { Text(it, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(enabled = progress < 0 || file != null, onClick = {
                val f = file
                if (f != null) { AppUpdate.install(c, f); return@TextButton }
                progress = 0f; error = null
                scope.launch {
                    try {
                        val dl = AppUpdate.download(c, api, i) { progress = it }
                        file = dl
                        AppUpdate.install(c, dl)
                    } catch (e: Exception) { error = e.message; progress = -1f }
                }
            }) { Text(if (moving) "Neue App installieren" else if (file != null) "Installieren" else "Aktualisieren") }
        },
        dismissButton = { if (progress < 0) TextButton(onClick = { info = null }) { Text("Später") } },
    )
}
