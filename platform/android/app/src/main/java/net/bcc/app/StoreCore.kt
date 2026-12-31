package net.bcc.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Byte calls of the store (NasApi in the app, a fake in tests). */
interface StoreHttp : Http {
    fun putBytes(path: String, data: ByteArray, len: Int = data.size)
    fun getBytes(path: String): ByteArray
}

/**
 * The decrypted copy as bytes, sealed by the app with the phone's key: the next start reads it instead of decrypting
 * every row again (seconds with 100 000 photos). Only a speed-up: missing, old or broken -> built from [IndexStore].
 */
interface NodeCache {
    fun load(): ByteArray?
    fun save(data: ByteArray)
    fun clear()
}

/** Local copy of the feed: the raw (still encrypted) node rows + the feed position. */
interface IndexStore {
    /** seq, purged (see /changes), rows */
    fun load(): Triple<Long, Long, List<JSONObject>>
    fun save(rows: List<JSONObject>, seq: Long, purged: Long)
    fun clear()
    /** The saved rows with these ids (e.g. to open them again once a key arrived). */
    fun rows(ids: Collection<String>): List<JSONObject> { val want = ids.toHashSet(); return load().third.filter { it.getString("id") in want } }
    /** seq, purged of the saved copy (without reading the rows). */
    fun position(): Pair<Long, Long> = load().let { it.first to it.second }
    /** Like [load], but hands the rows over in parts (keeps memory low with many entries); returns seq, purged. */
    fun loadInParts(part: Int, use: (List<JSONObject>) -> Unit): Pair<Long, Long> {
        val (s, p, rows) = load(); rows.chunked(part).forEach(use); return s to p
    }
}

/** Unfinished uploads (to resume after a restart): source key -> {id, fk, np, space, parent}. Kept sealed on the device. */
interface PendingStore {
    fun get(key: String): JSONObject?
    fun put(key: String, value: JSONObject?)
}

/** The file itself is the problem (unreadable, changed meanwhile), not the connection: a backup goes on with the next one. */
class FileTrouble(message: String, val unreadable: Boolean = false, cause: Throwable? = null) : IOException(message, cause)

/** Opens a file of the phone; what goes wrong while reading it is a [FileTrouble] (a missing file stays a FileNotFoundException). */
fun phoneFile(open: () -> InputStream): () -> InputStream = {
    fun <T> guard(read: () -> T): T = try { read() } catch (e: java.io.FileNotFoundException) { throw e }
        catch (e: Exception) { throw FileTrouble("Die Datei ist auf dem Handy nicht lesbar.", true, e) }
    val s = guard(open)
    object : InputStream() {
        override fun read() = guard { s.read() }
        override fun read(b: ByteArray, off: Int, len: Int) = guard { s.read(b, off, len) }
        override fun skip(n: Long) = guard { s.skip(n) }
        override fun close() = s.close()
    }
}

/** Preview pictures 256 and 1024 px as JPEG (Android: Bitmap / video frame); empty map = none. */
fun interface Thumbnailer {
    fun make(open: () -> InputStream, name: String, mime: String?): Map<Int, ByteArray>
}

/**
 * One decrypted entry of the store. The decrypted fields are kept as their JSON text ([metaText]): a parsed JSONObject per
 * entry costs about 700 bytes, too much for 100 000 photos.
 */
class Node(
    val id: String, val space: String, val parent: String?, val dir: Boolean, val name: String,
    val size: Long, val mtime: Long, val mime: String?, val sha: String?, val prefix: ByteArray?, val taken: Long?,
    val by: String?, val deletedAt: Long?, val fk: ByteArray, val fp: String?, val chunks: Int, val fkwrapKind: String,
    val updatedAt: Long,
    val metaText: String,
    val createdAt: Long = 0,
    /** Shared album entry: id of the original whose encrypted content it shares (content AAD uses that id). */
    val src: String? = null,
) {
    constructor(
        id: String, space: String, parent: String?, dir: Boolean, name: String, size: Long, mtime: Long, mime: String?, sha: String?,
        prefix: ByteArray?, taken: Long?, by: String?, deletedAt: Long?, fk: ByteArray, fp: String?, chunks: Int, fkwrapKind: String,
        updatedAt: Long, meta: JSONObject = JSONObject(), createdAt: Long = 0, src: String? = null,
    ) : this(id, space, parent, dir, name, size, mtime, mime, sha, prefix, taken, by, deletedAt, fk, fp, chunks, fkwrapKind, updatedAt,
        meta.toString(), createdAt, src)

    /** All decrypted fields (a fresh copy each time); other apps may add some (the gallery's photo data "x") - kept on rename/move. */
    val meta: JSONObject get() = JSONObject(metaText)
}

/** The id the content (chunks, previews) was sealed with: the original's for a shared album entry. */
fun Node.contentId() = src ?: id

/** Shared albums: an entry is the original's file key and meta sealed again under the album key (same as share.ts). */
object Share {
    /** Partnerfreigabe: a photo of mine as the gallery sees it. */
    data class PartnerPhoto(val id: String, val time: Long, val space: String, val archived: Boolean, val sha: String?, val media: Boolean)

    /** My own photos/videos from [since] on that are not in the album yet ([done] = their ids), oldest first (same as share.ts). */
    fun partnerTodo(list: List<PartnerPhoto>, own: String, since: Long, done: Set<String>, max: Int = 200): List<String> =
        list.filter { it.space == own && it.media && it.sha != null && !it.archived && it.time >= since && it.id !in done }
            .sortedWith(compareBy<PartnerPhoto> { it.time }.thenBy { it.id }).take(max).map { it.id }

    /** Encrypted album meta {"n": name, "a": Partnerfreigabe start (seconds)}; old albums may hold a plain name. */
    fun parseAlbumMeta(plain: String): Pair<String, Long?> = try {
        val o = JSONObject(plain)
        val a = o.opt("a")
        o.getString("n") to (if (a is Number && a.toDouble() >= 0) a.toLong() else null)
    } catch (e: Exception) { plain to null }

    /** Meta of a shared entry: without what points back into the own library (original of an edit, who hid it). */
    fun linkMeta(m: JSONObject): JSONObject {
        val out = JSONObject(m.toString())
        out.optJSONObject("x")?.let { x -> x.remove("orig"); x.remove("hiddenBy"); if (x.length() == 0) out.remove("x") }
        return out
    }

