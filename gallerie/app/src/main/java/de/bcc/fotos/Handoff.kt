package de.bcc.fotos

import android.app.WallpaperManager
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Scale
import coil3.toBitmap
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.safeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Übergabe an andere Apps: Bearbeiten (die Galerie hat bewusst keinen eigenen Editor), Teilen,
 * auf dem Handy speichern.
 * NAS-Fotos werden dafür in den Cache geladen und per FileProvider (nur lesend) weitergegeben.
 */
object Handoff {
    private const val SHARE_DIR = "share"
    const val DEVICE_ALBUM = "BCC Gallerie"

    fun mime(photo: Photo): String =
        photo.nas?.mime?.takeIf { it.contains('/') } ?: photo.local?.mime?.takeIf { it.contains('/') }
            ?: if (photo.video) "video/*" else "image/*"

    /** content://-Adresse des Fotos: Handy-Datei direkt, NAS-Original und Bilder aus anderen Apps über den Cache. */
    suspend fun uriFor(app: App, photo: Photo): Uri = withContext(Dispatchers.IO) {
        photo.local?.let { l ->
            if (l.link == null) return@withContext l.uri
            // lent by another app: only a copy may be passed on, and it has to outlive that app
            val file = File(File(app.cacheDir, "$SHARE_DIR/extern${l.id}").apply { mkdirs() }, safeName(l.name))
            open(app, l.link).use { input -> file.outputStream().use { input.copyTo(it) } }
            return@withContext FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        }
        val nas = photo.nas ?: throw IOException("kein Foto")
        val dir = File(app.cacheDir, "$SHARE_DIR/${nas.id}").apply { mkdirs() }
        val file = File(dir, safeName(nas.name.ifEmpty { nas.path }).ifEmpty { "foto" })
        if (!(file.isFile && (nas.size <= 0 || file.length() == nas.size))) {
            val api = app.api() ?: throw IOException("nicht angemeldet")
            val part = File(dir, file.name + ".part")
            part.outputStream().use { api.download(nas.id, it) }
            if (!part.renameTo(file)) throw IOException("Datei konnte nicht gespeichert werden")
        }
        FileProvider.getUriForFile(app, "${app.packageName}.files", file)
    }

    /** Laufende Bearbeitung: die Kopie, die die andere App überschreiben darf. */
    data class Edit(val photo: Photo, val file: File, val modified: Long, val size: Long)

    @Volatile
    var pendingEdit: Edit? = null

