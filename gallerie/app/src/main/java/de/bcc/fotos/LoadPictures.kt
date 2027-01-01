package de.bcc.fotos

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.util.Size
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import coil3.request.allowHardware
import de.bcc.fotos.avi.AviStill
import de.bcc.fotos.e2e.AndroidThumbs
import de.bcc.fotos.e2e.BccStore
import de.bcc.fotos.e2e.Cancel
import de.bcc.fotos.e2e.E2e
import de.bcc.fotos.e2e.GalleryKeys
import de.bcc.fotos.e2e.JsonHttp
import de.bcc.fotos.e2e.Node
import de.bcc.fotos.e2e.Previews
import de.bcc.fotos.e2e.Still
import de.bcc.fotos.e2e.StoreFs
import de.bcc.fotos.e2e.StoreWeb
import de.bcc.fotos.e2e.contentId
import de.bcc.fotos.ui.metered
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.Buffer
import okio.FileSystem
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Loads pictures in steps like Google Photos or Immich: a tiny preview (256) for the grid, 1024 for full screen, the original
 * only when it really is needed. Everything is only decrypted on the phone.
 */

/** There is no picture and none can be made (not a network error): do not try again. */
class NoPicture : Exception("Kein Bild vorhanden.")

/** Runs [block] blocking on the IO dispatcher; if the coroutine is cancelled, the request stops at once too. */
suspend fun <T> cancellable(block: () -> T): T = suspendCancellableCoroutine { cont ->
    val cancel = Cancel()
    cont.invokeOnCancellation { cancel.cancel() }
    Dispatchers.IO.dispatch(cont.context) {
        val r = runCatching { cancel.run(block) }
        r.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
    }
}

/**
 * Queue of the previews. What was asked for last comes first (that is where one is looking), tiles scrolled away
 * drop out before they are fetched, and many tiles share one request.
 * [fetch] gets the previews of one size (null = does not exist); [ready] = ms until the next request is allowed.
 */
class PreviewQueue<K : Any>(
    private val scope: CoroutineScope,
    private val workers: Int = 6,
    private val batch: () -> Int = { 1 },
    private val ready: () -> Long = { 0 },
    private val fetch: suspend (List<K>, Int) -> List<ByteArray?>,
) {
    private class Want<K>(val key: K, val size: Int) {
        val done = CompletableDeferred<ByteArray?>()
        var users = 0
    }

    /** Not started yet, newest at the back. */
    private val waiting = LinkedHashMap<Pair<K, Int>, Want<K>>()
    private val running = HashMap<Pair<K, Int>, Want<K>>()
    private var active = 0

    suspend fun get(key: K, size: Int): ByteArray? {
        val id = key to size
        val w = synchronized(this) {
            val w = running[id] ?: (waiting.remove(id) ?: Want(key, size)).also { waiting[id] = it }
            w.users++
            if (waiting.isNotEmpty() && active < workers) { active++; scope.launch { work() } }
            w
        }
        try { return w.done.await() } finally {
            synchronized(this) { if (--w.users == 0 && waiting[id] === w) waiting.remove(id) }
        }
    }

    /** The newest wishes of the same size; null = nothing left to do (the worker stops). */
    private fun take(): List<Want<K>>? = synchronized(this) {
        val newest = waiting.values.lastOrNull() ?: run { active--; return null }
        val out = waiting.values.reversed().asSequence().filter { it.size == newest.size }.take(batch()).toList()
        for (w in out) { val id = w.key to w.size; waiting.remove(id); running[id] = w }
        out
    }

    private suspend fun work() {
        delay(GATHER_MS)        // a whole row of tiles comes at once: fetch them together
        while (true) {
            // first wait, then choose: by then some have been scrolled away again
            while (true) { val ms = ready(); if (ms <= 0) break; delay(ms) }
            val list = take() ?: return
            val r = runCatching { fetch(list.map { it.key }, list.first().size) }
            synchronized(this) { list.forEach { running.remove(it.key to it.size) } }
            list.forEachIndexed { i, w -> r.fold({ w.done.complete(it.getOrNull(i)) }, { w.done.completeExceptionally(it) }) }
        }
    }

    private companion object { const val GATHER_MS = 12L }
}