    /** Body of POST /api/store/nodes/<newId>/link. */
    fun linkBody(n: Node, sk: SpaceKey, newId: String): JSONObject {
        val sha = n.sha ?: throw IOException("Dieses Foto lässt sich nicht teilen.")
        val shaBytes = ByteArray(sha.length / 2) { sha.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return JSONObject().put("src", n.id).put("space", sk.id)
            .put("meta", E2e.seal(n.fk, linkMeta(n.meta).toString().toByteArray(Charsets.UTF_8), "meta:$newId"))
            .put("fkwrap", sk.wrapFk(newId, n.fk)).put("fp", E2e.fp(sk.fpKey, shaBytes))
    }
}

/** An album (gallery): name decrypted with the space's name key, items = node ids. */
class AlbumInfo(val id: String, val space: String, val owner: String, val name: String, val shared: Boolean, val cover: String?,
                val items: List<String>, /** Partnerfreigabe: my photos from this date (seconds) on go in by themselves. */ val auto: Long? = null)

/** Where a path lives: the space and the folder node (null = top of the space). */
data class Place(val space: String, val dir: String?)

/**
 * The encrypted store seen as a file tree with the paths the app used before:
 * "" = own files, "Familie/..." = family folder, "Handy-Backup/..." = phone backups (in the own space).
 */
/** The server's list of my shared albums and when it was asked for (System.nanoTime). */
class AlbumList(val spaces: Set<String>, val at: Long)

class StoreFs(private val http: StoreHttp, private val keys: () -> Map<String, SpaceKey>, private val me: String,
              private val index: IndexStore, private val pending: PendingStore, private val cache: NodeCache? = null,
              private val thumbs: Thumbnailer) {

    companion object {
        const val FAMILY = "Familie"
        const val BACKUP = "Handy-Backup"
        /** Photos of the BCC Gallerie (only shown there, like before). */
        const val GALLERY = "Galerie"
        const val TRASH_DAYS = 30
    }

    private val nodes = HashMap<String, Node>()
    /**
     * Every node row of the copy (also those this device cannot open): its space and a version that changes with each
     * new row. The encrypted rows themselves stay in [index] (in memory they cost about 2 KB each).
     */
    private class Row(val space: String, val ver: Long)
    private val rowsMap = HashMap<String, Row>()
    private var verNext = 0L
    /** node -> (favorite, archived) of this person; albums as they come from the feed (name still encrypted). */
    private val flagMap = HashMap<String, Pair<Boolean, Boolean>>()
    private val albumRaw = HashMap<String, JSONObject>()
    private var seq = 0L
    private var purgedSeen = 0L
    private var loaded = false
    private val syncLock = Mutex()
    /** (space, parent) -> entries; rebuilt after changes (folders with many files stay fast). */
    private var kids: HashMap<Pair<String, String?>, MutableList<Node>>? = null
        set(v) { field = v; shownMap.clear() }

    /** The entries of a folder by the name they are shown with; [other] = id -> shown name where that is not the real one. */
    private class Shown(val byName: Map<String, Node>, val other: Map<String, String>)
    private val shownMap = HashMap<Pair<String, String?>, Shown>()
    /** Nodes whose keys this device could not open (e.g. space key missing) - shown nowhere. */
    var unreadable = 0; private set
    private val decryptCount = java.util.concurrent.atomic.AtomicLong()
    /** How many rows were decrypted so far (checks: a refresh with the same keys must not decrypt everything again). */
    val decrypted: Long get() = decryptCount.get()

    private val ownSpace get() = "own:$me"
    /** Gallery: also shared albums (album:* spaces, feed with v=2). The BCC app leaves it off. */
    var sharedAlbums = false
    /** Shared albums I am in, as the server lists them (KeyManager.albumSpaces + albumsAt); null = not loaded yet -> nothing is dropped. */
    var albumList: () -> AlbumList? = { null }
    /** Row id ("a:<album>" for albums) -> when its feed page arrived (System.nanoTime; 0 = from the saved copy). */
    private val rowAt = HashMap<String, Long>()
    /** Entries of shared albums that left this device (removed, original locked, album left/deleted): caches can drop their previews. */
    var onGone: (List<Node>) -> Unit = {}

    // ---------------------------------------------------------------- feed
    /**
     * A photo that went into the locked folder: the feed (without locked=1) sends it as an empty deleted row; rows of a
     * locked space never stay in the normal copy. Dropped like a purged entry - not shown, not counted as unreadable.
     */
    private fun gone(r: JSONObject) = r.optString("space").startsWith("locked:") ||
        (!r.isNull("deleted_at") && r.optString("meta") == "" && r.optString("fkwrap") == "")

    /** One copy of strings that repeat across many entries (space, folder id, type, owner): saves memory with 100 000 photos. */
    private val strings = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun pool(v: String?): String? = v?.let { strings.putIfAbsent(it, it) ?: it }

    /** Pure crypto, no lock: may take long for many rows (e.g. the changeover) - the file list stays usable meanwhile. */
    private fun decrypt(r: JSONObject, ks: Map<String, SpaceKey>): Node? {
        val sk = ks[r.getString("space")] ?: return null
        val id = r.getString("id")
        decryptCount.incrementAndGet()
        return try {
            val fk = sk.unwrapFk(id, r.getString("fkwrap"), r.optString("fkwrap_kind", "rk"))
            val text = String(E2e.open(fk, r.getString("meta"), "meta:$id"), Charsets.UTF_8)
            val m = JSONObject(text)
            Node(id, pool(r.getString("space"))!!, pool(r.optString("parent").takeIf { !r.isNull("parent") && it.isNotEmpty() }),
                r.getString("kind") == "dir", m.getString("n"), m.optLong("s", 0), m.optLong("m", r.optLong("updated_at")),
                pool(m.optString("t").takeIf { it.isNotBlank() }), m.optString("h").takeIf { it.isNotBlank() },
                m.optString("np").takeIf { it.isNotBlank() }?.let { E2e.unb64(it) }, if (m.has("tk")) m.getLong("tk") else null,
                pool(r.optString("by").takeIf { it.isNotBlank() && !r.isNull("by") }),
                if (r.isNull("deleted_at")) null else r.getLong("deleted_at"), fk,
                r.optString("fp").takeIf { !r.isNull("fp") && it.isNotBlank() }, r.optInt("chunks"), pool(r.optString("fkwrap_kind", "rk"))!!,
                r.optLong("updated_at"), text, r.optLong("created_at"), r.optString("src").takeIf { !r.isNull("src") && it.isNotBlank() })
        } catch (e: Exception) { null }
    }

    /**
     * Decrypts outside the lock, then takes the results in quickly. [onlyIf]: row versions read before - skip rows that a
     * newer feed row replaced meanwhile (redecrypt runs beside the sync).
     */
    private fun apply(rows: List<JSONObject>, onlyIf: Map<String, Long>? = null, at: Long = 0L, ks: Map<String, SpaceKey> = keys()) {
        val dec = rows.map { r -> if (r.optString("_k").isEmpty() && !gone(r)) decrypt(r, ks) else null }
        val left = ArrayList<Node>()
        synchronized(this) {
            for ((i, r) in rows.withIndex()) {
                val id = r.getString("id")
                when (r.optString("_k")) {
                    "flag" -> { flagMap[r.getString("node")] = r.optBoolean("favorite") to r.optBoolean("archived"); continue }
                    "album" -> { if (r.optBoolean("deleted")) albumRaw.remove(r.getString("aid")) else albumRaw[r.getString("aid")] = r; rowAt[id] = at; continue }
                }
                if (gone(r)) { rowsMap.remove(id); nodes.remove(id)?.let { if (it.space.startsWith("album:")) left += it }; continue }
                if (onlyIf != null) { if (rowsMap[id]?.ver != onlyIf[id]) continue }
                else { rowsMap[id] = Row(pool(r.getString("space"))!!, verNext++); rowAt[id] = at }
                val n = dec[i]
                if (n == null) nodes.remove(id) else nodes[id] = n
            }
            kids = null
            if (rows.isNotEmpty()) dirty = true
        }
        if (left.isNotEmpty()) onGone(left)
    }

    /**
     * Brings the local copy up to date (call often; cheap when nothing changed).
     * [tidy] = false: skip the tidy-up after the changeover (screens call it so a folder opens at once; a background sync does it).
     */
    suspend fun sync(tidy: Boolean = true) {
        syncLock.withLock {
            syncLocked()
            val now = System.nanoTime()
            if (cache != null && dirty && (savedAt == null || now - savedAt!! > 20_000_000_000L)) { flushCache(); savedAt = now }
        }
        if (tidy && needsTidy() && tidying.compareAndSet(false, true)) {
            try { tidyAfterChangeover() } catch (e: CancellationException) { throw e } catch (e: Exception) { /* next sync tries again */ }
            finally { tidying.set(false) }
        }
    }

    private val tidying = AtomicBoolean(false)

    // ---------------------------------------------------------------- after the changeover of the old folders
    @Synchronized private fun needsTidy(): Boolean {
        val ks = keys()
        return nodes.values.any { it.fkwrapKind == "pub" && ks.containsKey(it.space) } ||
            albumRaw.values.any { it.optString("meta").startsWith("p.") && it.optString("owner") == me && ks.containsKey(it.getString("space")) } ||
            dupDirs().isNotEmpty()
    }

    /** Folders with the same name twice in one place (e.g. the app made "Handy-Backup" while the server moved the old one in). */
    @Synchronized private fun dupDirs(): List<List<Node>> =
        nodes.values.filter { it.dir && it.deletedAt == null }.groupBy { Triple(it.space, it.parent, it.name) }.values.filter { it.size > 1 }

    /**
     * Files the server moved in during the changeover carry a file key wrapped with the PUBLIC space key: this device
     * re-wraps them with the space key and adds the secret fingerprint (duplicates, "already backed up"). Album names the
     * server sealed for the space are sealed with the name key again. Folders made twice are merged (oldest stays).
     */
    suspend fun tidyAfterChangeover() {
        val ks = keys()
        val todo = synchronized(this) { nodes.values.filter { it.fkwrapKind == "pub" && ks.containsKey(it.space) } }
        for (part in todo.chunked(500)) {
            val items = JSONArray()
            for (n in part) items.put(JSONObject().put("id", n.id).put("fkwrap", ks[n.space]!!.wrapFk(n.id, n.fk))
                .apply { n.sha?.let { put("fp", fpOf(n.space, hexBytes(it))) } })
            http.post("/api/store/rewrap", JSONObject().put("items", items))
        }
        val albums = synchronized(this) { albumRaw.values.filter { it.optString("meta").startsWith("p.") && it.optString("owner") == me } }
        for (r in albums) {
            val sk = ks[r.getString("space")] ?: continue
            val id = r.getString("aid")
            val name = albumMeta(sk, id, r.getString("meta"))?.first ?: continue
            http.put("/api/store/albums/$id", JSONObject().put("space", sk.id)
                .put("meta", E2e.seal(sk.nk, JSONObject().put("n", name).toString().toByteArray(Charsets.UTF_8), "album:$id"))
                .put("shared", r.optBoolean("shared")).put("cover", r.optString("cover").takeIf { !r.isNull("cover") && it.isNotBlank() } ?: JSONObject.NULL))
        }
        for (g in dupDirs()) {
            val keep = g.minWithOrNull(compareBy<Node>({ it.createdAt }, { it.id }))!!
            for (d in g) if (d !== keep) {
                for (ch in children(d.space, d.id)) rewrite(ch, keep.space, keep.id)
                http.post("/api/store/delete", JSONObject().put("ids", JSONArray(listOf(d.id))))
            }
        }
        syncLock.withLock { syncLocked() }
    }

    private fun albumMeta(sk: SpaceKey, id: String, meta: String): Pair<String, Long?>? = try {
        val plain = if (meta.startsWith("p.")) E2e.eciesUnwrap(sk.priv, meta.substring(2), E2e.INFO_FK_PUB, "album:$id")
                    else E2e.open(sk.nk, meta, "album:$id")
        Share.parseAlbumMeta(String(plain, Charsets.UTF_8))
    } catch (e: Exception) { null }

    /** Loads the copy on this phone (snapshot, else the saved rows) without asking the server: shows the files at once. */
    suspend fun open() { syncLock.withLock { loadLocal() } }

    private fun loadLocal() {
        if (loaded) return
        if (!fromCache()) {
            val ks = keys()
            val (s, p) = index.loadInParts(2000) { apply(it, ks = ks) }
            seq = s; purgedSeen = p
            synchronized(this) { if (keysSeen == null) keysSeen = keyPrint(ks) }
        }
        loaded = true
    }

    private suspend fun syncLocked() {
        loadLocal()
        while (true) {
            val from = seq
            val r = http.get("/api/store/changes?since=$from" + if (sharedAlbums) "&v=2" else "")
            val p = r.optLong("purged")
            if (from > 0 && p > purgedSeen) {        // items were removed for good since my copy -> build it again
                index.clear(); cache?.clear()
                synchronized(this) { nodes.clear(); rowsMap.clear(); flagMap.clear(); albumRaw.clear(); rowAt.clear(); kids = null; seq = 0 }
                continue
            }
            if (from == 0L) purgedSeen = p
            val a = r.getJSONArray("nodes")
            val rows = (0 until a.length()).map { a.getJSONObject(it) } + extraRows(r)
            apply(rows, at = System.nanoTime())
            seq = r.getLong("seq")
            index.save(rows, seq, purgedSeen)
            if (!r.optBoolean("more")) break
        }
        prune()
        synchronized(this) { unreadable = rowsMap.size - nodes.size }
    }

    /**
     * Shared albums I left or that were deleted (no longer in the server's album list): entries and album leave memory
     * and the saved copy. Only rows that were here before the list was asked for: an album shared with me after that
     * is simply not in the list yet. Rows of a listed album whose key is not here yet stay (redecrypt opens them later).
     */
    private fun prune() {
        if (!sharedAlbums) return
        val known = albumList() ?: return                           // list not loaded yet: never drop anything
        val drop = ArrayList<JSONObject>()
        val left = ArrayList<Node>()
        synchronized(this) {
            for ((id, r) in rowsMap.entries.toList()) {
                val sp = r.space
                if (sp.startsWith("album:") && sp !in known.spaces && (rowAt[id] ?: 0L) < known.at) {
                    rowsMap.remove(id); rowAt.remove(id); nodes.remove(id)?.let { left += it }
                    drop += JSONObject().put("id", id).put("space", sp).put("meta", "").put("fkwrap", "").put("deleted_at", 1L)
                }
            }
            for ((aid, r) in albumRaw.entries.toList()) {
                val sp = r.optString("space")
                if (sp.startsWith("album:") && sp !in known.spaces && (rowAt["a:$aid"] ?: 0L) < known.at) {
                    albumRaw.remove(aid); rowAt.remove("a:$aid")
                    drop += JSONObject().put("id", "a:$aid").put("aid", aid).put("_k", "album").put("space", sp).put("deleted", true)
                }
            }
            if (drop.isNotEmpty()) { kids = null; dirty = true }
            unreadable = rowsMap.size - nodes.size
        }
        if (drop.isNotEmpty()) index.save(drop, seq, purgedSeen)
        if (left.isNotEmpty()) onGone(left)
    }

    // ---------------------------------------------------------------- snapshot (NodeCache)
    private var dirty = false
    private var savedAt: Long? = null

    /** Writes the decrypted copy to [cache] now (apps also call it when they go to the background). */
    fun flushCache() {
        val c = cache ?: return
        val bytes = synchronized(this) {
            if (!loaded) return
            dirty = false
            Snapshot.write(me, seq, purgedSeen, keysSeen ?: emptyMap(), rowsMap.mapValues { it.value.space }, nodes.values.toList(),
                flagMap, albumRaw.values.map { it.toString() })
        }
        try { c.save(bytes) } catch (e: Exception) { synchronized(this) { dirty = true } }
    }

    /** Start from the snapshot if it belongs to me and matches the saved rows; then opens rows of keys that came since. */
    private fun fromCache(): Boolean {
        val data = try { cache?.load() } catch (e: Exception) { null } ?: return false
        val (s, p) = index.position()
        val snap = try { Snapshot.read(data) } catch (e: Exception) { null }
        if (snap == null || snap.me != me || snap.seq != s || snap.purged != p || s == 0L) { cache?.clear(); return false }
        synchronized(this) {
            for ((id, sp) in snap.rows) rowsMap[id] = Row(pool(sp)!!, verNext++)
            for (n in snap.nodes) nodes[n.id] = n
            flagMap.putAll(snap.flags)
            for (a in snap.albums) JSONObject(a).let { albumRaw[it.getString("aid")] = it; rowAt[it.getString("id")] = 0L }
            for (id in rowsMap.keys) rowAt[id] = 0L
            keysSeen = snap.keys
            seq = s; purgedSeen = p; kids = null
            unreadable = rowsMap.size - nodes.size
        }
        loaded = true
        if (keyPrint(keys()) != snap.keys) redecrypt()                // keys came or went since the snapshot
        return true
    }

    /** Flags and albums of a feed page as rows of the local copy ("f:<node>", "a:<album>"). */
    private fun extraRows(r: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        r.optJSONArray("flags")?.let { f -> for (i in 0 until f.length()) f.getJSONObject(i).let { out += JSONObject(it.toString()).put("id", "f:" + it.getString("node")).put("_k", "flag") } }
        r.optJSONArray("albums")?.let { f -> for (i in 0 until f.length()) f.getJSONObject(i).let { out += JSONObject(it.toString()).put("aid", it.getString("id")).put("id", "a:" + it.getString("id")).put("_k", "album") } }
        return out
    }

    /** Space keys changed (e.g. family access arrived) -> decrypt again what could not be read before. */
    fun redecrypt() {
        val now = keyPrint(keys())
        val changed = synchronized(this) {
            val old = keysSeen
            keysSeen = now
            old?.let { o -> (now.keys + o.keys).filterTo(HashSet()) { now[it] != o[it] } }
        }
        if (changed != null && changed.isEmpty()) { prune(); return }    // same keys (every refresh): nothing to open again
        val vers = synchronized(this) { rowsMap.filter { changed == null || it.value.space in changed }.mapValues { it.value.ver } }
        for (part in vers.keys.chunked(2000)) apply(index.rows(part), onlyIf = vers)
        prune()
    }

    /** Space keys the copy was decrypted with (id -> key fingerprint); null = not known yet. */
    private var keysSeen: Map<String, Int>? = null
    private fun keyPrint(ks: Map<String, SpaceKey>) = ks.mapValues { it.value.d.contentHashCode() }

    // ---------------------------------------------------------------- paths
    @Synchronized fun children(space: String, dir: String?): List<Node> {
        val k = kids ?: HashMap<Pair<String, String?>, MutableList<Node>>().also { m ->
            for (n in nodes.values) if (n.deletedAt == null) m.getOrPut(n.space to n.parent) { ArrayList() } += n
            kids = m
        }
        return k[space to dir]?.toList() ?: emptyList()
    }

    /**
     * Names are encrypted, so the server cannot refuse two entries with the same name in one folder (renamed, moved, restored).
     * Everything here works with paths: the newest keeps the name, the others are called "name (2).txt", so each can be reached.
     * A "/" inside a name (from another device) would cut the path in two and is shown as "-".
     */
    @Synchronized private fun shown(space: String, dir: String?): Shown {
        val list = children(space, dir)
        return shownMap.getOrPut(space to dir) {
            val byName = LinkedHashMap<String, Node>()
            val other = HashMap<String, String>()
            val twice = ArrayList<Node>()
            for (n in list.sortedWith(compareByDescending<Node> { it.dir }.thenByDescending { it.updatedAt }.thenBy { it.id })) {
                val name = n.name.replace('/', '-').ifBlank { "Ohne Namen" }
                if (byName.putIfAbsent(name, n) != null) twice += n else if (name != n.name) other[n.id] = name
            }
            for (n in twice) {
                val name = n.name.replace('/', '-').ifBlank { "Ohne Namen" }
                val dot = if (n.dir) -1 else name.lastIndexOf('.')
                val (stem, end) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
                val free = generateSequence(2) { it + 1 }.map { "$stem ($it)$end" }.first { it !in byName }
                byName[free] = n; other[n.id] = free
            }
            Shown(byName, other)
        }
    }

    /** The name this entry is shown with (see [shown]). */
    private fun nameOf(n: Node): String = if (n.deletedAt != null) n.name else shown(n.space, n.parent).other[n.id] ?: n.name

    /** A file with this content fingerprint in the space (not deleted, optionally only below folder [under]), e.g. a photo that is already backed up. */
    @Synchronized fun findByFp(space: String, fp: String, under: String? = null): Node? = nodes.values.firstOrNull {
        it.space == space && it.fp == fp && it.deletedAt == null && !it.dir && alive(it) && (under == null || pathOf(it).startsWith("$under/"))
    }

    @Synchronized fun node(id: String): Node? = nodes[id]

    /** All files that are not in the trash (gallery: its photo list), and all ids incl. deleted ones. */
    @Synchronized fun files(): List<Node> = nodes.values.filter { !it.dir && it.deletedAt == null && alive(it) }
    @Synchronized fun allIds(): List<String> = nodes.keys.toList()

    /** "" -> own top, "Familie/a" -> family folder a, "Handy-Backup/x" -> own folder Handy-Backup/x. */
    fun place(path: String): Place? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        var space = ownSpace
        var rest = parts
        if (parts.firstOrNull() == FAMILY) { space = "family"; rest = parts.drop(1) }
        if (space !in keys()) return null
        var dir: String? = null
        for (p in rest) dir = (shown(space, dir).byName[p]?.takeIf { it.dir } ?: return null).id
        return Place(space, dir)
    }

