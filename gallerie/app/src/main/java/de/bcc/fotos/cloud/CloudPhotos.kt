package de.bcc.fotos.cloud

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.CloudMediaProvider
import android.provider.CloudMediaProviderContract
import android.provider.CloudMediaProviderContract.AlbumColumns
import android.provider.CloudMediaProviderContract.MediaCollectionInfo
import android.provider.CloudMediaProviderContract.MediaColumns
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import de.bcc.fotos.App
import de.bcc.fotos.data.LibraryCache
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.withEdits
import de.bcc.fotos.e2e.E2e
import de.bcc.fotos.e2e.GalleryKeys
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException

/**
 * Die NAS-Fotos in der Android-Fotoauswahl (WhatsApp, Signal, … → „Fotos auswählen“), wie sonst Google Fotos.
 * Entschlüsselt wird nur hier auf dem Handy; die Auswahl bekommt einzelne Bilder erst, wenn man sie antippt.
 * Android erlaubt das nur Apps auf seiner Freigabeliste (einmal per adb, siehe Einstellungen › Fotoauswahl).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class BccCloudMediaProvider : CloudMediaProvider() {
    override fun onCreate() = true

    private val app get() = context!!.applicationContext as App

    override fun onGetMediaCollectionInfo(extras: Bundle): Bundle {
        val lib = CloudLibrary.get(app)
        return Bundle().apply {
            putString(MediaCollectionInfo.MEDIA_COLLECTION_ID, CloudLibrary.collectionId(app))
            putLong(MediaCollectionInfo.LAST_MEDIA_SYNC_GENERATION, lib.sync.gen)
            putString(MediaCollectionInfo.ACCOUNT_NAME, app.prefs.user.ifEmpty { "BCC" })
        }
    }

    override fun onQueryMedia(extras: Bundle): Cursor {
        val lib = CloudLibrary.get(app)
        val since = extras.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, 0)
        val album = extras.getString(CloudMediaProviderContract.EXTRA_ALBUM_ID)
        val honored = arrayListOf<String>()
        val rows: List<NasMedia> = if (album != null) {
            honored += CloudMediaProviderContract.EXTRA_ALBUM_ID
            val ids = runCatching { app.api()?.albumItems(album.toLong()) }.getOrNull().orEmpty().toHashSet()
            lib.media.filter { it.id in ids }
        } else {
            honored += CloudMediaProviderContract.EXTRA_SYNC_GENERATION
            val changed = lib.sync.changedSince(since).toHashSet()
            lib.media.filter { it.id.toString() in changed }
        }
        val cols = arrayOf(MediaColumns.ID, MediaColumns.DATE_TAKEN_MILLIS, MediaColumns.SYNC_GENERATION, MediaColumns.MIME_TYPE,
            MediaColumns.SIZE_BYTES, MediaColumns.DURATION_MILLIS, MediaColumns.IS_FAVORITE, MediaColumns.STANDARD_MIME_TYPE_EXTENSION) +
            (if (Build.VERSION.SDK_INT >= 34) arrayOf(MediaColumns.WIDTH, MediaColumns.HEIGHT) else emptyArray())
        val c = MatrixCursor(cols, rows.size)
        for (m in rows.sortedByDescending { it.taken ?: it.mtime }) {
            val gen = lib.sync.items[m.id.toString()]?.get(1) ?: lib.sync.gen
            val row = arrayListOf<Any?>(m.id.toString(), (m.taken ?: m.mtime) * 1000, gen, mime(m), m.size,
                if (video(m)) ((m.duration ?: 0.0) * 1000).toLong() else 0L, if (m.favorite) 1 else 0,
                if (mime(m) == "image/gif") MediaColumns.STANDARD_MIME_TYPE_EXTENSION_GIF else MediaColumns.STANDARD_MIME_TYPE_EXTENSION_NONE)
            if (Build.VERSION.SDK_INT >= 34) { row += m.width ?: 0; row += m.height ?: 0 }
            c.addRow(row)
        }
        c.extras = result(honored)
        return c
    }

    override fun onQueryDeletedMedia(extras: Bundle): Cursor {
        val lib = CloudLibrary.get(app)
        val c = MatrixCursor(arrayOf(MediaColumns.ID))
        lib.sync.deletedSince(extras.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, 0)).forEach { c.addRow(arrayOf(it)) }
        c.extras = result(arrayListOf(CloudMediaProviderContract.EXTRA_SYNC_GENERATION))
        return c
    }

    override fun onQueryAlbums(extras: Bundle): Cursor {
        val c = MatrixCursor(arrayOf(AlbumColumns.ID, AlbumColumns.DISPLAY_NAME, AlbumColumns.DATE_TAKEN_MILLIS, AlbumColumns.MEDIA_COVER_ID,
            AlbumColumns.MEDIA_COUNT))
        val lib = CloudLibrary.get(app)
        val byId = lib.media.associateBy { it.id }
        runCatching { app.api()?.albums() }.getOrNull().orEmpty().filter { it.count > 0 }.forEach { a ->
            val cover = a.cover?.let { byId[it] }
            c.addRow(arrayOf<Any?>(a.id.toString(), a.name, ((cover?.taken ?: cover?.mtime) ?: 0L) * 1000, a.cover?.toString(), a.count))
        }
        c.extras = result(arrayListOf())
        return c
    }

    override fun onOpenPreview(mediaId: String, size: Point, extras: Bundle?, signal: CancellationSignal?): AssetFileDescriptor {
        val api = app.api() ?: throw FileNotFoundException("BCC-Schlüssel nicht entsperrt")
        val url = api.thumbUrl(mediaId.toLongOrNull() ?: throw FileNotFoundException(mediaId), maxOf(size.x, size.y))
        val pfd = fetch(url, signal)
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun onOpenMedia(mediaId: String, extras: Bundle?, signal: CancellationSignal?): ParcelFileDescriptor {
        val api = app.api() ?: throw FileNotFoundException("BCC-Schlüssel nicht entsperrt")
        return fetch(api.fileUrl(mediaId.toLongOrNull() ?: throw FileNotFoundException(mediaId)), signal)
    }

    /**
     * Holt die entschlüsselten Bytes (der Store-Abfänger in App.authed liefert sie lokal) in eine Datei, öffnet sie und
     * löscht sie sofort wieder: der offene Zugriff bleibt lesbar (auch springen bei Videos), auf der Platte bleibt nichts.
     */
    private fun fetch(url: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val dir = File(app.cacheDir, "cloudmedia").apply { mkdirs() }
        val f = File.createTempFile("bcc-cloud", null, dir)   // Android: Vorsilbe mindestens 3 Zeichen
        try {
            val call = app.authed.newCall(Request.Builder().url(url).build())
            signal?.setOnCancelListener { call.cancel() }
            call.execute().use { r ->
                if (!r.isSuccessful) throw FileNotFoundException("Foto nicht gefunden (${r.code})")
                f.outputStream().use { out -> r.body.byteStream().copyTo(out) }
            }
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: Exception) {
            throw FileNotFoundException(e.message ?: "Foto nicht lesbar")
        } finally {
            f.delete()
        }
    }

    private fun result(honored: ArrayList<String>) = Bundle().apply {
        putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, CloudLibrary.collectionId(app))
        putStringArrayList(android.content.ContentResolver.EXTRA_HONORED_ARGS, honored)
    }

    private fun video(m: NasMedia) = m.kind == "video" || m.mime.startsWith("video/")
    private fun mime(m: NasMedia) = m.mime.takeIf { it.contains('/') } ?: if (video(m)) "video/mp4" else "image/jpeg"
}

