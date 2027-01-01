package de.bcc.fotos.ui

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import de.bcc.fotos.App
import de.bcc.fotos.ThumbKeys
import de.bcc.fotos.data.MotionPhoto
import de.bcc.fotos.data.Photo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Motion photos: the MP4 from the JPEG as a file in the cache (null = normal photo). */
object MotionCache {
    private const val MAX = 80L * 1024 * 1024
    private const val HEAD = 256 * 1024
    private val none = java.util.Collections.synchronizedSet(HashSet<String>())

    fun isJpeg(p: Photo): Boolean {
        val mime = p.nas?.mime ?: ""
        val n = p.name.lowercase()
        return !p.video && (mime == "image/jpeg" || n.endsWith(".jpg") || n.endsWith(".jpeg"))
    }

    fun extract(c: Context, p: Photo): File? {
        if (!isJpeg(p) || p.key in none) return null
        val dir = File(c.cacheDir, "motion").apply { mkdirs() }
        val f = File(dir, MessageDigest.getInstance("SHA-256").digest(p.key.toByteArray()).joinToString("") { "%02x".format(it) }.take(32) + ".mp4")
        if (f.length() > 0) return f
        val bytes = load(c, p) ?: return null.also { none += p.key }
        val r = MotionPhoto.find(bytes) ?: return null.also { none += p.key }
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeBytes(bytes.copyOfRange(r.first, r.last + 1))
        tmp.renameTo(f)
        return f
    }

    /** The bytes of a motion photo (null = not one). NAS photos only from the original already loaded: nothing is fetched extra for this. */
    private fun load(c: Context, p: Photo): ByteArray? {
        p.local?.let { l ->
            if (l.size > MAX) return null
            return read { c.contentResolver.openInputStream(l.uri) }
        }
        val nas = p.nas ?: return null
        val cache = (c.applicationContext as App).originals
        return cache.openSnapshot(ThumbKeys.key(nas.id, nas.mtime, ThumbKeys.FULL))?.use { s -> read { s.data.toFile().inputStream() } }
    }

    /** First only the start: without a hint in the XMP the (large) rest is not read. */
    private fun read(open: () -> InputStream?): ByteArray? {
        val text = String(open()?.use { it.readUpTo(HEAD) } ?: return null, Charsets.ISO_8859_1)
        if (!text.contains("MotionPhoto") && !text.contains("MicroVideo")) return null
        return open()?.use { it.readBytes() }
    }

    private fun InputStream.readUpTo(n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) { val r = read(out, got, n - got); if (r < 0) break; got += r }
        return out.copyOf(got)
    }
}

@Composable
fun rememberMotion(photo: Photo?): File? {
    val context = LocalContext.current
    var file by remember(photo?.key) { mutableStateOf<File?>(null) }
    LaunchedEffect(photo?.key) {
        val p = photo ?: return@LaunchedEffect
        if (!MotionCache.isJpeg(p)) return@LaunchedEffect
        file = withContext(Dispatchers.IO) { runCatching { MotionCache.extract(context, p) }.getOrNull() }
    }
    return file
}

/** Plays the motion photo once; at the end or when tapped the photo again. */
@OptIn(UnstableApi::class)
@Composable
fun MotionPlayer(file: File, onDone: () -> Unit) {
    val context = LocalContext.current
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
            prepare(); playWhenReady = true
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) onDone() }
            })
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView({ videoView(it).apply { this.player = player; useController = false; setOnClickListener { onDone() } } }, Modifier.fillMaxSize())
    }
}