/** Previews from the NAS: up to 48 in one request; if the server does not know that yet, one by one. [metered]: every MB counts. */
class StorePreviews(private val metered: () -> Boolean) {
    private class Item(val fs: StoreFs, val node: Node) {
        override fun hashCode() = node.id.hashCode()
        override fun equals(other: Any?) = other is Item && other.node.id == node.id
    }

    @Volatile private var many = true
    private val queue = PreviewQueue<Item>(
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        batch = { if (many) 48 else 1 },
        ready = { JsonHttp.pace.waitMs() },
    ) { items, size -> load(items, size) }

    private fun load(items: List<Item>, size: Int): List<ByteArray?> {
        val http = GalleryKeys.http
        if (many && items.size > 1 && http != null) {
            val r = http.thumbs(items.map { it.node.id }, size)
            if (r != null) return items.mapIndexed { i, it -> r[i]?.let { b -> open(it.node, size, b) } }
            many = false
        }
        return items.map { try { it.fs.thumb(it.node, size) } catch (e: java.security.GeneralSecurityException) { null } }
    }

    /** null = damaged (is made again). */
    private fun open(n: Node, size: Int, sealed: ByteArray): ByteArray? =
        try { E2e.openRaw(n.fk, sealed, "thumb:${n.contentId()}:$size") } catch (e: java.security.GeneralSecurityException) { null }

    /** [fresh]: made just now, whatever is still cached of it is old. */
    class Got(val jpeg: ByteArray, val fresh: Boolean)

    /** As many as in [Previews], but whoever waits here does not hold a thread: otherwise many videos without a preview held up all other pictures. */
    private val makers = Semaphore(2)

    /** null = there is none and none can be made. */
    suspend fun get(fs: StoreFs, n: Node, size: Int): Got? {
        val there = queue.get(Item(fs, n), size)?.takeUnless { Still.none(n, it) }
        if (there == null) { if (Previews.given.has(n.id)) return null } else if (metered() || !Previews.black(n, size, there)) return Got(there, false)
        val new = makers.withPermit { cancellable { if (there == null) Previews.make(fs, n, size) else Previews.mend(fs, n, size) } }
        return new?.let { Got(it, true) } ?: there?.let { Got(it, false) }
    }
}

