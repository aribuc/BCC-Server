package de.bcc.fotos.e2e

import de.bcc.fotos.data.uploadDir
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId

/**
 * Der geöffnete gesperrte Ordner: sein Schlüssel und die entschlüsselten Einträge – nur im Speicher, nie in einer Datei
 * oder im Index. [close] überschreibt Schlüssel und Dateischlüssel; danach ist die Sitzung unbrauchbar.
 */
class LockedSession(val key: SpaceKey) {
    /** Geht mit jedem gesperrten Foto mit: Der Server nimmt es nur, wenn es für den Ordner von heute verschlüsselt ist. */
    internal val pub: String by lazy { E2e.b64(E2e.publicFromScalar(key.d)) }
    private val nodes = LinkedHashMap<String, Node>()
    internal var seq = 0L
    internal var purged = 0L
    @Volatile var closed = false; private set

    @Synchronized fun files(): List<Node> = nodes.values.toList()
    @Synchronized fun node(id: String): Node? = nodes[id]
    @Synchronized internal fun put(n: Node) { nodes.put(n.id, n)?.takeIf { it !== n }?.fk?.fill(0) }
    @Synchronized internal fun drop(id: String) { nodes.remove(id)?.fk?.fill(0) }
    @Synchronized internal fun clear() { nodes.values.forEach { it.fk.fill(0) }; nodes.clear(); seq = 0; purged = 0 }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        clear()
        key.d.fill(0); key.kw.fill(0); key.nk.fill(0); key.fpKey.fill(0)
    }
}

/**
 * Lesen und Verschieben im gesperrten Ordner `locked:<person>` (Kotlin-Gegenstück zu store.ts: openLocked/syncLocked,
 * moveToLocked, moveFromLocked). Der normale Feed (ohne locked=1) bekommt gesperrte Fotos nur als leere Grabsteine;
 * diese Klasse holt sie mit `locked=1` in eine [LockedSession].
 */
class LockedStore(private val http: StoreHttp, private val me: String) {
    private val api = LockedApi(http, me)

    /** Holt die Änderungen des gesperrten Ordners in die Sitzung (beim Öffnen von 0 an). */
    suspend fun sync(s: LockedSession) {
        val sk = s.key
        while (!s.closed) {
            val from = s.seq
            val r = http.get("/api/store/changes?since=$from&locked=1")
            if (s.closed) return
            val p = r.optLong("purged")
            if (from > 0 && p > s.purged) { s.clear(); continue }
            if (from == 0L) s.purged = p
            val a = r.optJSONArray("nodes") ?: JSONArray()
            for (i in 0 until a.length()) {
                val x = a.getJSONObject(i)
                val id = x.getString("id")
                if (x.optString("space") != sk.id) { s.drop(id); continue }          // herausgeholt
                val n = decrypt(x, sk)
                if (n != null && n.deletedAt == null && !n.dir) s.put(n) else s.drop(id)
            }
            s.seq = r.getLong("seq")
            if (!r.optBoolean("more")) break
        }
    }

    /**
     * Eigene Fotos in den gesperrten Ordner. Zuerst kommt ihr SHA-256 in „backup-skip“ (die Sicherung lädt sie nicht
     * wieder hoch), erst danach werden sie verschoben (gleicher Inhalt, Schlüssel und Name neu verpackt).
     */
    suspend fun moveIn(s: LockedSession, own: SpaceKey, list: List<Node>) {
        if (s.closed) throw E2eException(0, "Bitte zuerst den gesperrten Ordner öffnen.")
        if (list.any { it.dir || it.space != own.id }) throw E2eException(400, "Nur eigene Fotos lassen sich sperren.")
        val pub = s.pub
        val shas = LockedApi.lockShas(list)          // ohne Prüfsumme fände die Sicherung das Foto nicht in „backup-skip“
        if (shas.isNotEmpty()) api.updateBackupSkip(own, add = shas)
        for (n in list) http.put("/api/store/nodes/${n.id}", body(n, s.key, null, n.name).put("skey", pub))
        sync(s)
    }

    /**
     * Zurück nach Galerie/JJJJ/MM des Aufnahmedatums (freier Name dort). Danach verlässt der SHA „backup-skip“, wenn kein
     * anderes gesperrtes Foto denselben Inhalt hat. [fs] = die normale Bibliothek (Zielordner).
     */
    suspend fun moveOut(s: LockedSession, own: SpaceKey, ids: List<String>, fs: StoreFs) {
        if (s.closed) throw E2eException(0, "Bitte zuerst den gesperrten Ordner öffnen.")
        // the hidden original of an edited photo last: until then its edited version is there
        val list = ids.mapNotNull { s.node(it) }.let { it + hiddenOriginals(it, s.files()) }
        val used = HashMap<Place, MutableSet<String>>()
        for (n in list) {
            val pl = fs.place(dirFor(n)) ?: fs.mkdirs(dirFor(n))
            val names = used.getOrPut(pl) { fs.children(pl.space, pl.dir).mapTo(HashSet()) { it.name.lowercase() } }
            val name = freeName(n.name, names)
            names += name.lowercase()
            http.put("/api/store/nodes/${n.id}", body(n, own, pl.dir, name))
        }
        val moved = list.mapTo(HashSet()) { it.id }
        val still = s.files().filter { it.id !in moved }.mapNotNullTo(HashSet()) { it.sha?.lowercase() }
        val out = list.mapNotNullTo(HashSet()) { it.sha?.lowercase() }.filter { it !in still }.toSet()
        if (out.isNotEmpty()) api.updateBackupSkip(own, remove = out)
        fs.sync(tidy = false)
        sync(s)
    }

