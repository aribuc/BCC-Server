package net.bcc.app

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Background sync with the Android JobScheduler (no extra libraries):
 * every ~15 minutes, only on Wi-Fi / unmetered networks (at home or via the FRITZ!Box VPN).
 */
class SyncJob : JobService() {

    companion object {
        private const val PERIODIC = 1
        private const val NOW = 2

        /** Never crashes the app: a problem here only stops the automatic sync (and is reported). */
        fun schedule(c: Context) = try { scheduleOrThrow(c) } catch (e: Exception) { Reports.send(c, "SyncJob.schedule", e) }

        private fun scheduleOrThrow(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java)
            if (js.getPendingJob(PERIODIC) != null) return
            js.schedule(JobInfo.Builder(PERIODIC, ComponentName(c, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build())
        }

        fun runNow(c: Context) = try { runNowOrThrow(c) } catch (e: Exception) { Reports.send(c, "SyncJob.runNow", e) }

        private fun runNowOrThrow(c: Context) {
            c.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(NOW, ComponentName(c, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .build())
        }

        /** "Jetzt sichern" was tapped and still waits for the Wi-Fi (or is just running). */
        fun waiting(c: Context) = c.getSystemService(JobScheduler::class.java).getPendingJob(NOW) != null

        fun cancelAll(c: Context) = c.getSystemService(JobScheduler::class.java).cancelAll()
    }

    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "bcc-sync") {
            Syncer(applicationContext).run(System.currentTimeMillis() + 8 * 60 * 1000L)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        Syncer.stop.set(true)
        return true   // try again later
    }
}

/** Notification with progress while the phone is being backed up. */
object SyncNotify {
    private const val CHANNEL = "sync"
    private const val ID = 42
    private var lastUpdate = 0L

    private fun allowed(c: Context) = Build.VERSION.SDK_INT < 33 ||
        c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun nm(c: Context): android.app.NotificationManager {
        val nm = c.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Sicherung", android.app.NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Fortschritt von Foto-Sync und Handy-Backup" })
        }
        return nm
    }

    private fun builder(c: Context) = android.app.Notification.Builder(c, CHANNEL)
        .setContentIntent(android.app.PendingIntent.getActivity(c, 0, android.content.Intent(c, SyncActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE))
        .setColor(0xFF6231DD.toInt())

    fun progress(c: Context, title: String, done: Int, total: Int) {
        if (!allowed(c)) return
        val now = System.currentTimeMillis()
        if (now - lastUpdate < 700 && done in 1 until total) return     // not more often than needed
        lastUpdate = now
        nm(c).notify(ID, builder(c).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("BCC-Sicherung läuft")
            .setContentText("$title: ${done + 1} von $total").setProgress(total, done, false).setOngoing(true).setOnlyAlertOnce(true).build())
    }

    fun finished(c: Context, text: String) {
        if (!allowed(c)) return
        nm(c).notify(ID, builder(c).setSmallIcon(android.R.drawable.stat_sys_upload_done).setContentTitle("BCC-Sicherung fertig")
            .setContentText(text).setAutoCancel(true).setTimeoutAfter(15 * 60 * 1000L).build())
    }

    fun cancel(c: Context) = c.getSystemService(android.app.NotificationManager::class.java).cancel(ID)
}

/** May the app read the photos and videos of the phone? */
fun hasPhotoAccess(c: Context): Boolean {
    val perms = if (Build.VERSION.SDK_INT >= 33)
        listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    return perms.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}

/** One sync run: photos, then backup folders. Stops on time and continues next run. */
class Syncer(private val c: Context) {

    companion object {
        val running = AtomicBoolean(false)
        val stop = AtomicBoolean(false)
        private const val MAX_MIRROR_DELETES = 200
    }

    private val prefs = SyncPrefs(c)
    private var deadline = 0L
    private var uploaded = 0
    private fun timeUp() = stop.get() || System.currentTimeMillis() > deadline