    /**
     * Beschreibbare Kopie für „Bearbeiten“. Editoren speichern oft in die übergebene Datei zurück;
     * ein nur lesbares Original (NAS-Cache, fremdes Handy-Foto) ließ sie beim Speichern abstürzen.
     * Was sie speichern, landet so in der Kopie und wird danach als neues Foto aufs NAS geladen.
     */
    suspend fun editCopy(app: App, photo: Photo): Uri = withContext(Dispatchers.IO) {
        val source = uriFor(app, photo)
        val key = photo.nas?.id?.toString() ?: "local-${photo.local?.id}"
        val dir = File(app.cacheDir, "$SHARE_DIR/edit/$key").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, safeName(photo.name).ifEmpty { "foto" })
        open(app, source).use { input -> file.outputStream().use { input.copyTo(it) } }
        pendingEdit = Edit(photo, file, file.lastModified(), file.length())
        FileProvider.getUriForFile(app, "${app.packageName}.files", file)
    }

    /** Name der bearbeiteten Fassung: „IMG_1.jpg“ → „IMG_1_bearbeitet.jpg“. */
    fun editedName(name: String): String {
        val base = safeName(name)
        val dot = base.lastIndexOf('.')
        return if (dot > 0) base.substring(0, dot) + "_bearbeitet" + base.substring(dot) else base + "_bearbeitet"
    }

    /** „Bearbeiten mit …“: alle Apps, die das Format bearbeiten können. `null`, wenn es keine gibt. */
    fun editIntent(context: Context, uri: Uri, mime: String): Intent? {
        val edit = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(uri, mime)
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        val generic = Intent(Intent.ACTION_EDIT).setDataAndType(uri, mime.substringBefore('/') + "/*")
        val pm = context.packageManager
        if (pm.queryIntentActivities(edit, 0).isEmpty() && pm.queryIntentActivities(generic, 0).isEmpty()) return null
        return Intent.createChooser(edit, context.getString(R.string.edit_with))
    }

    fun shareIntent(context: Context, uris: List<Uri>, mimes: List<String>): Intent {
        val type = mimes.distinct().singleOrNull()
            ?: mimes.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" }
            ?: "*/*"
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.type = type
        send.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, null)
    }

    private fun open(app: App, uri: Uri): InputStream = try {
        app.contentResolver.openInputStream(uri)
    } catch (e: RuntimeException) {
        throw IOException(e)      // permission withdrawn, or the other app fails
    } ?: throw IOException("Datei nicht lesbar")

    /** Speichert ein Foto (vom NAS oder aus einer anderen App) in „Bilder/BCC Gallerie“ (Videos: „Filme/BCC Gallerie“) auf dem Handy. */
    suspend fun saveToDevice(app: App, photo: Photo): Uri = withContext(Dispatchers.IO) {
        val link = photo.local?.link
        val nas = photo.nas
        val taken = nas?.taken?.let { it * 1000 } ?: photo.local?.dateTaken
        store(app, safeName(nas?.name?.ifEmpty { nas.path } ?: photo.name), mime(photo), photo.video, taken) { out ->
            if (link != null) open(app, link).use { it.copyTo(out) }
            else (app.api() ?: throw IOException("nicht angemeldet")).download((nas ?: throw IOException("kein NAS-Foto")).id, out)
        }
    }

    /** Bearbeitetes Foto ohne Netz: als JPEG in „Bilder/BCC Gallerie“; die Sicherung bringt es später aufs NAS. */
    suspend fun saveJpeg(app: App, name: String, jpeg: ByteArray, taken: Long?): Uri = withContext(Dispatchers.IO) {
        store(app, editedName(name.substringBeforeLast('.') + ".jpg"), "image/jpeg", false, taken?.let { it * 1000 }) { it.write(jpeg) }
    }

    /** What another app has made of the copy, if it cannot go to the NAS right now: next to the other photos on the phone. */
    suspend fun saveEdited(app: App, edit: Edit): Uri = withContext(Dispatchers.IO) {
        store(app, editedName(edit.photo.name), mime(edit.photo), edit.photo.video, edit.photo.time * 1000) { out -> edit.file.inputStream().use { it.copyTo(out) } }
    }

    /** New file in the phone's library; it only shows up when it is complete. [taken] in ms. */
    private fun store(app: App, name: String, mime: String, video: Boolean, taken: Long?, write: (OutputStream) -> Unit): Uri {
        val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                         else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            // "image/*" is no type of a file: then Android goes by the name
            if (!mime.endsWith("/*")) put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/" + DEVICE_ALBUM)
            taken?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = app.contentResolver
        val uri = resolver.insert(collection, values) ?: throw IOException("Speichern nicht möglich")
        try {
            resolver.openOutputStream(uri)?.use(write) ?: throw IOException("Speichern nicht möglich")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    /** Puts a picture on the home and/or lock screen ([which] = flags of the WallpaperManager), the middle of it if the shape differs. */
    suspend fun wallpaper(app: App, photo: Photo, which: Int) = withContext(Dispatchers.IO) {
        val manager = WallpaperManager.getInstance(app)
        if (!manager.isSetWallpaperAllowed) throw IOException("not allowed")
        val dm = app.resources.displayMetrics
        val w = minOf(dm.widthPixels, dm.heightPixels)
        val h = maxOf(dm.widthPixels, dm.heightPixels)
        val request = ImageRequest.Builder(app).data(uriFor(app, photo)).size(w, h).scale(Scale.FILL).allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED).build()
        val bitmap = (SingletonImageLoader.get(app).execute(request) as? SuccessResult)?.image?.toBitmap() ?: throw IOException("Datei nicht lesbar")
        manager.setBitmap(bitmap, wallpaperCrop(bitmap.width, bitmap.height, w, h).let { Rect(it[0], it[1], it[2], it[3]) }, true, which)
    }

    /** The largest part from the middle of a picture ([w] × [h]) with the shape of the screen: left, top, right, bottom. */
    internal fun wallpaperCrop(w: Int, h: Int, screenW: Int, screenH: Int): IntArray {
        val cw = minOf(w.toLong(), h.toLong() * screenW / screenH).toInt().coerceAtLeast(1)
        val ch = minOf(h.toLong(), w.toLong() * screenH / screenW).toInt().coerceAtLeast(1)
        return intArrayOf((w - cw) / 2, (h - ch) / 2, (w - cw) / 2 + cw, (h - ch) / 2 + ch)
    }

    /** "Mit anderer App": what else can use a picture (contact photo, wallpaper of another app). */
    fun attachIntent(context: Context, uri: Uri, mime: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_ATTACH_DATA).setDataAndType(uri, mime).putExtra("mimeType", mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        context.getString(R.string.wallpaper),
    )

    /** Teilen-/Bearbeiten-Kopien eines Knotens sofort löschen (z. B. wenn er in den gesperrten Ordner geht). */
    fun forget(context: Context, id: Long) {
        File(context.cacheDir, "$SHARE_DIR/$id").deleteRecursively()
        File(context.cacheDir, "$SHARE_DIR/edit/$id").deleteRecursively()
        if (pendingEdit?.photo?.nas?.id == id) pendingEdit = null
    }

    /** Alte Kopien und Reste abgebrochener Downloads aufräumen (älter als ein Tag). */
    fun cleanCache(context: Context) = cleanOld(context.cacheDir, context.filesDir, System.currentTimeMillis() - 24 * 3600 * 1000L)

    internal fun cleanOld(cache: File, files: File, limit: Long) {
        fun inside(dir: File) = dir.listFiles()?.asList().orEmpty()
        val share = File(cache, SHARE_DIR)
        val edits = File(share, "edit")          // einzeln prüfen: der Ordner selbst wird mit jeder Bearbeitung wieder neu
        (inside(edits) + (inside(share) - edits) + inside(File(cache, "cloudmedia")) + inside(File(cache, "motion")) + inside(File(files, "models")).filter { it.extension == "part" })
            .filter { it.lastModified() < limit }.forEach { it.deleteRecursively() }
    }
}