    /** Vorschaubild (entschlüsselt, nur für den Speicher-Cache des Bildschirms); null = gibt es nicht. */
    fun thumb(n: Node, size: Int): ByteArray? = try {
        E2e.openRaw(n.fk, http.getBytes("/api/store/nodes/${n.id}/thumbs/$size"), "thumb:${n.id}:$size")
    } catch (e: E2eException) { if (e.code == 404) null else throw e }

    /** Der ganze Inhalt, Stück für Stück entschlüsselt (nichts bleibt zwischengespeichert). */
    fun openStream(n: Node): InputStream = object : InputStream() {
        private var next = 0
        private var buf = ByteArray(0)
        private var off = 0
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, o: Int, l: Int): Int {
            if (l == 0) return 0
            while (off >= buf.size) {
                if (next >= n.chunks) return -1
                val prefix = n.prefix ?: throw IOException("Datei ohne Schlüssel-Angaben.")
                buf.fill(0)
                buf = E2e.chunkOpen(n.fk, prefix, n.id, next, next == n.chunks - 1, http.getBytes("/api/store/nodes/${n.id}/chunks/$next"))
                next++; off = 0
            }
            val k = minOf(l, buf.size - off)
            System.arraycopy(buf, off, b, o, k); off += k
            return k
        }
        override fun close() { buf.fill(0) }
    }

    private fun body(n: Node, sk: SpaceKey, parent: String?, name: String): JSONObject {
        val meta = JSONObject(n.meta.toString()).put("n", name)
        return JSONObject().put("space", sk.id).put("parent", parent ?: JSONObject.NULL).put("kind", "file")
            .put("meta", E2e.seal(n.fk, meta.toString().toByteArray(Charsets.UTF_8), "meta:${n.id}"))
            .put("fkwrap", sk.wrapFk(n.id, n.fk)).put("fkwrap_kind", "rk")
            .put("size", E2e.roundSize(n.size)).put("chunks", n.chunks)
            .apply { n.sha?.let { put("fp", E2e.fp(sk.fpKey, StoreApi.unhex(it))) } }
    }

    private fun decrypt(r: JSONObject, sk: SpaceKey): Node? = try {
        val id = r.getString("id")
        val fk = sk.unwrapFk(id, r.getString("fkwrap"), r.optString("fkwrap_kind", "rk"))
        val m = JSONObject(String(E2e.open(fk, r.getString("meta"), "meta:$id"), Charsets.UTF_8))
        Node(id, r.getString("space"), null, r.getString("kind") == "dir", m.getString("n"), m.optLong("s", 0),
            m.optLong("m", r.optLong("updated_at")), m.optString("t").takeIf { it.isNotBlank() }, m.optString("h").takeIf { it.isNotBlank() },
            m.optString("np").takeIf { it.isNotBlank() }?.let { E2e.unb64(it) }, if (m.has("tk")) m.getLong("tk") else null,
            r.optString("by").takeIf { it.isNotBlank() && !r.isNull("by") },
            if (r.isNull("deleted_at")) null else r.getLong("deleted_at"), fk,
            r.optString("fp").takeIf { !r.isNull("fp") && it.isNotBlank() }, r.optInt("chunks"), r.optString("fkwrap_kind", "rk"),
            r.optLong("updated_at"), m, r.optLong("created_at"))
    } catch (e: Exception) { null }

    companion object {
        /** Aufnahmezeit in Unix-Sekunden: Fotodaten, sonst die Zeit aus dem Namen-Eintrag, sonst die Änderungszeit. */
        fun taken(n: Node): Long = n.meta.optJSONObject("x")?.optLong("taken")?.takeIf { it > 0 } ?: n.taken ?: n.mtime

        fun dirFor(n: Node, zone: ZoneId = ZoneId.systemDefault()): String =
            Instant.ofEpochSecond(taken(n)).atZone(zone).let { uploadDir(it.year, it.monthValue) }

        /** „bild.jpg“, sonst „bild (2).jpg“, „bild (3).jpg“ … ([used] klein geschrieben). */
        fun freeName(name: String, used: Set<String>): String {
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var out = name
            var i = 2
            while (out.lowercase() in used) out = "$stem (${i++})$ext"
            return out
        }
    }
}
