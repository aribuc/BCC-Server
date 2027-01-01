package de.bcc.fotos

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import java.io.File

/**
 * Cache keys of the NAS/store previews (Coil, memory + disk) in one place,
 * so that they can be removed completely again (photos that go into the locked folder).
 */
object ThumbKeys {
    /** All sizes under which a preview is stored; larger wishes end up at the largest (= original). */
    val SIZES = listOf(256, 1024, FULL)

    /** The original. */
    const val FULL = 2048

    /** Tile in full sharpness: the 1024 preview, unpacked at a fitting small size (only in memory; 1024 is on the disk). */
    const val TILE = 512

    /** Sizes of earlier versions (up to 1.0.30): still remove them, but create no new ones. */
    private val OLD = listOf(512)

    fun size(requested: Int): Int = SIZES.firstOrNull { requested <= it } ?: SIZES.last()

    /** Key as recommended in the API: id + mtime (+ size). */
    fun key(id: Long, mtime: Long, requested: Int): String = "nas:$id:$mtime:${size(requested)}"

    /** Memory key of the sharp tile; [prefix] cleans it up too. */
    fun tile(id: Long, mtime: Long): String = "nas:$id:$mtime:tile"

    /** Shared start of all keys of a node (for the memory cache). */
    fun prefix(id: Long): String = "nas:$id:"

    /**
     * All disk keys of a node: every size, with its mtime and with 0
     * (album covers only know the id).
     */
    fun all(id: Long, mtime: Long): List<String> =
        setOf(mtime, 0L).flatMap { m -> (SIZES + OLD).map { "nas:$id:$m:$it" } }

    /** Node and mtime from a key; null = not one from here. */
    fun of(key: String): Pair<Long, Long>? = key.split(':').takeIf { it.size == 4 && it[0] == "nas" }
        ?.let { (it[1].toLongOrNull() ?: return null) to (it[2].toLongOrNull() ?: return null) }
}

object ThumbCache {
    /**
     * One-time change: disk entries of older app versions have raw sizes or old mtimes as their key and
     * can no longer be removed when a photo is locked. [clear] empties the disk; [mark] only remembers it afterwards
     * (if emptying fails, it is tried again at the next start). Returns true if it was emptied now.
     */
    fun migrate(alreadyDone: Boolean, clear: () -> Unit, mark: () -> Unit): Boolean {
        if (alreadyDone) return false
        return try { clear(); mark(); true } catch (e: Exception) { false }
    }

    /** Empties the disk cache of the previews (blocks; not on the main thread). */
    fun clearDisk(c: Context) {
        SingletonImageLoader.get(c).diskCache?.clear()
        (c.applicationContext as App).originals.clear()
        clearClips(c)
    }

    /** The films from motion photos: all of them, they are back quickly the next time they are viewed. */
    private fun clearClips(c: Context) { java.io.File(c.cacheDir, "motion").deleteRecursively() }

    /** Removes only the cached previews: the NAS has new ones. */
    fun drop(loader: ImageLoader, originals: DiskCache, nodes: List<Pair<Long, Long>>) {
        loader.memoryCache?.let { mc ->
            val prefixes = nodes.map { ThumbKeys.prefix(it.first) }
            mc.keys.filter { k -> prefixes.any { k.key.startsWith(it) } }.forEach { mc.remove(it) }
        }
        for (dc in listOfNotNull(loader.diskCache, originals)) nodes.forEach { (id, mtime) -> ThumbKeys.all(id, mtime).forEach { dc.remove(it) } }
    }

    /** Removes all cached previews and copies for sharing/editing of these nodes. Blocks (disk). */
    fun forget(c: Context, nodes: List<Pair<Long, Long>>) {
        if (nodes.isEmpty()) return
        drop(SingletonImageLoader.get(c), (c.applicationContext as App).originals, nodes)
        nodes.forEach { (id, _) -> Handoff.forget(c, id) }
        clearClips(c)
        de.bcc.fotos.cloud.CloudLibrary.changed(c)   // also take it out of Android's photo picker
    }
}