    fun find(path: String): Node? {
        val parent = place(parentPath(path)) ?: return null
        val name = path.substringAfterLast('/')
        return shown(parent.space, parent.dir).byName[name]
    }

    @Synchronized fun pathOf(n: Node): String {
        val parts = ArrayList<String>()
        var cur: Node? = n
        while (cur != null) { parts += nameOf(cur); cur = cur.parent?.let { nodes[it] } }
        if (n.space == "family") parts += FAMILY
        return parts.reversed().joinToString("/")
    }

    /** Creates the folders of a path that are missing (photo sync: Handy-Backup/<phone>/Fotos/2026/11/26). */
    suspend fun mkdirs(path: String): Place {
        var cur = place("") ?: throw IOException("Verschlüsselung noch nicht bereit.")
        var sofar = ""
        for (p in path.split('/').filter { it.isNotEmpty() }) {
            val next = joinPath(sofar, p)
            cur = place(next) ?: run { mkdir(sofar, p); place(next) ?: throw IOException("Ordner fehlt.") }
            sofar = next
        }
        return cur
    }

    private fun parentPath(p: String) = p.substringBeforeLast('/', "")
    private fun joinPath(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"

    // ---------------------------------------------------------------- listing
    fun item(n: Node, withPath: Boolean = false) = Item(nameOf(n), n.dir, n.size, n.mtime, n.mime, if (withPath) pathOf(n) else null, n.by)

    /** Like the old NAS: the own top also shows "Familie" (the file view hides it there, the move dialog needs it). */
    fun list(path: String): List<Item> {
        val pl = place(path) ?: return emptyList()
        val l = children(pl.space, pl.dir).filter { !(path.isEmpty() && it.dir && (it.name == BACKUP || it.name == FAMILY || it.name == GALLERY)) }.map { item(it) }
        return if (path.isEmpty() && "family" in keys()) l + Item(FAMILY, true, 0, 0, null, null, null) else l
    }

    @Synchronized fun search(q: String): List<Item> {
        val needle = q.lowercase()
        return nodes.values.filter { it.deletedAt == null && it.name.lowercase().contains(needle) && alive(it) }
            .sortedByDescending { it.mtime }.take(500).map { item(it, true) }
    }

    /** All folders above are present and not deleted. */
    private fun alive(n: Node): Boolean {
        var p = n.parent
        while (p != null) { val x = nodes[p] ?: return false; if (x.deletedAt != null) return false; p = x.parent }
        return true
    }

    // ---------------------------------------------------------------- changes
    private fun metaJson(name: String, size: Long, mtime: Long, mime: String?, sha: String?, prefix: ByteArray?, taken: Long?) =
        JSONObject().put("n", name).apply {
            put("s", size); put("m", mtime)
            mime?.let { put("t", it) }; sha?.let { put("h", it) }; prefix?.let { put("np", E2e.b64(it)) }; taken?.let { put("tk", it) }
        }

    private fun body(id: String, space: String, parent: String?, dir: Boolean, fk: ByteArray, meta: JSONObject, size: Long, chunks: Int, fp: String?): JSONObject {
        val sk = keys()[space] ?: throw IOException("Kein Schlüssel für diesen Bereich.")
        return JSONObject().put("space", space).put("parent", parent ?: JSONObject.NULL).put("kind", if (dir) "dir" else "file")
            .put("meta", E2e.seal(fk, meta.toString().toByteArray(Charsets.UTF_8), "meta:$id")).put("fkwrap", sk.wrapFk(id, fk)).put("fkwrap_kind", "rk")
            .put("size", if (dir) 0 else E2e.roundSize(size)).put("chunks", chunks).apply { if (fp != null) put("fp", fp) }
    }

    /** A "/" is what separates folders in a path: a name with one could never be opened, renamed or deleted again. */
    private fun checkName(name: String) { if ('/' in name) throw IOException("Ein Name darf keinen Schrägstrich (/) enthalten.") }

    suspend fun mkdir(path: String, name: String) {
        checkName(name)
        val pl = place(path) ?: throw IOException("Ordner nicht gefunden.")
        if (children(pl.space, pl.dir).any { it.dir && it.name == name }) return
        val id = E2e.newId()
        http.put("/api/store/nodes/$id", body(id, pl.space, pl.dir, true, E2e.newKey(), metaJson(name, 0, System.currentTimeMillis() / 1000, null, null, null, null), 0, 0, null))
        sync()
    }

    private suspend fun rewrite(n: Node, space: String = n.space, parent: String? = n.parent, name: String = n.name, extra: JSONObject? = null) {
        val meta = (if (n.meta.length() > 0) JSONObject(n.meta.toString()) else metaJson(n.name, n.size, n.mtime, n.mime, n.sha, n.prefix, n.taken)).put("n", name)
        extra?.keys()?.forEach { meta.put(it, extra.get(it)) }
        val fp = if (space != n.space && n.sha != null) E2e.fp(keys()[space]!!.fpKey, hexBytes(n.sha)) else null
        http.put("/api/store/nodes/${n.id}", body(n.id, space, parent, n.dir, n.fk, meta, n.size, n.chunks, fp))
    }

    /** Adds or replaces decrypted fields (e.g. photo data found later); name, size and keys stay. */
    suspend fun updateMeta(n: Node, extra: JSONObject) {
        rewrite(n, extra = extra)
        sync()
    }

    suspend fun rename(path: String, name: String) {
        checkName(name)
        val n = find(path) ?: throw IOException("Nicht gefunden.")
        rewrite(n, name = name)
        sync()
    }

    suspend fun move(paths: List<String>, dest: String) {
        val to = place(dest) ?: throw IOException("Zielordner nicht gefunden.")
        for (p in paths) moveNode(find(p) ?: continue, to)
        sync()
    }

    /** Within a space only the parent changes; into the other space files get their key and name re-wrapped (content stays). */
    private suspend fun moveNode(n: Node, to: Place) {
        if (n.space == to.space || !n.dir) { rewrite(n, to.space, to.dir); return }
        val id = E2e.newId()          // folders can't change space on the server: new folder there, move the content, old one to the trash
        http.put("/api/store/nodes/$id", body(id, to.space, to.dir, true, E2e.newKey(), metaJson(n.name, 0, n.mtime, null, null, null, null), 0, 0, null))
        for (ch in children(n.space, n.id)) moveNode(ch, Place(to.space, id))
        http.post("/api/store/delete", JSONObject().put("ids", JSONArray(listOf(n.id))))
    }

    suspend fun delete(paths: List<String>) = deleteIds(paths.mapNotNull { find(it)?.id })

    /** To the trash (restorable for 30 days). */
    suspend fun deleteIds(ids: List<String>) {
        ids.chunked(1000).forEach { http.post("/api/store/delete", JSONObject().put("ids", JSONArray(it))) }
        sync()
    }

    // ---------------------------------------------------------------- trash
    @Synchronized fun trash(): List<TrashItem> = nodes.values.filter { n ->
        n.deletedAt != null && (n.parent == null || nodes[n.parent]?.deletedAt != n.deletedAt)
    }.sortedByDescending { it.deletedAt }.map { n ->
        TrashItem(n.id, n.name, n.parent?.let { nodes[it] }?.let { pathOf(it) } ?: (if (n.space == "family") FAMILY else ""),
            n.deletedAt!!, n.dir, n.size, n.deletedAt + TRASH_DAYS * 86400L)
    }

    suspend fun restore(id: String) { trashCall("/api/store/restore", listOf(id)) }
    suspend fun purge(id: String) { trashCall("/api/store/purge", listOf(id)) }
    suspend fun emptyTrash() { trashCall("/api/store/purge", trash().map { it.id }) }

    /**
     * The server takes a request as a whole or not at all. If another device (or the gallery) removed or restored one of the
     * items in the meantime (404/409), get the news and go on with those that are still in the trash. Returns how many were done.
     */
    private suspend fun trashCall(path: String, ids: List<String>): Int {
        var done = 0
        for (part in ids.distinct().chunked(1000)) {
            suspend fun send(list: List<String>) { http.post(path, JSONObject().put("ids", JSONArray(list))); done += list.size }
            try {
                send(part)
            } catch (e: ApiException) {
                if (e.code != 404 && e.code != 409) throw e
                sync()
                val left = synchronized(this) { part.filter { nodes[it]?.deletedAt != null } }
                if (left.size == part.size) throw e          // nothing changed: a real refusal
                if (left.isNotEmpty()) send(left)
            }
        }
        sync()
        return done
    }

    // ---------------------------------------------------------------- upload
    private fun hexBytes(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var got = 0
        while (got < buf.size) { val r = input.read(buf, got, buf.size - got); if (r < 0) break; got += r }
        return got
    }

    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        val tmp = ByteArray(64 * 1024)
        while (left > 0) {
            val s = input.skip(left)
            if (s > 0) { left -= s; continue }
            val r = input.read(tmp, 0, minOf(tmp.size.toLong(), left).toInt()); if (r < 0) throw FileTrouble("Die Datei hat sich beim Hochladen geändert."); left -= r
        }
    }

