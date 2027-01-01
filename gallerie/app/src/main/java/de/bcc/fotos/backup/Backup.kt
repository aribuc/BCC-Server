package de.bcc.fotos.backup

import android.Manifest
import android.util.Log
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import de.bcc.fotos.R
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import de.bcc.fotos.App
import de.bcc.fotos.data.ApiException
import de.bcc.fotos.data.FileDate
import de.bcc.fotos.data.FilePlace
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.PhotoApi
import de.bcc.fotos.data.Prefs
import de.bcc.fotos.data.queryLocalMedia
import de.bcc.fotos.data.queryPhoneTrash
import de.bcc.fotos.data.savedAs
import de.bcc.fotos.data.uploadDir
import de.bcc.fotos.e2e.PhotoData
import de.bcc.fotos.e2e.StoreApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

object Backup {
    const val PERIODIC = "backup"
    const val NOW = "backup-now"
    const val DONE = "done"
    const val TOTAL = "total"
    /** Only the backup that starts when the app is opened goes on as foreground work with a notification. */
    const val VISIBLE = "visible"
    private const val CHANNEL = "backup"
    private const val NOTIFICATION_ID = 4711

    fun foregroundInfo(context: Context, done: Int, total: Int): ForegroundInfo {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.backup_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            android.app.PendingIntent.getActivity(context, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE)
        }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(context.getString(R.string.backup_notification))
            .setContentText(if (total > 0) context.getString(R.string.backup_running, done, total) else context.getString(R.string.backup_checking))
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /** Automatically only with enough battery; by pressing the button ("Jetzt sichern") with a low battery too. */
    private fun constraints(prefs: Prefs, manual: Boolean = false) = Constraints.Builder()
        .setRequiredNetworkType(if (prefs.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(!manual)
        .build()

    /** Schedules the regular backup or takes it out (depending on the setting). */
    fun schedule(context: Context, prefs: Prefs) {
        val wm = WorkManager.getInstance(context)
        if (!prefs.backupEnabled || prefs.token == null) {
            wm.cancelUniqueWork(PERIODIC)
            return
        }
        val request = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS).setConstraints(constraints(prefs)).build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * When signing out: cancel every backup (scheduled and running) and wait until none is running any more (at most
     * [maxMs]). Otherwise a running backup goes on uploading with the old keys after "Dieses Gerät vergessen".
     */
    fun stopAndWait(context: Context, maxMs: Long = 15_000) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(NOW)
        wm.cancelUniqueWork(PERIODIC)
        val until = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < until) {
            val running = runCatching {
                (wm.getWorkInfosForUniqueWork(NOW).get() + wm.getWorkInfosForUniqueWork(PERIODIC).get())
                    .any { it.state == androidx.work.WorkInfo.State.RUNNING }
            }.getOrDefault(false)
            if (!running) return
            Thread.sleep(200)
        }
    }

    /**
     * Start the backup now. When the app is opened (`manual = false`), one that is already scheduled stays.
     * By pressing the button a waiting or finished backup is replaced – only one that is running stays.
     */
    fun runNow(context: Context, prefs: Prefs, manual: Boolean = false) {
        val wm = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(constraints(prefs, manual))
            .setInputData(workDataOf(VISIBLE to true)).build()
        val running = manual && runCatching {
            wm.getWorkInfosForUniqueWork(NOW).get().any { it.state == androidx.work.WorkInfo.State.RUNNING }
        }.getOrDefault(false)
        val policy = if (manual && !running) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        wm.enqueueUniqueWork(NOW, policy, request)
    }

    /** Photos/videos of the phone: separate from Android 13 on, from 14 on also "only selected", before that reading the storage. */
    private val READ: Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** What to ask for: the photos and the place they were taken at ([FilePlace]); for the person it is one question. */
    val MEDIA_PERMISSIONS: Array<String> = READ + Manifest.permission.ACCESS_MEDIA_LOCATION

    fun hasPermission(context: Context) = READ.any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private val EXIF_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