    fun run(deadline: Long) {
        val token = prefs.token ?: return
        if (!running.compareAndSet(false, true)) return
        stop.set(false)
        this.deadline = deadline
        val api = Api(c, token)
        val notes = mutableListOf<String>()
        var ok = true
        try {
            prefs.progress = "Verbinde …"
            api.getJson("/api/sync/info")
            // encrypted on the phone before upload
            val fs = openStore()
            if (fs == null) notes += "Sicherung pausiert: BCC-Schlüssel auf diesem Handy freischalten (App öffnen → Konto → BCC-Schlüssel)."
            else {
                if (prefs.photos) notes += storePhotos(fs)
                if (!timeUp()) prefs.folders.forEach { if (!timeUp()) notes += storeBackup(fs, it) }
            }
            if (timeUp()) notes += "wird beim nächsten Mal fortgesetzt"
        } catch (e: ApiException) {
            ok = false
            if (e.code == 401) {
                if (prefs.token == token) prefs.token = null
                notes += "Anmeldung abgelaufen – bitte neu anmelden."
            } else notes += e.message ?: "Fehler ${e.code}"
        } catch (e: Api.HttpError) {
            ok = false
            if (e.code == 401) {
                if (prefs.token == token) prefs.token = null   // not a newer login made meanwhile
                notes += "Anmeldung abgelaufen – bitte neu anmelden."
            } else notes += e.message ?: "Fehler ${e.code}"
        } catch (e: IOException) {
            ok = false
            notes += "Server nicht erreichbar – im Heim-WLAN oder mit VPN wird es erneut versucht."
        } catch (e: Exception) {
            ok = false
            notes += "Fehler: ${e.message}"
        } finally {
            prefs.lastRun = System.currentTimeMillis()
            prefs.lastOk = ok
            prefs.lastResult = notes.filter { it.isNotBlank() }.joinToString("\n").ifBlank { "Alles aktuell." }
            if (uploaded > 0) SyncNotify.finished(c, "$uploaded ${if (uploaded == 1) "Datei" else "Dateien"} gesichert" + if (!ok) " – mit Fehlern" else "")
            else SyncNotify.cancel(c)
            prefs.progress = ""
            running.set(false)
        }
    }

    // ------------------------------------------------------------------ photos
    private data class Media(val id: Long, val uri: Uri, val name: String, val size: Long, val taken: Long)