    /** SHA-256 of the whole content (first pass; the second pass encrypts). */
    fun hash(open: () -> InputStream): Pair<ByteArray, Long> {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var n = 0L
        open().use { s -> val buf = ByteArray(256 * 1024); while (true) { val r = s.read(buf); if (r < 0) break; md.update(buf, 0, r); n += r } }
        return md.digest() to n
    }

    fun fpOf(space: String, sha: ByteArray): String = E2e.fp(keys()[space]!!.fpKey, sha)

    /** SHA-256 (hex, lower case) of the photos in the locked folder: phones must not upload them again. Throws when it
     *  cannot be read (callers fail closed: no photo upload then). */
    suspend fun backupSkip(): Set<String> =
        StorePrefs.backupSkip(http, keys()[ownSpace] ?: throw ApiException(0, "Verschlüsselung noch nicht bereit."))

    /**
     * Which of these contents (SHA-256, hex) the spaces already hold ("already backed up"). Looks at the decrypted copy
     * first: files the server moved in during the changeover have no fingerprint until a device has tidied them up.
     */
    suspend fun known(spaces: List<String>, shas: Collection<String>): Set<String> {
        if (shas.isEmpty()) return emptySet()
        sync()
        val local = files().filter { it.space in spaces }.mapNotNullTo(HashSet()) { it.sha?.lowercase() }
        val out = shas.filterTo(HashSet()) { it.lowercase() in local }
        val ks = keys()
        for (sp in spaces) {
            if (ks[sp] == null) continue
            val byFp = shas.filter { it !in out }.associateBy { fpOf(sp, hexBytes(it)) }
            if (byFp.isEmpty()) break
            existing(sp, byFp.keys.toList()).mapNotNullTo(out) { byFp[it] }
        }
        return out
    }

