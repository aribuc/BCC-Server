package de.bcc.fotos

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/** Update-Info vom BCC-Server: `/updates/apps/fotos-android.json` (siehe docs/photo-api.md im BCC-Repo). */
@Serializable
data class UpdateInfo(
    val version: String = "",
    val code: Long = 0,
    val sha256: String = "",
    val url: String = "",
    val notes: String = "",
    val popupFrom: Long = 0,
)

/**
 * Updates wie bei der BCC-App: beim Start nachsehen, Hinweis zeigen, APK über die vertrauenswürdige Verbindung laden,
 * SHA-256 prüfen, Android-Installer öffnen. Geladene Dateien werden beim nächsten Start gelöscht.
 */
object AppUpdate {
    private const val MANIFEST = "/updates/apps/fotos-android.json"

    /** Startseite des Servers (Port 443) zur NAS-Adresse (Port 8443). */
    fun site(base: String): String = base.toHttpUrl().newBuilder().port(if (base.startsWith("https")) de.bcc.fotos.data.SITE_PORT else base.toHttpUrl().port)
        .encodedPath("/").build().toString().trimEnd('/')

    private fun dir(c: Context) = File(c.cacheDir, "updates")

    fun cleanup(c: Context) {
        dir(c).listFiles()?.forEach { it.delete() }
    }

    /** Mit installiertem BCC Store macht der Store die Updates - die App fragt dann nicht selbst. */
    fun storeInstalled(c: Context): Boolean = runCatching { c.packageManager.getPackageInfo("de.bccfamilie.store", 0) }.isSuccess

    suspend fun check(c: Context, http: OkHttpClient, base: String): UpdateInfo? = withContext(Dispatchers.IO) {
        if (storeInstalled(c)) return@withContext null
        runCatching {
            http.newCall(Request.Builder().url(site(base) + MANIFEST).build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val info = de.bcc.fotos.data.NasJson.decodeFromString<UpdateInfo>(r.body.string())
                val own = BuildConfig.VERSION_CODE.toLong()
                info.takeIf { it.code > own && it.popupFrom > own && it.url.startsWith("/apps/") }
            }
        }.getOrNull()
    }

    suspend fun download(c: Context, http: OkHttpClient, base: String, info: UpdateInfo, progress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val f = File(dir(c).apply { mkdirs() }, "gallerie-${info.code}.apk")
            val md = MessageDigest.getInstance("SHA-256")
            http.newCall(Request.Builder().url(site(base) + info.url).build()).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Download fehlgeschlagen (${r.code})")
                val total = r.body.contentLength().coerceAtLeast(1)
                var done = 0L
                r.body.byteStream().use { input ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            done += n
                            progress(done.toFloat() / total)
                        }
                    }
                }
            }
            val hash = md.digest().joinToString("") { "%02x".format(it) }
            if (!hash.equals(info.sha256, ignoreCase = true)) {
                f.delete()
                throw IllegalStateException("Prüfsumme falsch – Update verworfen")
            }
            f
        }

    /** Öffnet Androids Installer (fragt einmal nach „Unbekannte Apps installieren“). */
    fun install(c: Context, f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${c.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", f)
        c.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/** Hinweis beim Start, wenn auf dem Server eine neuere Version liegt. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UpdateDialog(http: OkHttpClient, base: String) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<UpdateInfo?>(null) }
    var progress by remember { mutableFloatStateOf(-1f) }
    var error by remember { mutableStateOf<String?>(null) }
    var file by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(base) {
        AppUpdate.cleanup(c)
        info = AppUpdate.check(c, http, base)
    }
    val i = info ?: return
    AlertDialog(
        onDismissRequest = { if (progress < 0) info = null },
        title = { Text(stringResource(R.string.update_title)) },
        text = {
            Column {
                Text(
                    if (file != null) stringResource(R.string.update_ready)
                    else stringResource(R.string.update_text, i.version),
                )
                if (file == null && i.notes.isNotBlank()) {
                    Text(stringResource(R.string.update_whats_new), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                    Text(i.notes, style = MaterialTheme.typography.bodyMedium)
                }
                if (progress >= 0 && file == null) {
                    LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(enabled = progress < 0 || file != null, onClick = {
                file?.let { AppUpdate.install(c, it); return@TextButton }
                progress = 0f
                error = null
                scope.launch {
                    try {
                        val dl = AppUpdate.download(c, http, base, i) { progress = it }
                        file = dl
                        AppUpdate.install(c, dl)
                    } catch (e: Exception) {
                        error = e.message
                        progress = -1f
                    }
                }
            }) { Text(stringResource(if (file != null) R.string.update_install else R.string.update_now)) }
        },
        dismissButton = { if (progress < 0) TextButton(onClick = { info = null }) { Text(stringResource(R.string.update_later)) } },
    )
}
