package de.bcc.fotos

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import java.io.File

/**
 * Cache-Schlüssel der NAS-/Store-Vorschaubilder (Coil, Speicher + Platte) an einer Stelle,
 * damit sie sich wieder vollständig entfernen lassen (Fotos, die in den gesperrten Ordner gehen).
 */
object ThumbKeys {
    /** Alle Größen, unter denen ein Vorschaubild abgelegt wird; größere Wünsche landen bei der größten (= Original). */
    val SIZES = listOf(256, 1024, FULL)

    /** Das Original. */
    const val FULL = 2048

    /** Kachel in voller Schärfe: die 1024er-Vorschau, passend klein entpackt (nur im Speicher; auf der Platte liegt 1024). */
    const val TILE = 512

    /** Größen früherer Versionen (bis 1.0.30): noch entfernen, aber nicht mehr anlegen. */
    private val OLD = listOf(512)

    fun size(requested: Int): Int = SIZES.firstOrNull { requested <= it } ?: SIZES.last()

    /** Schlüssel wie in der API empfohlen: id + mtime (+ Größe). */
    fun key(id: Long, mtime: Long, requested: Int): String = "nas:$id:$mtime:${size(requested)}"

    /** Speicher-Schlüssel der scharfen Kachel; [prefix] räumt ihn mit weg. */
    fun tile(id: Long, mtime: Long): String = "nas:$id:$mtime:tile"

    /** Gemeinsamer Anfang aller Schlüssel eines Knotens (für den Speicher-Cache). */
    fun prefix(id: Long): String = "nas:$id:"

    /**
     * Alle Platten-Schlüssel eines Knotens: jede Größe, mit seiner mtime und mit 0
     * (Album-Titelbilder kennen nur die id).
     */
    fun all(id: Long, mtime: Long): List<String> =
        setOf(mtime, 0L).flatMap { m -> (SIZES + OLD).map { "nas:$id:$m:$it" } }

    /** Knoten und mtime aus einem Schlüssel; null = keiner von hier. */
    fun of(key: String): Pair<Long, Long>? = key.split(':').takeIf { it.size == 4 && it[0] == "nas" }
        ?.let { (it[1].toLongOrNull() ?: return null) to (it[2].toLongOrNull() ?: return null) }
}

object ThumbCache {
    /**
     * Einmalige Umstellung: Platten-Einträge älterer App-Versionen tragen rohe Größen oder alte mtimes als Schlüssel und
     * lassen sich beim Sperren eines Fotos nicht mehr entfernen. [clear] leert die Platte; [mark] merkt es sich erst danach
     * (schlägt das Leeren fehl, wird beim nächsten Start neu versucht). Liefert true, wenn jetzt geleert wurde.
     */
    fun migrate(alreadyDone: Boolean, clear: () -> Unit, mark: () -> Unit): Boolean {
        if (alreadyDone) return false
        return try { clear(); mark(); true } catch (e: Exception) { false }
    }

    /** Leert den Platten-Cache der Vorschaubilder (Blockiert; nicht im Hauptthread). */
    fun clearDisk(c: Context) {
        SingletonImageLoader.get(c).diskCache?.clear()
        (c.applicationContext as App).originals.clear()
        clearClips(c)
    }

    /** Die Filme aus Bewegungsfotos: alle, sie sind beim nächsten Ansehen schnell wieder da. */
    private fun clearClips(c: Context) { java.io.File(c.cacheDir, "motion").deleteRecursively() }

    /** Entfernt nur die zwischengespeicherten Vorschaubilder: das NAS hat neue. */
    fun drop(loader: ImageLoader, originals: DiskCache, nodes: List<Pair<Long, Long>>) {
        loader.memoryCache?.let { mc ->
            val prefixes = nodes.map { ThumbKeys.prefix(it.first) }
            mc.keys.filter { k -> prefixes.any { k.key.startsWith(it) } }.forEach { mc.remove(it) }
        }
        for (dc in listOfNotNull(loader.diskCache, originals)) nodes.forEach { (id, mtime) -> ThumbKeys.all(id, mtime).forEach { dc.remove(it) } }
    }

    /** Entfernt alle zwischengespeicherten Vorschaubilder und Teilen-/Bearbeiten-Kopien dieser Knoten. Blockiert (Platte). */
    fun forget(c: Context, nodes: List<Pair<Long, Long>>) {
        if (nodes.isEmpty()) return
        drop(SingletonImageLoader.get(c), (c.applicationContext as App).originals, nodes)
        nodes.forEach { (id, _) -> Handoff.forget(c, id) }
        clearClips(c)
        de.bcc.fotos.cloud.CloudLibrary.changed(c)   // auch aus der Android-Fotoauswahl nehmen
    }
}