    /** Which of these fingerprints the space already has. */
    suspend fun existing(space: String, fps: List<String>): Set<String> {
        if (fps.isEmpty()) return emptySet()
        val out = HashSet<String>()
        for (part in fps.chunked(2000)) {
            val a = http.post("/api/store/exists", JSONObject().put("space", space).put("fps", JSONArray(part))).getJSONArray("have")
            for (i in 0 until a.length()) out += a.getString(i)
        }
        return out
    }

    /**
     * Encrypts and uploads one file into folder `dir`. `key` identifies the source (resume after a restart).
     * A file with the same name in that folder goes to the trash afterwards (= replaced). Returns the new node id.
     * `stop` (checked before each chunk) ends it for good: the half file goes to the trash, no resume, CancellationException.
     */
    suspend fun upload(dir: String, name: String, mtime: Long, mime: String?, key: String, open: () -> InputStream,
                       taken: Long? = null, replace: Boolean = true, thumbs: Thumbnailer = this.thumbs,
                       hashed: Pair<ByteArray, Long>? = null, progress: (Long) -> Unit = {}, extra: JSONObject? = null,
                       stop: () -> Boolean = { false }): String {
        val pl = place(dir) ?: mkdirs(dir)
        val (sha, size) = hashed ?: hash(open)
        val fp = fpOf(pl.space, sha)
        val chunks = E2e.chunksFor(size)
        var p = pending.get(key)
        if (p != null && (p.optString("space") != pl.space || p.optString("h") != E2e.hex(sha))) { pending.put(key, null); p = null }
        val id: String; val fk: ByteArray; val prefix: ByteArray
        var missing: List<Int>
        if (p == null) {
            id = E2e.newId(); fk = E2e.newKey(); prefix = E2e.random(8)
            pending.put(key, JSONObject().put("id", id).put("fk", E2e.b64(fk)).put("np", E2e.b64(prefix)).put("space", pl.space).put("h", E2e.hex(sha)))
            val meta = metaJson(name, size, mtime, mime, E2e.hex(sha), prefix, taken)
            extra?.keys()?.forEach { meta.put(it, extra.get(it)) }
            http.put("/api/store/nodes/$id", body(id, pl.space, pl.dir, false, fk, meta, size, chunks, fp))
            try {
                thumbs.make(open, name, mime).forEach { (s, jpg) -> http.putBytes("/api/store/nodes/$id/thumbs/$s", E2e.sealRaw(fk, jpg, "thumb:$id:$s")) }
            } catch (e: Exception) { }   // no preview is not a reason to fail the upload
            missing = (0 until chunks).toList()
        } else {
            id = p.getString("id"); fk = E2e.unb64(p.getString("fk")); prefix = E2e.unb64(p.getString("np"))
            missing = try {
                val r = http.get("/api/store/nodes/$id")
                if (r.optBoolean("complete")) emptyList() else r.getJSONArray("missing").let { a -> (0 until a.length()).map { a.getInt(it) } }
            } catch (e: ApiException) {
                if (e.code == 404) { pending.put(key, null); return upload(dir, name, mtime, mime, key, open, taken, replace, thumbs, null, progress, extra, stop) }
                throw e
            }
        }
        if (missing.isNotEmpty()) open().use { s ->
            val buf = ByteArray(E2e.CHUNK)
            var pos = 0L
            for (n in missing.sorted()) {
                if (stop()) {
                    pending.put(key, null)
                    runCatching { http.post("/api/store/delete", JSONObject().put("ids", JSONArray(listOf(id)))) }
                    throw CancellationException("Hochladen abgebrochen.")
                }
                val start = n.toLong() * E2e.CHUNK
                skipFully(s, start - pos)
                val len = readFully(s, buf)
                pos = start + len
                val last = n == chunks - 1
                if (len == 0 || (!last && len != E2e.CHUNK)) throw FileTrouble("Die Datei hat sich beim Hochladen geändert.")
                http.putBytes("/api/store/nodes/$id/chunks/$n", E2e.chunkSeal(fk, prefix, id, n, last, buf, len))
                progress(minOf(size, (n + 1L) * E2e.CHUNK))
            }
        }
        pending.put(key, null)
        val old = if (replace) children(pl.space, pl.dir).filter { !it.dir && it.name == name && it.id != id }.map { it.id } else emptyList()
        if (old.isNotEmpty()) http.post("/api/store/delete", JSONObject().put("ids", JSONArray(old)))
        sync()
        return id
    }