/** Coil: `https://store.bcc/t/<id>/<256|1024|full>` directly from the encrypted store, with a disk cache. */
class StoreFetcher(private val app: App, private val uri: coil3.Uri, private val options: Options, private val loader: ImageLoader) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val (id, size) = uri.path.orEmpty().trim('/').split('/').let { (it.getOrNull(1) ?: "-") to (it.getOrNull(2) ?: "256") }
        val full = size == "full"
        val px = if (size == "256") 256 else 1024
        val disk = if (full) app.originals else loader.diskCache
        val key = options.diskCacheKey ?: uri.toString()
        var old: ByteArray? = null
        if (disk != null && options.diskCachePolicy.readEnabled) disk.openSnapshot(key)?.let { s ->
            old = blank(disk, s, id, px) ?: return result(disk, key, s, DataSource.DISK)
            s.close()
        }
        val fs = BccStore.get(app) ?: throw IOException("Der BCC-Schlüssel ist noch nicht bereit.")
        val n = fs.node(id) ?: throw NoPicture()
        val write = disk?.takeIf { options.diskCachePolicy.writeEnabled }
        // very large originals stay at the 1024 preview
        if (full && AndroidThumbs.isImage(n.name, n.mime) && n.size in 1..MAX_FULL) return original(fs, n, write, key)
        val got = try { app.previews.get(fs, n, px) } catch (e: IOException) {
            old?.takeUnless { Still.none(n, it) }?.let { StorePreviews.Got(it, false) } ?: throw e      // no network: then the black one it is
        }
        if (got == null) { if (old != null) disk?.remove(key); throw NoPicture() }
        if (got.fresh) ThumbKeys.of(key)?.let { ThumbCache.drop(loader, app.originals, listOf(it)) }
        val b = got.jpeg
        write?.openEditor(key)?.let { e ->
            try { write.fileSystem.write(e.data) { write(b) }; e.commit() } catch (x: Exception) { runCatching { e.abort() } }
        }
        return SourceFetchResult(ImageSource(Buffer().write(b), FileSystem.SYSTEM), "image/jpeg", DataSource.NETWORK)
    }

    /**
     * A preview from the disk on which there is nothing to see: then ask once more, the NAS may have a better one.
     * null = everything is fine; this almost always costs only a look at the size of the file.
     */
    private fun blank(disk: DiskCache, s: DiskCache.Snapshot, id: String, px: Int): ByteArray? {
        if (!Still.suspect(px, disk.fileSystem.metadataOrNull(s.data)?.size ?: return null)) return null
        val n = BccStore.get(app)?.node(id)?.takeIf(Still::isVideo) ?: return null
        val b = disk.fileSystem.read(s.data) { readByteArray() }
        return b.takeIf { Still.none(n, it) || !metered(app) && Previews.black(n, px, it) }
    }

    /** Piece by piece to the disk: an original never lies in memory completely. If one swipes on, loading ends at once. */
    private suspend fun original(fs: StoreFs, n: Node, disk: DiskCache?, key: String): FetchResult {
        val e = disk?.openEditor(key) ?: run {
            val b = cancellable { fs.openStream(n).use { it.readBytes() } }
            return SourceFetchResult(ImageSource(Buffer().write(b), FileSystem.SYSTEM), n.mime, DataSource.NETWORK)
        }
        val snap = try {
            cancellable { disk.fileSystem.write(e.data) { for (i in 0 until n.chunks) write(fs.chunk(n, i)) } }
            e.commitAndOpenSnapshot()
        } catch (x: Throwable) { runCatching { e.abort() }; throw x }
        return result(disk, key, snap ?: throw IOException("Kein Platz für das Bild."), DataSource.NETWORK)
    }

    private fun result(disk: DiskCache, key: String, s: DiskCache.Snapshot, from: DataSource) =
        SourceFetchResult(ImageSource(s.data, disk.fileSystem, key, s), null, from)

    class Factory(private val app: App) : Fetcher.Factory<coil3.Uri> {
        override fun create(data: coil3.Uri, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (data.authority == StoreWeb.HOST && data.path.orEmpty().startsWith("/t/")) StoreFetcher(app, data, options, imageLoader) else null
    }

    companion object { const val MAX_FULL = 40L * 1024 * 1024 }
}

/** Tile for a photo or video on the phone: Android has small finished pictures of it ready (do not open the whole photo). */
data class PhoneThumb(val uri: Uri, val modified: Long)

class PhoneThumbFetcher(private val resolver: ContentResolver, private val data: PhoneThumb, private val hardware: Boolean) : Fetcher {
    override suspend fun fetch(): FetchResult = suspendCancellableCoroutine { cont ->
        val signal = CancellationSignal()
        cont.invokeOnCancellation { signal.cancel() }
        Dispatchers.IO.dispatch(cont.context) {
            runCatching {
                val b = try { resolver.loadThumbnail(data.uri, Size(512, 512), signal) } catch (e: IOException) {
                    AviStill.picture(resolver, data.uri, 512) ?: throw e        // Android cannot do AVI
                }
                (if (hardware) b.copy(Bitmap.Config.HARDWARE, false) else null) ?: b
            }
                .fold({ cont.resume(ImageFetchResult(it.asImage(), true, DataSource.DISK)) }, { cont.resumeWithException(it) })
        }
    }

    class Factory(private val resolver: ContentResolver) : Fetcher.Factory<PhoneThumb> {
        override fun create(data: PhoneThumb, options: Options, imageLoader: ImageLoader) =
            PhoneThumbFetcher(resolver, data, options.allowHardware)
    }

    object Key : Keyer<PhoneThumb> { override fun key(data: PhoneThumb, options: Options) = "phone:${data.uri}:${data.modified}" }
}