    /** Time taken (local time) as on the PC: EXIF > file name > time of change. Videos: metadata instead of EXIF. */
    fun takenLocal(context: Context, media: LocalMedia, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime {
        val exif = if (media.video) {
            media.dateTaken?.let { LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), zone) }
        } else {
            runCatching {
                context.contentResolver.openInputStream(media.uri)?.use { stream ->
                    ExifInterface(stream).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                        ?.let { LocalDateTime.parse(it.trim(), EXIF_FORMAT) }
                }
            }.getOrNull()
        }
        return exif
            ?: FileDate.fromFileName(media.name, zone)
            ?: LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(media.modified), zone)
    }

    fun sha256(context: Context, media: LocalMedia): String? = sha256(context, media.uri)

    fun sha256(context: Context, uri: Uri): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        } ?: return null
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}

/**
 * What is uploaded: phone photos with a checksum that the NAS does not have yet, without the deselected ones ([noBackup]) and
 * without those from the locked folder ([locked], "backup-skip" – otherwise a locked photo would come up again).
 */
fun backupTodo(media: List<LocalMedia>, hashes: Map<String, String>, onNas: Set<String>, noBackup: Set<String>,
               locked: Set<String>): List<LocalMedia> =
    media.filter { m -> hashes[m.hashKey]?.let { it !in onNas && it !in noBackup && it.lowercase() !in locked } == true }