    // ---------------------------------------------------------------- content
    private var lastChunk: Triple<String, Int, ByteArray>? = null

    /** Decrypted chunk n of a file (the last one read stays cached - players read in small steps). */
    fun chunk(n: Node, i: Int): ByteArray {
        lastChunk?.let { (id, k, b) -> if (id == n.id && k == i) return b }
        val prefix = n.prefix ?: throw IOException("Datei ohne Schlüssel-Angaben.")
        val plain = E2e.chunkOpen(n.fk, prefix, n.contentId(), i, i == n.chunks - 1, http.getBytes("/api/store/nodes/${n.id}/chunks/$i"))
        lastChunk = Triple(n.id, i, plain)
        return plain
    }

    /** Bytes from..to (inclusive) of a file's content, read chunk by chunk. */
    fun read(n: Node, from: Long, to: Long, out: (ByteArray, Int, Int) -> Unit) {
        var pos = from
        while (pos <= to) {
            val i = (pos / E2e.CHUNK).toInt()
            val b = chunk(n, i)
            val off = (pos - i.toLong() * E2e.CHUNK).toInt()
            val len = minOf(b.size - off.toLong(), to - pos + 1).toInt()
            if (len <= 0) break
            out(b, off, len)
            pos += len
        }
    }

    /** The whole decrypted content as a stream (chunk by chunk). */
    fun openStream(n: Node): InputStream = object : InputStream() {
        private var next = 0
        private var buf = ByteArray(0)
        private var off = 0
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, o: Int, l: Int): Int {
            if (l == 0) return 0
            while (off >= buf.size) { if (next >= n.chunks) return -1; buf = chunk(n, next++); off = 0 }
            val k = minOf(l, buf.size - off)
            System.arraycopy(buf, off, b, o, k); off += k
            return k
        }
    }

    // ---------------------------------------------------------------- favorites, albums (gallery)
    @Synchronized fun flags(id: String): Pair<Boolean, Boolean>? = flagMap[id]

    suspend fun setFlags(ids: List<String>, favorite: Boolean? = null, archived: Boolean? = null) {
        for (id in ids) http.post("/api/store/flags", JSONObject().put("id", id).apply { favorite?.let { put("favorite", it) }; archived?.let { put("archived", it) } })
        sync()
    }

    /** Albums whose name this device can read. */
    fun albums(): List<AlbumInfo> {
        val ks = keys()
        val rows = synchronized(this) { albumRaw.values.toList() }
        return rows.mapNotNull { r ->
            val id = r.getString("aid")
            val sk = ks[r.getString("space")] ?: return@mapNotNull null
            val (name, auto) = albumMeta(sk, id, r.getString("meta")) ?: return@mapNotNull null
            val its = r.optJSONArray("items")
            AlbumInfo(id, r.getString("space"), r.optString("owner"), name, r.optBoolean("shared"),
                r.optString("cover").takeIf { !r.isNull("cover") && it.isNotBlank() }, (0 until (its?.length() ?: 0)).map { its!!.getString(it) }, auto)
        }
    }

    /** Creates ([id] = null) or changes an album; returns its id. */
    suspend fun putAlbum(id: String?, space: String, name: String, shared: Boolean, cover: String? = null): String {
        val sk = keys()[space] ?: throw IOException("Kein Schlüssel für diesen Bereich.")
        val aid = id ?: E2e.newId()
        http.put("/api/store/albums/$aid", JSONObject().put("space", space)
            .put("meta", E2e.seal(sk.nk, JSONObject().put("n", name).toString().toByteArray(Charsets.UTF_8), "album:$aid"))
            .put("shared", shared).put("cover", cover ?: JSONObject.NULL))
        sync()
        return aid
    }

    suspend fun albumItems(id: String, add: List<String> = emptyList(), remove: List<String> = emptyList()) {
        http.put("/api/store/albums/$id/items", JSONObject().put("add", JSONArray(add)).put("remove", JSONArray(remove)))
        sync()
    }

    suspend fun deleteAlbum(id: String) { http.delete("/api/store/albums/$id"); sync() }

    fun thumb(n: Node, size: Int): ByteArray? = try {
        E2e.openRaw(n.fk, http.getBytes("/api/store/nodes/${n.id}/thumbs/$size"), "thumb:${n.contentId()}:$size")
    } catch (e: ApiException) { if (e.code == 404) null else throw e }

    // ---------------------------------------------------------------- shared albums (gallery; only family persons)
    /** Family persons with a BCC key (name, public key), without me. */
    suspend fun persons(): List<Pair<String, String>> {
        val a = http.get("/api/store/persons").getJSONArray("persons")
        return (0 until a.length()).map { a.getJSONObject(it).let { p -> p.getString("name") to p.getString("pub") } }
    }

    private fun albumKey(albumId: String) = keys()["album:$albumId"] ?: throw IOException("Album nicht gefunden.")
    private fun albumBody(sk: SpaceKey, albumId: String, name: String, auto: Long? = null) = JSONObject().put("space", sk.id).put("shared", true)
        .put("meta", E2e.seal(sk.nk, JSONObject().put("n", name).apply { auto?.let { put("a", it) } }.toString().toByteArray(Charsets.UTF_8), "album:$albumId"))

    private fun checkPeople(km: KeyManager, people: List<Pair<String, String>>) {
        for ((name, pub) in people) if (!km.trusted(name, pub)) throw IOException("Der Schlüssel von $name hat sich geändert.")
    }

    /** New shared album with these persons and photos; returns its id. */
    suspend fun createShared(km: KeyManager, name: String, people: List<Pair<String, String>>, ids: List<String>, auto: Long? = null): String {
        checkPeople(km, people)
        val me = km.identity ?: throw IOException("Schlüssel nicht bereit.")
        val albumId = E2e.newId()
        val (sk, pub) = SpaceKey.create("album:$albumId")
        http.post("/api/store/spaces", JSONObject().put("id", sk.id).put("pub", pub).put("wrap", sk.wrapFor(E2e.publicFromRaw(me.pubRaw))))
        http.put("/api/store/albums/$albumId", albumBody(sk, albumId, name, auto))
        km.syncSpaces()
        addPeople(km, albumId, people)
        addToShared(albumId, ids)
        return albumId
    }

    /** Shares photos into the album (never from the locked folder); returns how many are new there. */
    suspend fun addToShared(albumId: String, ids: List<String>): Int {
        val sk = albumKey(albumId)
        var added = 0
        for (id in ids) {
            val n = node(id) ?: continue
            if (n.dir || n.space.startsWith("locked:") || n.sha == null) continue
            val newId = E2e.newId()
            if (http.post("/api/store/nodes/$newId/link", Share.linkBody(n, sk, newId)).optBoolean("created")) added++
        }
        sync(tidy = false)
        return added
    }

    suspend fun addPeople(km: KeyManager, albumId: String, people: List<Pair<String, String>>) {
        checkPeople(km, people)
        val sk = albumKey(albumId)
        for ((name, pub) in people)
            http.post("/api/store/spaces/${sk.id}/grant", JSONObject().put("member", name).put("wrap", sk.wrapFor(E2e.publicFromRaw(E2e.unb64(pub)))))
        km.syncSpaces()
    }

    /** The owner takes a person out (the server refuses that person every later fetch). */
    suspend fun removePerson(albumId: String, name: String) {
        http.delete("/api/store/spaces/album:$albumId/members/${java.net.URLEncoder.encode(name, "UTF-8")}")
    }

    /** Leave an album someone else shared with me: its key and entries go from this device. */
    suspend fun leave(km: KeyManager, albumId: String) {
        removePerson(albumId, me)
        km.syncSpaces(); redecrypt(); sync(tidy = false)
    }

    /** Take shared entries out (own ones, or any as the owner): gone for everybody at once. */
    suspend fun removeEntries(ids: List<String>) {
        for (part in ids.chunked(1000)) http.post("/api/store/delete", JSONObject().put("ids", JSONArray(part)))
        sync(tidy = false)
    }

    /** Delete the whole shared album (owner only): entries and members go, the originals stay. */
    suspend fun deleteShared(km: KeyManager, albumId: String) {
        http.delete("/api/store/albums/$albumId")
        km.syncSpaces(); redecrypt(); sync(tidy = false)
    }

    suspend fun renameShared(albumId: String, name: String) {
        val auto = albums().firstOrNull { it.id == albumId }?.auto     // a Partnerfreigabe stays one
        http.put("/api/store/albums/$albumId", albumBody(albumKey(albumId), albumId, name, auto))
        sync(tidy = false)
    }

    /** Partnerfreigabe: puts my new photos into my auto albums ([list] = my photos as the gallery sees them). Returns how many. */
    suspend fun syncPartner(list: List<Share.PartnerPhoto>): Int {
        var added = 0
        for (a in albums()) {
            val since = a.auto ?: continue
            if (a.owner != me || !a.space.startsWith("album:")) continue
            val done = sharedItems(a.id).mapNotNullTo(HashSet()) { it.src }
            val ids = Share.partnerTodo(list, "own:$me", since, done)
            if (ids.isNotEmpty()) added += addToShared(a.id, ids)
        }
        return added
    }

    /** Entries of a shared album (not removed). */
    @Synchronized fun sharedItems(albumId: String): List<Node> =
        nodes.values.filter { it.space == "album:$albumId" && it.deletedAt == null }
}

