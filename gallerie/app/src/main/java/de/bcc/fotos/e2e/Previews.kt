package de.bcc.fotos.e2e

import de.bcc.fotos.avi.AviStill
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore

/**
 * Previews for showing. If the preview is missing on the NAS (programs without a preview for HEIC or videos, cancelled
 * uploads) or there is nothing to see on that of a video, the phone makes it from the original and puts it there
 * encrypted – then it exists for all devices.
 */
object Previews : PreviewMaker({ GalleryKeys.http }, ::fromOriginal, Still::light)

private const val MAX_IMAGE = 64L * 1024 * 1024

/** Both sizes from the original; empty = not possible. IOException = not reachable. */
private fun fromOriginal(fs: StoreFs, n: Node): Map<Int, ByteArray> {
    val b = when {
        Still.isVideo(n) -> {
            fs.chunk(n, 0)      // report network errors at once
            AviStill.picture(n.size, PhotoData.parts(fs, n), 1024) ?: PhotoData.still(fs, n, 1024)
        }
        AndroidThumbs.isImage(n.name, n.mime) && n.size in 1..MAX_IMAGE -> {
            val data = fs.openStream(n).use { it.readBytes() }
            try { AndroidThumbs.image { data.inputStream() } } catch (e: IOException) { null }
        }
        else -> null
    } ?: return emptyMap()
    return AndroidThumbs.jpegs(b)
}

/** [draw] makes the previews from the original, [light] measures the brightest spot of a finished one (0 to 255). */
open class PreviewMaker(
    private val http: () -> StoreHttp?,
    private val draw: (StoreFs, Node) -> Map<Int, ByteArray>,
    private val light: (ByteArray) -> Int,
) {
    /** Load and unpack at most two originals at the same time (memory). */
    private val slots = Semaphore(2)

    /** Previews made just now (both sizes): grid and large view ask shortly after each other. */
    private val made = object : LinkedHashMap<String, Map<Int, ByteArray>>(KEEP, 0.75f, true) {
        override fun removeEldestEntry(e: Map.Entry<String, Map<Int, ByteArray>>) = size > KEEP
    }
    private val busy = ConcurrentHashMap<String, CountDownLatch>()

    /** Files of which there is no (better) picture here. The app remembers them beyond a restart. */
    @Volatile var given = GivenUp(null, "")

    /** null = there is none and none can be made. IOException = not reachable at the moment, again later. */
    fun get(fs: StoreFs, n: Node, size: Int, mend: Boolean = true): ByteArray? {
        val b = try { fs.thumb(n, size) } catch (e: GeneralSecurityException) { null }      // damaged: make it again
        if (b == null || Still.none(n, b)) return make(fs, n, size)
        return (if (mend && black(n, size, b)) mend(fs, n, size) else null) ?: b
    }

    /** The NAS has none: make it from the original. */
    fun make(fs: StoreFs, n: Node, size: Int): ByteArray? = work(fs, n, size) { true }

    /** Is there nothing to see on the preview of a video, and has no better one been tried yet? */
    fun black(n: Node, size: Int, jpeg: ByteArray) = mayBeBlack(n, size, jpeg.size.toLong()) && light(jpeg) <= Still.BLACK

    /** The same without looking at it. Shared entries belong to the original: whoever shared it repairs that. */
    fun mayBeBlack(n: Node, size: Int, bytes: Long) = Still.suspect(size, bytes) && Still.isVideo(n) && n.src == null && !given.has(n.id)

    /** A better one than the black one. null = the old one stays: the video is black, or the NAS cannot be reached at the moment. */
    fun mend(fs: StoreFs, n: Node, size: Int): ByteArray? = try {
        work(fs, n, size) { pics -> (pics[256] ?: pics[size])?.let { light(it) > Still.BLACK } == true }
    } catch (e: IOException) { null }

    private fun work(fs: StoreFs, n: Node, size: Int, good: (Map<Int, ByteArray>) -> Boolean): ByteArray? {
        known(n.id)?.let { return it[size] }
        return alone(n.id) {
            known(n.id)?.let { return it[size] }
            if (given.has(n.id)) return null
            val pics = draw(fs, n)
            if (pics.isEmpty()) { given.add(n.id); return null }
            if (!good(pics)) { given.add(n.id, sure = true); return null }
            synchronized(made) { made[n.id] = pics }
            save(n, pics)
            pics[size]
        }
    }

    /** If somebody else asks for the same file, they wait instead of loading it too. */
    private inline fun <T> alone(id: String, block: () -> T): T {
        val mine = CountDownLatch(1)
        try {
            while (true) (busy.putIfAbsent(id, mine) ?: break).await()
            try {
                slots.acquire()
                try { return block() } finally { slots.release() }
            } finally { busy.remove(id); mine.countDown() }
        } catch (e: InterruptedException) { throw IOException("Abgebrochen.") }
    }

    private fun known(id: String) = synchronized(made) { made[id] }

    /** Signing out. */
    fun forget() { synchronized(made) { made.clear() }; given.clear() }

    /** Without the right to write or a network it stays at showing. Shared entries belong to the original. */
    private fun save(n: Node, pics: Map<Int, ByteArray>) {
        if (n.src != null) return
        val to = http() ?: return
        try { for ((s, jpg) in pics) to.putBytes("/api/store/nodes/${n.id}/thumbs/$s", E2e.sealRaw(n.fk, jpg, "thumb:${n.id}:$s")) }
        catch (e: IOException) { }
    }

    private companion object { const val KEEP = 16 }
}

/**
 * Files from which this phone cannot make a picture. Without this list it would load them again every time one scrolls past.
 * The first time it may have been the phone's fault (decoder busy), so one more try after the next start.
 * [by]: this app and this Android; with a new version of either the list starts from the beginning. [file] null = only until the app ends.
 */
class GivenUp(private val file: File?, private val by: String, private val most: Int = 5000) {
    private val times = LinkedHashMap<String, Int>()
    private val now = HashSet<String>()
    private var loaded = false

    @Synchronized fun has(id: String): Boolean { load(); return id in now || (times[id] ?: 0) >= ENOUGH }

    /** [sure]: it is the file's fault, do not try again. */
    @Synchronized fun add(id: String, sure: Boolean = false) {
        load()
        now += id
        times[id] = if (sure) ENOUGH else (times.remove(id) ?: 0) + 1
        while (times.size > most) times.remove(times.keys.first())
        val f = file ?: return
        try {
            val tmp = File(f.path + ".tmp")
            tmp.bufferedWriter().use { w -> w.write("$by\n"); times.forEach { (k, n) -> w.write("$k $n\n") } }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (e: IOException) { }
    }

    /** Signing out: nothing of the library stays. */
    @Synchronized fun clear() { times.clear(); now.clear(); loaded = true; file?.delete() }

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val lines = file?.takeIf { it.exists() }?.readLines() ?: return
            if (lines.firstOrNull() == by) for (l in lines.drop(1)) times[l.substringBefore(' ')] = l.substringAfter(' ').toIntOrNull() ?: continue
        } catch (e: IOException) { }
    }

    private companion object { const val ENOUGH = 2 }
}