/** Die Foto-Liste für die Fotoauswahl: höchstens einmal pro Minute vom NAS, sonst die letzte. */
object CloudLibrary {
    class Lib(val media: List<NasMedia>, val sync: CloudSync)

    private const val STATE = "cloudmedia.json"
    @Volatile private var lib: Lib? = null
    @Volatile private var at = 0L

    /** Eigene Sammlung je Person: bei anderer Anmeldung fängt die Auswahl neu an. */
    fun collectionId(c: Context): String {
        val user = (c.applicationContext as App).prefs.user
        return "bcc-" + E2e.sha256(user.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }

    @Synchronized fun get(c: Context): Lib {
        val app = c.applicationContext as App
        lib?.let { if (System.currentTimeMillis() - at < 60_000) return it }
        val media = load(app)
        if (media == null) return lib ?: Lib(emptyList(), CloudSync())
        val file = File(app.filesDir, STATE)
        val old = if (file.isFile) CloudSync.fromJson(file.readText()) else CloudSync()
        val sync = old.update(media.associate { it.id.toString() to it.mtime })
        if (sync !== old) File(app.filesDir, "$STATE.part").apply { writeText(sync.toJson()); renameTo(file) }
        return Lib(media, sync).also { lib = it; at = System.currentTimeMillis() }
    }

    /** Abmelden: nichts von der Person behalten. */
    fun forget(c: Context) {
        synchronized(this) { lib = null; at = 0 }
        File(c.filesDir, STATE).delete()
    }

    /** Fotos ohne Archiv und ohne ersetzte Originale (wie die Zeitleiste); null = (noch) nicht erreichbar. */
    private fun load(app: App): List<NasMedia>? {
        val api = app.api() ?: run {
            // kalt gestartet (nur die Auswahl ist offen): Schlüssel wie beim App-Start laden, höchstens 20 s warten
            runBlocking {
                withTimeoutOrNull(20_000) {
                    app.ensureKeys()
                    while (GalleryKeys.state.value == GalleryKeys.State.LOADING) delay(200)
                }
            }
            app.api()
        } ?: return null
        return try {
            withEdits(api.syncLibrary(LibraryCache()).items).filter { !it.archived }
        } catch (e: Exception) { null }
    }

    /** Sagt der Fotoauswahl, dass sich etwas geändert hat (nur wenn die Gallerie gerade gewählt ist). */
    fun changed(c: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        synchronized(this) { at = 0 }
        runCatching { MediaStore.notifyCloudMediaChangedEvent(c.contentResolver, authority(c), collectionId(c)) }
    }

    fun authority(c: Context) = c.packageName + ".cloudmedia"
}