/**
 * Personal settings (/api/store/prefs), sealed with the name key of the own space: seal(own.nk, json, "prefs:<key>").
 * Same format as the website (locked.ts sealPrefs) and the gallery. Writing uses the version check of the server
 * (expected seq; 409 = another device wrote meanwhile -> read again, apply the change to the newer value, at most 3 times).
 */
object StorePrefs {
    const val BACKUP_SKIP = "backup-skip"

    fun seal(own: SpaceKey, key: String, json: String, nonce: ByteArray = E2e.random(12)): String =
        E2e.b64(E2e.sealRaw(own.nk, json.toByteArray(Charsets.UTF_8), "prefs:$key", nonce))

    fun open(own: SpaceKey, key: String, blob: String): String = String(E2e.open(own.nk, blob, "prefs:$key"), Charsets.UTF_8)

    /** (value as JSON text or null, seq; 0 = not there). */
    suspend fun read(http: Http, own: SpaceKey, key: String): Pair<String?, Long> {
        val r = http.get("/api/store/prefs")
        val p = r.optJSONObject("prefs")
        val blob = if (p == null || !p.has(key) || p.isNull(key)) null else p.getString(key).takeIf { it.isNotEmpty() }
        return (blob?.let { open(own, key, it) }) to (r.optJSONObject("seqs")?.optLong(key, 0L) ?: 0L)
    }