    /** Camera pictures and videos (folder DCIM), newest first. */
    private fun cameraMedia(): List<Media> {
        val out = ArrayList<Media>()
        val withLocation = c.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
        for (base in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED)
            c.contentResolver.query(base, proj, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
                arrayOf("DCIM/%"), "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cur ->
                while (cur.moveToNext()) {
                    val id = cur.getLong(0)
                    var uri = ContentUris.withAppendedId(base, id)
                    if (withLocation) uri = MediaStore.setRequireOriginal(uri)   // keep GPS data in the photo
                    val takenMs = cur.getLong(3)
                    val taken = if (takenMs > 0) takenMs / 1000 else cur.getLong(4)
                    out += Media(id, uri, cur.getString(1) ?: "foto_$id.jpg", cur.getLong(2), taken)
                }
            }
        }
        return out.sortedByDescending { it.taken }
    }

    /** Id -> size of the photos and videos outside DCIM, e.g. in an album under Pictures. */
    private fun otherMedia(): Map<Long, Long> {
        val out = HashMap<Long, Long>()
        for (base in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
            (c.contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE ?", arrayOf("DCIM/%"), null) ?: throw IOException()).use { cur ->
                while (cur.moveToNext()) out[cur.getLong(0)] = cur.getLong(1)
            }
        return out
    }

    /** How many camera photos and videos are not on the NAS yet (those in the locked folder count as done); null without access. */
    fun missingPhotos(): Int? {
        if (!hasPhotoAccess(c)) return null
        val known = PhotoDb(c).use { it.all() }
        return cameraMedia().count { known[it.id]?.second != it.size }
    }

    // ------------------------------------------------------------------ encrypted store
    private fun openStore(): StoreFs? = runBlocking {
        if (BccKeys.ready() == null) {
            if (BccKeys.state.value == BccKeys.State.LOADING) withTimeoutOrNull(30_000) { BccKeys.state.first { it != BccKeys.State.LOADING } }
            else BccKeys.start(c, NasApi(c), prefs.user ?: return@runBlocking null)
        }
        BccStore.get(c)?.also { it.sync() }
    }

    private fun day(t: Long): String {
        val d = java.time.Instant.ofEpochSecond(t).atZone(java.time.ZoneId.systemDefault())
        return "%04d/%02d/%02d".format(d.year, d.monthValue, d.dayOfMonth)
    }

    /**
     * Photos -> Handy-Backup/<phone>/Fotos/YYYY/MM/DD; a photo whose content is already there is not uploaded again.
     * Photos in the locked folder ("backup-skip" of the person, sealed on the server) are never uploaded; when that list
     * cannot be read, nothing is uploaded this run (fail closed).
     */
    private fun storePhotos(fs: StoreFs): String {
        if (!hasPhotoAccess(c)) return "Fotos: Zugriff auf Fotos fehlt (in der App erlauben)."
        val db = PhotoDb(c)
        var known = db.all()
        if (known.values.any { e -> listOf(STORE, SKIPPED, ELSEWHERE).none { e.first.startsWith(it) } }) { db.clear(); known = emptyMap() }   // from the old way: checked by content now
        val space = fs.place("")?.space ?: return "Fotos: Verschlüsselung noch nicht bereit."
        val skip = try { runBlocking { fs.backupSkip() } }
            catch (e: ApiException) { if (e.code == 401) throw e; null }
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            ?: return "Fotos: Die Liste der gesperrten Fotos war nicht lesbar – zur Sicherheit wurde nichts hochgeladen."
        val media = cameraMedia()
        val todo = media.filter { photoTodo(known[it.id], it.size, skip) }
        var skipped = 0
        var done = 0
        var full = false
        var unreadable = 0
        for (m in todo) {
            if (timeUp()) break
            prefs.progress = "Fotos: ${done + 1} von ${todo.size}"
            SyncNotify.progress(c, "Fotos", done, todo.size)
            try {
                val open = phoneFile { c.contentResolver.openInputStream(m.uri) ?: throw java.io.FileNotFoundException() }
                val hashed = fs.hash(open)
                val sha = E2e.hex(hashed.first)
                if (sha in skip) {                         // in the locked folder: stays on the phone only
                    db.put(m.id, SKIPPED + sha, m.size)
                    skipped++; done++
                    continue
                }
                val fp = fs.fpOf(space, hashed.first)
                val have = existingEntry(known[m.id]?.first, fs.findByFp(space, fp, under = StoreFs.BACKUP)?.id) { fs.findByFp(space, fp)?.id }
                if (have != null && have.startsWith(ELSEWHERE)) {   // taken out of the locked folder: already in Galerie/…
                    db.put(m.id, have, m.size)
                    done++
                    continue
                }
                val id = have?.removePrefix(STORE) ?: runBlocking {
                    fs.upload("${StoreFs.BACKUP}/${prefs.device}/Fotos/${day(m.taken)}", m.name, m.taken, c.contentResolver.getType(m.uri),
                        "ph:${m.id}:${m.size}", open, taken = m.taken, replace = false, thumbs = UriThumbs(c, m.uri), hashed = hashed)
                }.also { uploaded++ }
                db.put(m.id, STORE + id, m.size)
                done++
            } catch (e: ApiException) {
                if (e.code == 507) { full = true; break }
                if (e.code == 401) throw e
            } catch (e: java.io.FileNotFoundException) {
                continue   // deleted meanwhile
            } catch (e: FileTrouble) {
                if (e.unreadable) unreadable++          // only this one: the others are saved all the same
            }
        }
        var deleted = 0
        var warn = ""
        val volumes = MediaStore.getExternalVolumeNames(c)
        // full: a photo that only moved could not be saved again
        if (prefs.deleteMirror && !timeUp() && !full && media.isNotEmpty()) {
            val present = media.map { it.id }.toHashSet()
            val all = leftPhone(known, present, otherMedia())
            val here = db.all().filterKeys { it in present }.values.mapTo(HashSet()) { it.first }
            // never mirrored: skipped photos and entries whose store row is gone (moved into the locked folder - the
            // feed only sends a tombstone - or purged); they just leave the list
            val (gone, dropped) = all.entries.partition { mirrorable(it.value.first, here) { id -> fs.node(id) != null } }
            if (dropped.isNotEmpty()) db.remove(dropped.map { it.key })
            if (gone.isNotEmpty() && !volumes.containsAll(prefs.volumes)) {
                warn = " Achtung: Die Speicherkarte fehlt – zur Sicherheit wurde auf dem NAS nichts gelöscht. " +
                    "Kommt sie nicht wieder: „Gelöschte Fotos mitlöschen“ einmal aus- und einschalten."
            } else if (gone.size > MAX_MIRROR_DELETES) {
                warn = " Achtung: ${gone.size} Fotos fehlen am Handy – zur Sicherheit wurde auf dem NAS nichts gelöscht."
            } else if (gone.isNotEmpty()) {
                try {
                    runBlocking { fs.deleteIds(gone.map { it.value.first.removePrefix(STORE) }) }    // to the trash (30 days)
                    db.remove(gone.map { it.key })
                    deleted = gone.size
                } catch (e: ApiException) {
                    if (e.code != 409) throw e
                    warn = " Achtung: ${e.message}"         // e.g. a photo went into the locked folder meanwhile
                }
            }
        }
        prefs.volumes = prefs.volumes + volumes
        val left = todo.size - done
        return buildString {
            append("Fotos: ")
            append(if (done == 0 && left == 0) "alle ${media.size} gesichert" else "$done gesichert")
            if (left > 0) append(", $left noch offen")
            if (unreadable > 0) append(" ($unreadable auf dem Handy nicht lesbar)")
            if (skipped > 0) append(", $skipped im gesperrten Ordner (nicht hochgeladen)")
            if (deleted > 0) append(", $deleted auf dem NAS in den Papierkorb")
            if (full) append(" – dein Speicher auf dem NAS ist voll!")
            append(warn)
        }
    }

    /** Backup folder -> Handy-Backup/<phone>/<folder>/...; compared with the local copy of the store (size + time). */
    private fun storeBackup(fs: StoreFs, f: SyncPrefs.Folder): String {
        val tree = Uri.parse(f.uri)
        val docs = ArrayList<Doc>()
        try {
            walk(tree, DocumentsContract.getTreeDocumentId(tree), "", docs)
        } catch (e: SecurityException) {
            return "${f.label}: kein Zugriff mehr – Ordner in der App neu hinzufügen."
        } catch (e: Exception) {          // deleted, or on a memory card that was taken out: the other folders go on
            return "${f.label}: Ordner auf dem Handy nicht gefunden – gelöscht oder Speicherkarte entfernt?"
        }
        val base = "${StoreFs.BACKUP}/${prefs.device}/${f.label}"
        val todo = docs.filter { d ->
            val n = fs.find("$base/${d.rel}")
            n == null || n.size != d.size || kotlin.math.abs(n.mtime - d.mtime) > 2
        }
        var done = 0
        var unreadable = 0
        for (d in todo) {
            if (timeUp()) break
            prefs.progress = "${f.label}: ${done + 1} von ${todo.size}"
            SyncNotify.progress(c, f.label, done, todo.size)
            try {
                val sub = d.rel.substringBeforeLast('/', "")
                runBlocking {
                    fs.upload(if (sub.isEmpty()) base else "$base/$sub", d.rel.substringAfterLast('/'), d.mtime, c.contentResolver.getType(d.uri),
                        "bk:${d.uri}:${d.size}:${d.mtime}", phoneFile { c.contentResolver.openInputStream(d.uri) ?: throw java.io.FileNotFoundException() },
                        thumbs = UriThumbs(c, d.uri))
                }
                done++
                uploaded++
            } catch (e: ApiException) {
                if (e.code == 507) return "${f.label}: $done gesichert – dein Speicher auf dem NAS ist voll!"
                if (e.code == 401) throw e
            } catch (e: java.io.FileNotFoundException) {
                continue
            } catch (e: FileTrouble) {
                if (e.unreadable) unreadable++
            }
        }
        val left = todo.size - done
        return "${f.label}: " + (if (todo.isEmpty()) "aktuell (${docs.size} Dateien)" else "$done gesichert") + (if (left > 0) ", $left noch offen" else "") +
            (if (unreadable > 0) " ($unreadable auf dem Handy nicht lesbar)" else "")
    }

    // ------------------------------------------------------------------ backup folders
    private data class Doc(val uri: Uri, val rel: String, val size: Long, val mtime: Long)

    private fun walk(tree: Uri, docId: String, prefix: String, out: MutableList<Doc>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val proj = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        (c.contentResolver.query(children, proj, null, null, null) ?: throw java.io.FileNotFoundException()).use { cur ->
            while (cur.moveToNext()) {
                val id = cur.getString(0)
                val name = cur.getString(1) ?: continue
                if (name.startsWith(".")) continue
                if (cur.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) walk(tree, id, "$prefix$name/", out)
                else out += Doc(DocumentsContract.buildDocumentUriUsingTree(tree, id), prefix + name, cur.getLong(3), cur.getLong(4) / 1000)
            }
        }
    }
}