/** Backs up new phone photos to `Galerie/YYYY/MM`; what the NAS already has (`/exists`) is skipped. */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private companion object {
        const val TAG = "BccBackup"
        /** So many files are checked at a time right before they are uploaded. */
        const val BLOCK = 50
        /** Pause between two photos that get their place later: the server lets a device ask 40 times a second. */
        const val PACE_MS = 100L
        /** Never the scheduled backup and the one at opening the app at the same time: both would see the same photo as new, and it would be on the NAS twice. */
        val oneAtATime = Mutex()
    }

    override suspend fun doWork(): Result = oneAtATime.withLock { backUp() }

    private suspend fun backUp(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as App
        // first load the BCC key: if the person has been switched over, the backup only works encrypted (otherwise not at all)
        runCatching { app.ensureKeys() }
        val api = app.api() ?: return@withContext Result.success()
        if (!Backup.hasPermission(app)) return@withContext Result.success()
        val visible = inputData.getBoolean(Backup.VISIBLE, false)
        /** Show the notification; if that fails (Android does not allow it at the moment), the backup simply runs silently. */
        suspend fun show(done: Int, total: Int) {
            if (visible) runCatching { setForeground(Backup.foregroundInfo(app, done, total)) }
        }
        show(0, 0)
        try {
            val media = queryLocalMedia(app)
            val cached = app.store.loadHashes().sha
            val hashes = HashMap<String, String>()
            for (m in media) {
                if (isStopped) return@withContext Result.retry()
                (cached[m.hashKey] ?: Backup.sha256(app, m))?.let { hashes[m.hashKey] = it }
            }
            // the checksums of what lies in the phone's trash stay: the app's trash joins phone and NAS copies with them
            val trashed = queryPhoneTrash(app).map { it.media }
            app.store.tidyHashes(hashes, hashes.keys + trashed.map { it.hashKey })
            // Never upload photos in the locked folder again; if the list cannot be read, rather later (IOException -> retry).
            // Read the list BEFORE and AFTER syncing with the NAS: if a photo is taken out at the same time (first moved, then
            // off the list) or locked (first onto the list, then moved), it is in one of the two lists this way or
            // already in the sync with the NAS – otherwise it would be uploaded twice.
            val lockedBefore = if (api is StoreApi) api.backupSkip() else emptySet()
            val onNas = api.exists(hashes.values.toSet())
            val locked = if (api is StoreApi) lockedBefore + api.backupSkip() else emptySet()
            val todo = backupTodo(media, hashes, onNas, app.prefs.noBackup, locked)
            Log.i(TAG, "Handy: ${media.size}, Prüfsummen: ${hashes.size}, schon auf dem NAS: ${onNas.size}, zu sichern: ${todo.size}")
            var open: Set<LocalMedia> = emptySet()
            todo.forEachIndexed { i, m ->
                if (isStopped) return@withContext Result.retry()
                setProgress(workDataOf(Backup.DONE to i, Backup.TOTAL to todo.size))
                show(i, todo.size)
                if (i % BLOCK == 0) {
                    open = notSaved(app, api, todo.subList(i, minOf(i + BLOCK, todo.size)), hashes, cached.keys, app.prefs.noBackup + locked)
                    if (isStopped) return@withContext Result.retry()
                }
                if (m !in open) return@forEachIndexed
                val taken = Backup.takenLocal(app, m)
                try {
                api.upload(
                    dir = uploadDir(taken.year, taken.monthValue),
                    name = m.name,
                    mtime = taken.atZone(ZoneId.systemDefault()).toEpochSecond(),
                    sha256 = hashes.getValue(m.hashKey),
                    size = m.size,
                    uri = m.uri,
                ) { app.contentResolver.openInputStream(m.uri) ?: throw IOException("Datei nicht lesbar") }
                } catch (e: ApiException) {
                    Log.w(TAG, "Datei abgelehnt (${e.status}): ${e.detail}")
                    // A single refused file (e.g. 400/409/413) should not stop the whole backup.
                    if (e.status == 401 || e.status == 429 || e.status == 503 || e.status == 507) throw e
                }
            }
            if (api is StoreApi) addPlaces(app, api, media + trashed, cached + hashes)
            Result.success(workDataOf(Backup.DONE to todo.size, Backup.TOTAL to todo.size))
        } catch (e: ApiException) {
            Log.w(TAG, "Sicherung: NAS-Fehler ${e.status}: ${e.detail}")
            // 429/503: again later; 401 & co.: do not repeat endlessly.
            if (e.status == 429 || e.status == 503) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Log.w(TAG, "Sicherung: Verbindung/Datei: ${e.message}")
            Result.retry()
        }
    }

    /**
     * Looks once more at files right before they are uploaded and says which of them really have to be. Their checksum may be from
     * a version of this app that read them without their place ([FilePlace]): what goes up now has another one ([hashes] is
     * corrected). And what such a version saved lies on the NAS without its place: it counts as saved, otherwise every photo
     * with a place would be there twice after a new installation.
     */
    private fun notSaved(app: App, api: PhotoApi, files: List<LocalMedia>, hashes: MutableMap<String, String>, earlier: Set<String>,
                         skip: Set<String>): Set<LocalMedia> {
        val old = HashMap<String, String>()
        val fresh = HashMap<String, String>()
        val placeless = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && FilePlace.allowed(app)) (api as? StoreApi)?.placeless().orEmpty() else emptyMap()
        for (m in files) {
            if (isStopped) return emptySet()
            if (m.hashKey in earlier) Backup.sha256(app, m)?.takeIf { it != hashes[m.hashKey] }?.let { fresh[m.hashKey] = it }
            FilePlace.oldSha(app, m)?.let { old[m.hashKey] = it }
            placeless[m.size]?.let { same ->
                val x = PhotoData.header(app, m.uri, m.video)
                if (x != null && PhotoData.place(x) != null) FilePlace.sameShot(m, x.optLong("taken"), same)?.let { old[m.hashKey] = it }
            }
        }
        hashes += fresh
        val known = skip + api.exists((fresh.values + old.values).toSet())
        val open = HashSet<LocalMedia>()
        for (m in files) {
            val sha = savedAs(hashes[m.hashKey], old[m.hashKey]) { it in known }
            if (sha == null) open += m else if (sha != hashes[m.hashKey]) { hashes[m.hashKey] = sha; fresh[m.hashKey] = sha }
        }
        app.store.addHashes(fresh)
        return open
    }

    /** Once: photos that older versions saved without their place get it from the file on the phone ([FilePlace]), as long as that is there. */
    private suspend fun addPlaces(app: App, api: StoreApi, files: List<LocalMedia>, sha: Map<String, String>) {
        if (app.prefs.placesAdded || !FilePlace.allowed(app)) return
        val missing = api.withoutPlace()
        var n = 0
        for (m in files) {
            if (isStopped) return
            val ids = sha[m.hashKey]?.let { missing[it.lowercase()] } ?: continue
            val (lat, lon) = FilePlace.of(app, m) ?: continue
            api.addPlace(ids, lat, lon)
            n++
            delay(PACE_MS)
        }
        if (n > 0) Log.i(TAG, "Orte ergänzt: $n")
        app.prefs.placesAdded = true
    }
}