    /** [change] gets the current JSON text (null = none) and returns the new one, or null = nothing to write. */
    suspend fun update(http: Http, own: SpaceKey, key: String, change: (String?) -> String?): String? =
        cas({ read(http, own, key) }, { v, seq ->
            try { http.put("/api/store/prefs/$key", JSONObject().put("blob", seal(own, key, v)).put("seq", seq)); true }
            catch (e: ApiException) { if (e.code == 409) false else throw e }
        }, change)

    /** Read - change - write with an expected version, again on a conflict (write = false), at most [tries] times. */
    suspend fun <T> cas(read: suspend () -> Pair<T?, Long>, write: suspend (T, Long) -> Boolean, change: (T?) -> T?, tries: Int = 3): T? {
        repeat(tries) {
            val (cur, seq) = read()
            val next = change(cur) ?: return cur
            if (write(next, seq)) return next
        }
        throw ApiException(409, "Die Einstellung wurde gleichzeitig auf einem anderen Gerät geändert – bitte noch einmal versuchen.")
    }

    fun parseShas(json: String?): Set<String> {
        val a = JSONArray(json ?: return emptySet())
        return (0 until a.length()).mapTo(LinkedHashSet()) { a.getString(it).lowercase() }
    }

    suspend fun backupSkip(http: Http, own: SpaceKey): Set<String> = parseShas(read(http, own, BACKUP_SKIP).first)
}

/** Binary form of the decrypted copy for [NodeCache] (sealed by the app; this is only the layout). */
internal object Snapshot {
    private const val MAGIC = 0x42434331                // "BCC1"

    class Data(val me: String, val seq: Long, val purged: Long, val keys: Map<String, Int>, val rows: Map<String, String>,
               val nodes: List<Node>, val flags: Map<String, Pair<Boolean, Boolean>>, val albums: List<String>)

    fun write(me: String, seq: Long, purged: Long, keys: Map<String, Int>, rows: Map<String, String>, nodes: List<Node>,
              flags: Map<String, Pair<Boolean, Boolean>>, albums: List<String>): ByteArray {
        val bo = java.io.ByteArrayOutputStream(nodes.size * 400 + 1024)
        val o = java.io.DataOutputStream(java.io.BufferedOutputStream(bo, 1 shl 16))
        fun str(v: String) { val b = v.toByteArray(Charsets.UTF_8); o.writeInt(b.size); o.write(b) }
        fun ostr(v: String?) { o.writeBoolean(v != null); if (v != null) str(v) }
        fun bytes(v: ByteArray?) { o.writeInt(v?.size ?: -1); if (v != null) o.write(v) }
        fun olong(v: Long?) { o.writeBoolean(v != null); if (v != null) o.writeLong(v) }
        o.writeInt(MAGIC); str(me); o.writeLong(seq); o.writeLong(purged)
        o.writeInt(keys.size); for ((k, v) in keys) { str(k); o.writeInt(v) }
        o.writeInt(rows.size); for ((k, v) in rows) { str(k); str(v) }
        o.writeInt(nodes.size)
        for (n in nodes) {
            str(n.id); str(n.space); ostr(n.parent); o.writeBoolean(n.dir); str(n.name); o.writeLong(n.size); o.writeLong(n.mtime)
            ostr(n.mime); ostr(n.sha); bytes(n.prefix); olong(n.taken); ostr(n.by); olong(n.deletedAt); bytes(n.fk); ostr(n.fp)
            o.writeInt(n.chunks); str(n.fkwrapKind); o.writeLong(n.updatedAt); str(n.metaText); o.writeLong(n.createdAt); ostr(n.src)
        }
        o.writeInt(flags.size); for ((k, v) in flags) { str(k); o.writeBoolean(v.first); o.writeBoolean(v.second) }
        o.writeInt(albums.size); for (a in albums) str(a)
        o.flush()
        return bo.toByteArray()
    }

    fun read(data: ByteArray): Data {
        val i = java.io.DataInputStream(java.io.ByteArrayInputStream(data))
        val pool = HashMap<String, String>()
        fun str(): String { val n = i.readInt(); require(n in 0..data.size); val b = ByteArray(n); i.readFully(b); return String(b, Charsets.UTF_8) }
        fun pstr(): String = str().let { pool.getOrPut(it) { it } }
        fun ostr(p: Boolean = false): String? = if (i.readBoolean()) (if (p) pstr() else str()) else null
        fun bytes(): ByteArray? { val n = i.readInt(); if (n < 0) return null; require(n <= data.size); return ByteArray(n).also { i.readFully(it) } }
        fun olong(): Long? = if (i.readBoolean()) i.readLong() else null
        require(i.readInt() == MAGIC)
        val me = str(); val seq = i.readLong(); val purged = i.readLong()
        val keys = HashMap<String, Int>(); repeat(i.readInt()) { keys[str()] = i.readInt() }
        val rows = HashMap<String, String>(); repeat(i.readInt()) { rows[str()] = pstr() }
        val count = i.readInt()
        val nodes = ArrayList<Node>(count)
        repeat(count) {
            nodes += Node(str(), pstr(), ostr(true), i.readBoolean(), str(), i.readLong(), i.readLong(), ostr(true), ostr(), bytes(),
                olong(), ostr(true), olong(), bytes()!!, ostr(), i.readInt(), pstr(), i.readLong(), str(), i.readLong(), ostr())
        }
        val flags = HashMap<String, Pair<Boolean, Boolean>>(); repeat(i.readInt()) { flags[str()] = i.readBoolean() to i.readBoolean() }
        val albums = ArrayList<String>(); repeat(i.readInt()) { albums += str() }
        return Data(me, seq, purged, keys, rows, nodes, flags, albums)
    }
}
