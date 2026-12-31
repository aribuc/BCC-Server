package de.bcc.fotos

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.MEDIA_COLUMNS
import de.bcc.fotos.data.MEDIA_FILES
import de.bcc.fotos.data.MEDIA_ONLY
import de.bcc.fotos.data.readMedia
import de.bcc.fotos.data.safeName
import de.bcc.fotos.data.toPhoto
import de.bcc.fotos.e2e.PhotoData
import de.bcc.fotos.ui.BccTheme
import de.bcc.fotos.ui.PhotoActions
import de.bcc.fotos.ui.ViewerScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream

/** Shows one picture or video for another app (file manager, messenger, camera). Back leads there again. */
class ViewActivity : MainActivity() {
    override val viewing = true
}

/**
 * The camera shows on the lock screen what it has just taken. Here is nothing but the handed-over pictures: no library, no
 * actions, no way into the app, and it is gone as soon as the screen goes off (showWhenLocked in the manifest).
 */
class SecureViewActivity : ComponentActivity() {
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        val uris = (listOfNotNull(intent.data) + intent.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }.orEmpty()).distinct().take(MOST)
        setContent {
            BccTheme {
                var list by remember { mutableStateOf<List<LocalMedia>?>(null) }
                LaunchedEffect(Unit) {
                    // the first one shows at once, the others follow
                    for (u in uris) withContext(Dispatchers.IO) { Extern.read(applicationContext, u, intent.type, secure = true) }?.let { list = list.orEmpty() + it }
                    if (list == null) finish()
                }
                list?.let { l -> ViewerScreen(l.map { it.toPhoto() }, 0, { _, _ -> "" }, { "" }, PhotoActions.NONE, onBack = ::finish, only = true) }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(screenOff) }
    }

    private companion object { const val MOST = 100 }
}

/** Pictures handed over by other apps. Nothing about them can be trusted: address, type, name and content may be anything. */
object Extern {
    /** Only through a provider, never a file path, and never out of this app itself: that would show its private files. */
    fun allowed(context: Context, uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val authority = uri.authority?.substringAfterLast('@') ?: return false      // "10@media" = other user of the phone
        if (authority.startsWith(context.packageName)) return false
        return context.packageManager.resolveContentProvider(authority, 0)?.packageName != context.packageName
    }

    /**
     * The entry of the phone's own library if the picture is one, otherwise the picture as it was lent ([LocalMedia.link]).
     * [secure]: do not look for it in the library. null = it cannot be opened.
     */
    suspend fun read(context: Context, uri: Uri?, type: String?, secure: Boolean = false): LocalMedia? {
        if (uri == null || !allowed(context, uri)) return null
        val resolver = context.contentResolver
        val mime = (runCatching { resolver.getType(uri) }.getOrNull()?.takeIf { it.startsWith("image/") || it.startsWith("video/") } ?: type).orEmpty()
        val id = mediaId(uri)
        // the camera hands a picture over while it is still being written
        for (i in 0 until if (id != null) TRIES else 1) {
            if (!secure) (id ?: documentId(context, uri))?.let { byId(context, it) }?.let { return it }
            if (runCatching { resolver.openInputStream(uri)?.use { it.read() } }.getOrNull()?.let { it >= 0 } == true) return lent(context, uri, mime, secure)
            delay(500)
        }
        return null
    }

    /** Number of the entry in the phone's library: content://media/external/images/media/12. */
    internal fun mediaId(uri: Uri): Long? {
        if (uri.authority != MediaStore.AUTHORITY) return null
        val p = uri.pathSegments
        // the numbers of "internal" (sounds and pictures of Android itself) count on their own
        if (p.size !in 3..4 || p[0] == "internal" || p[1] !in setOf("images", "video", "file")) return null
        return p.last().toLongOrNull()
    }

    /** The same for the file managers of Android. */
    private fun documentId(context: Context, uri: Uri): Long? =
        runCatching { if (DocumentsContract.isDocumentUri(context, uri)) MediaStore.getMediaUri(context, uri)?.let(::mediaId) else null }.getOrNull()

    private fun byId(context: Context, id: Long): LocalMedia? = runCatching {
        context.contentResolver.query(MEDIA_FILES, MEDIA_COLUMNS, "$MEDIA_ONLY AND ${MediaStore.MediaColumns._ID} = $id", null, null)
            ?.use { c -> if (c.moveToFirst()) readMedia(c) else null }
    }.getOrNull()

    private fun lent(context: Context, uri: Uri, mime: String, secure: Boolean): LocalMedia? {
        val resolver = context.contentResolver
        var name = ""
        var size = 0L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it).orEmpty() }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
        }
        if (!secure && size > 0 && name.isNotEmpty()) same(context, uri, name, size)?.let { return it }
        val video = mime.startsWith("video/")
        val facts = if (video) null else PhotoData.image { resolver.openInputStream(uri) ?: throw java.io.IOException("empty") }
        return LocalMedia(
            // never the number of a real entry
            id = -1L - (uri.toString().hashCode().toLong() and 0xffffffffL),
            name = safeName(name.ifEmpty { uri.lastPathSegment.orEmpty() }).take(200), video = video,
            dateTaken = facts?.optLong("taken")?.takeIf { it > 0 }?.let { it * 1000 },
            modified = 0, size = size, mime = mime, link = uri,
        )
    }

    /**
     * Messengers and file managers hand over files of the library under an address of their own: found by name, size and content.
     * If the same file lies in two folders, nobody knows which one is meant, and "Löschen" could hit the other: then it is only lent.
     */
    private fun same(context: Context, uri: Uri, name: String, size: Long): LocalMedia? = runCatching {
        val resolver = context.contentResolver
        val found = ArrayList<LocalMedia>()
        resolver.query(MEDIA_FILES, MEDIA_COLUMNS, "$MEDIA_ONLY AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.SIZE} = ?", arrayOf(name, "$size"), null)
            ?.use { c -> while (c.moveToNext()) found += readMedia(c) }
        if (found.isEmpty()) return null
        val head = resolver.openInputStream(uri)?.use(::head) ?: return null
        found.singleOrNull { m -> runCatching { resolver.openInputStream(m.uri)?.use(::head) }.getOrNull()?.contentEquals(head) == true }
    }.getOrNull()

    private fun head(input: InputStream): ByteArray {
        val buf = ByteArray(1 shl 16)
        var n = 0
        while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return buf.copyOf(n)
    }

    private const val TRIES = 20
}
