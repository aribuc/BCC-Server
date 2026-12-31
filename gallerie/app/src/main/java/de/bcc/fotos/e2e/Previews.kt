package de.bcc.fotos.e2e

import de.bcc.fotos.avi.AviStill
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore

/**
 * Vorschaubilder für die Anzeige. Fehlt die Vorschau auf dem NAS (Programme ohne Vorschau für HEIC oder Videos, abgebrochenes
 * Hochladen) oder ist auf der eines Videos nichts zu sehen, macht das Handy sie aus dem Original und legt sie verschlüsselt
 * dazu – dann ist sie für alle Geräte da.
 */
object Previews : PreviewMaker({ GalleryKeys.http }, ::fromOriginal, Still::light)

private const val MAX_IMAGE = 64L * 1024 * 1024

/** Beide Größen aus dem Original; leer = geht nicht. IOException = nicht erreichbar. */
private fun fromOriginal(fs: StoreFs, n: Node): Map<Int, ByteArray> {
    val b = when {
        Still.isVideo(n) -> {
            fs.chunk(n, 0)      // Netzfehler gleich melden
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

/** [draw] macht die Vorschaubilder aus dem Original, [light] misst die hellste Stelle eines fertigen (0 bis 255). */
open class PreviewMaker(
    private val http: () -> StoreHttp?,
    private val draw: (StoreFs, Node) -> Map<Int, ByteArray>,
    private val light: (ByteArray) -> Int,
) {
    /** Höchstens zwei Originale gleichzeitig laden und entpacken (Speicher). */
    private val slots = Semaphore(2)

    /** Eben gemachte Vorschauen (beide Größen): Raster und große Ansicht fragen kurz nacheinander. */
    private val made = object : LinkedHashMap<String, Map<Int, ByteArray>>(KEEP, 0.75f, true) {
        override fun removeEldestEntry(e: Map.Entry<String, Map<Int, ByteArray>>) = size > KEEP
    }
    private val busy = ConcurrentHashMap<String, CountDownLatch>()

    /** Dateien, von denen es hier kein (besseres) Bild gibt. Die App merkt sie sich über den Neustart hinaus. */
    @Volatile var given = GivenUp(null, "")

    /** null = es gibt keine und es lässt sich keine machen. IOException = gerade nicht erreichbar, später noch einmal. */
    fun get(fs: StoreFs, n: Node, size: Int, mend: Boolean = true): ByteArray? {
        val b = try { fs.thumb(n, size) } catch (e: GeneralSecurityException) { null }      // beschädigt: neu machen
        if (b == null || Still.none(n, b)) return make(fs, n, size)
        return (if (mend && black(n, size, b)) mend(fs, n, size) else null) ?: b
    }

    /** Das NAS hat keine: aus dem Original machen. */
    fun make(fs: StoreFs, n: Node, size: Int): ByteArray? = work(fs, n, size) { true }

    /** Ist auf der Vorschau eines Videos nichts zu sehen, und wurde noch keine bessere versucht? */
    fun black(n: Node, size: Int, jpeg: ByteArray) = mayBeBlack(n, size, jpeg.size.toLong()) && light(jpeg) <= Still.BLACK

    /** Dasselbe, ohne sie anzusehen. Geteilte Einträge gehören dem Original: das bessert, wer es geteilt hat. */
    fun mayBeBlack(n: Node, size: Int, bytes: Long) = Still.suspect(size, bytes) && Still.isVideo(n) && n.src == null && !given.has(n.id)

    /** Eine bessere als die schwarze. null = es bleibt bei der alten: das Video ist schwarz, oder das NAS ist gerade nicht erreichbar. */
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

    /** Fragt noch jemand nach derselben Datei, wartet er, statt sie auch zu laden. */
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

    /** Abmelden. */
    fun forget() { synchronized(made) { made.clear() }; given.clear() }

    /** Ohne Schreibrecht oder Netz bleibt es bei der Anzeige. Geteilte Einträge gehören dem Original. */
    private fun save(n: Node, pics: Map<Int, ByteArray>) {
        if (n.src != null) return
        val to = http() ?: return
        try { for ((s, jpg) in pics) to.putBytes("/api/store/nodes/${n.id}/thumbs/$s", E2e.sealRaw(n.fk, jpg, "thumb:${n.id}:$s")) }
        catch (e: IOException) { }
    }

    private companion object { const val KEEP = 16 }
}

/**
 * Dateien, aus denen dieses Handy kein Bild machen kann. Ohne diese Liste lüde es sie bei jedem Vorbeiscrollen wieder.
 * Beim ersten Mal kann es am Handy gelegen haben (Decoder belegt), deshalb nach dem nächsten Start noch ein Versuch.
 * [by]: diese App und dieses Android; mit einer neuen Fassung davon fängt die Liste von vorn an. [file] null = nur bis zum Ende der App.
 */
class GivenUp(private val file: File?, private val by: String, private val most: Int = 5000) {
    private val times = LinkedHashMap<String, Int>()
    private val now = HashSet<String>()
    private var loaded = false

    @Synchronized fun has(id: String): Boolean { load(); return id in now || (times[id] ?: 0) >= ENOUGH }

    /** [sure]: das liegt an der Datei, nicht noch einmal versuchen. */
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

    /** Abmelden: nichts von der Bibliothek bleibt. */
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
