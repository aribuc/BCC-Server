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
 * Handing over to other apps: editing, sharing,
 * saving on the phone.
 * NAS photos are loaded into the cache for this and passed on through a FileProvider (read-only).
 */
object Handoff {
    private const val SHARE_DIR = "share"
    const val DEVICE_ALBUM = "BCC Gallerie"

    fun mime(photo: Photo): String =
        photo.nas?.mime?.takeIf { it.contains('/') } ?: photo.local?.mime?.takeIf { it.contains('/') }
            ?: if (photo.video) "video/*" else "image/*"

    /** content:// address of the photo: phone file directly, NAS original and pictures from other apps through the cache. */
    suspend fun uriFor(app: App, photo: Photo): Uri = withContext(Dispatchers.IO) {
        photo.local?.let { l ->
            if (l.link == null) return@withContext l.uri
            // lent by another app: only a copy may be passed on, and it has to outlive that app
            val file = File(File(app.cacheDir, "$SHARE_DIR/extern${l.id}").apply { mkdirs() }, safeName(l.name))
            open(app, l.link).use { input -> file.outputStream().use { input.copyTo(it) } }
            return@withContext FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        }
        val nas = photo.nas ?: throw IOException("no photo")
        val dir = File(app.cacheDir, "$SHARE_DIR/${nas.id}").apply { mkdirs() }
        val file = File(dir, safeName(nas.name.ifEmpty { nas.path }).ifEmpty { "foto" })
        if (!(file.isFile && (nas.size <= 0 || file.length() == nas.size))) {
            val api = app.api() ?: throw IOException("not signed in")
            val part = File(dir, file.name + ".part")
            part.outputStream().use { api.download(nas.id, it) }
            if (!part.renameTo(file)) throw IOException("The file could not be saved")
        }
        FileProvider.getUriForFile(app, "${app.packageName}.files", file)
    }

    /** Edit in progress: the copy that the other app may overwrite. */
    data class Edit(val photo: Photo, val file: File, val modified: Long, val size: Long)

    @Volatile
    var pendingEdit: Edit? = null

    /**
     * Writable copy for "Bearbeiten". Editors often save back into the file they were given;
     * a read-only original (NAS cache, another app's phone photo) made them crash when saving.
     * This way what they save ends up in the copy and is then uploaded to the NAS as a new photo.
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

    /** Name of the edited version: "IMG_1.jpg" → "IMG_1_bearbeitet.jpg". */
    fun editedName(name: String): String {
        val base = safeName(name)
        val dot = base.lastIndexOf('.')
        return if (dot > 0) base.substring(0, dot) + "_bearbeitet" + base.substring(dot) else base + "_bearbeitet"
    }

    /** "Bearbeiten mit …": all apps that can edit the format. `null` if there is none. */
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
    } ?: throw IOException("The file cannot be read")

    /** Saves a photo (from the NAS or from another app) in "Pictures/BCC Gallerie" (videos: "Movies/BCC Gallerie") on the phone. */
    suspend fun saveToDevice(app: App, photo: Photo): Uri = withContext(Dispatchers.IO) {
        val link = photo.local?.link
        val nas = photo.nas
        val taken = nas?.taken?.let { it * 1000 } ?: photo.local?.dateTaken
        store(app, safeName(nas?.name?.ifEmpty { nas.path } ?: photo.name), mime(photo), photo.video, taken) { out ->
            if (link != null) open(app, link).use { it.copyTo(out) }
            else (app.api() ?: throw IOException("not signed in")).download((nas ?: throw IOException("not a photo of the server")).id, out)
        }
    }

    /** Edited photo without a network: as a JPEG in "Pictures/BCC Gallerie"; the backup brings it to the NAS later. */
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
        val uri = resolver.insert(collection, values) ?: throw IOException("Saving is not possible")
        try {
            resolver.openOutputStream(uri)?.use(write) ?: throw IOException("Saving is not possible")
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
        val bitmap = (SingletonImageLoader.get(app).execute(request) as? SuccessResult)?.image?.toBitmap() ?: throw IOException("The file cannot be read")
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

    /** Delete the copies of a node made for sharing/editing at once (e.g. when it goes into the locked folder). */
    fun forget(context: Context, id: Long) {
        File(context.cacheDir, "$SHARE_DIR/$id").deleteRecursively()
        File(context.cacheDir, "$SHARE_DIR/edit/$id").deleteRecursively()
        if (pendingEdit?.photo?.nas?.id == id) pendingEdit = null
    }

    /** Clean up old copies and leftovers of cancelled downloads (older than one day). */
    fun cleanCache(context: Context) = cleanOld(context.cacheDir, context.filesDir, System.currentTimeMillis() - 24 * 3600 * 1000L)

    internal fun cleanOld(cache: File, files: File, limit: Long) {
        fun inside(dir: File) = dir.listFiles()?.asList().orEmpty()
        val share = File(cache, SHARE_DIR)
        val edits = File(share, "edit")          // check them one by one: the folder itself becomes new again with every edit
        (inside(edits) + (inside(share) - edits) + inside(File(cache, "cloudmedia")) + inside(File(cache, "motion")) + inside(File(files, "models")).filter { it.extension == "part" })
            .filter { it.lastModified() < limit }.forEach { it.deleteRecursively() }
    }
}
