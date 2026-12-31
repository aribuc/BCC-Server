package de.bcc.fotos.e2e

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import de.bcc.fotos.data.editPlan
import de.bcc.fotos.data.editedName
import de.bcc.fotos.data.frameName
import de.bcc.fotos.data.Album
import de.bcc.fotos.data.ApiException
import de.bcc.fotos.data.GALLERY_ROOT
import de.bcc.fotos.data.LibraryCache
import de.bcc.fotos.data.NasApi
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.FreeProof
import de.bcc.fotos.data.NasTrash
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.ProofNode
import de.bcc.fotos.data.computeFreeProof
import de.bcc.fotos.data.PhotoApi
import de.bcc.fotos.data.SPACE_FAMILY
import de.bcc.fotos.data.SPACE_OWN
import de.bcc.fotos.data.SPACE_SHARED
import de.bcc.fotos.data.SPACE_PHONE
import de.bcc.fotos.data.Uploaded
import de.bcc.fotos.data.Usage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** Raum der Gallerie-eigenen Fotos (`Galerie/...` in den eigenen Dateien), wie ihn die alte Foto-API nannte. */
const val SPACE_GALLERY = "gallery"

/**
 * Die Gallerie auf dem Ende-zu-Ende-verschlüsselten Speicher: Fotos, Namen und Fotodaten sind nur hier auf dem Handy
 * lesbar. Die Gallerie arbeitet weiter mit Zahlen-ids – sie werden stabil aus den Store-ids abgeleitet ([lid]).
 */
class StoreApi(
    private val c: Context, private val fs: StoreFs, private val me: String, private val legacy: NasApi,
    private val http: () -> StoreHttp? = { null }, private val ownKey: () -> SpaceKey? = { null },
    private val keys: () -> KeyManager? = { null },
) : PhotoApi {
    override val encrypted = true
    private val own get() = "own:$me"

    private val ids = ConcurrentHashMap<Long, String>()

    private fun nid(l: Long): String? = ids[l] ?: run { for (id in fs.allIds()) ids.putIfAbsent(lid(id), id); ids[l] }
    private fun nodeOf(l: Long): Node? = nid(l)?.let { fs.node(it) }

    /** Store-Fehler wie die der alten API melden (401 -> abmelden, sonst die deutsche Meldung des Servers). */
    private fun <T> io(block: suspend () -> T): T = try {
        runBlocking { block() }
    } catch (e: E2eException) {
        throw ApiException(e.code, e.message ?: "Das NAS antwortet mit Fehler ${e.code}.")
    }

    private fun spaceOf(n: Node, path: String) = when {
        n.space == "family" -> SPACE_FAMILY
        n.space.startsWith("album:") -> SPACE_SHARED
        path.startsWith("$GALLERY_ROOT/") -> SPACE_GALLERY
        path.startsWith("${StoreFs.BACKUP}/") -> SPACE_PHONE
        else -> SPACE_OWN
    }

    private fun visible(n: Node) = (n.space == own || n.space == "family") && isMedia(n.name, n.mime)

    /**
     * Fertige Einträge je Node (gleiches Objekt = unverändert): die Fotodaten (x) werden nur einmal gelesen, nicht bei jedem
     * Abgleich für alle 100 000 Fotos. Ein geänderter Eintrag ist ein neues Node-Objekt; das alte fällt von selbst heraus.
     */
    private val mediaMemo = java.util.WeakHashMap<Node, NasMedia>()

    fun media(n: Node): NasMedia {
        val path = fs.pathOf(n)
        val f = fs.flags(n.id)
        val fav = f?.first ?: false
        val arch = f?.second ?: false
        synchronized(mediaMemo) { mediaMemo[n] }?.let { m ->
            if (m.path == path && m.favorite == fav && m.archived == arch) return m
            return m.copy(path = path, space = spaceOf(n, path), favorite = fav, archived = arch).also { synchronized(mediaMemo) { mediaMemo[n] = it } }
        }
        return mediaOf(n, path, fav, arch).also { synchronized(mediaMemo) { mediaMemo[n] = it } }
    }

    private fun mediaOf(n: Node, path: String, fav: Boolean, arch: Boolean): NasMedia {
        val x = n.meta.optJSONObject("x")
        fun num(k: String) = x?.optDouble(k)?.takeIf { !it.isNaN() }
        return NasMedia(
            id = lid(n.id).also { ids.putIfAbsent(it, n.id) }, path = path, space = spaceOf(n, path), name = n.name, size = n.size,
            mtime = n.mtime, sha256 = n.sha, kind = if (AndroidThumbs.isVideo(n.name, n.mime)) "video" else "image",
            mime = n.mime ?: mimeOf(n.name) ?: "",
            taken = x?.optLong("taken")?.takeIf { it > 0 } ?: n.taken, tz = x?.optString("tz")?.takeIf { it.isNotBlank() },
            width = x?.optInt("w")?.takeIf { it > 0 }, height = x?.optInt("h")?.takeIf { it > 0 },
            duration = num("dur")?.takeIf { it > 0 }, lat = num("lat"), lon = num("lon"),
            camera = x?.optString("cam")?.takeIf { it.isNotBlank() }, added = n.createdAt,
            favorite = fav, archived = arch,
            orig = storeRef(x, "orig"), hiddenBy = storeRef(x, "hiddenBy"), edit = x?.optJSONObject("edit")?.toString(),
            by = n.by,
            place = x?.optString("place")?.takeIf { it.isNotBlank() }, desc = x?.optString("desc")?.takeIf { it.isNotBlank() },
            color = x?.optInt("col", -1)?.takeIf { it in 0..0xFFFFFF },
        )
    }

    /** Store-Id in x (bearbeitete Fassung ↔ Original) als lokale Id. */
    private fun storeRef(x: JSONObject?, k: String): Long? =
        x?.optString(k)?.takeIf { it.isNotEmpty() }?.let { id -> lid(id).also { ids.putIfAbsent(it, id) } }

    /** Ändert Felder in x (null = Feld weg); der Rest der Metadaten bleibt. */
    private suspend fun updateX(n: Node, patch: Map<String, Any?>) {
        val x = n.meta.optJSONObject("x")?.let { JSONObject(it.toString()) } ?: JSONObject()
        for ((k, v) in patch) if (v == null) x.remove(k) else x.put(k, v)
        fs.updateMeta(n, JSONObject().put("x", x))
    }

    /**
     * Bearbeitete Fassung `jpeg` von `photo` im selben Ordner speichern („name_bearbeitet.jpg“), wie die Website.
     * Favorit, Archiv und Alben gehen mit. `replace`: die Fassung trägt x.orig (das echte Original) + x.edit (Rezept), das
     * Original wird nur versteckt (x.hiddenBy); war `photo` schon eine Fassung, kommt sie in den Papierkorb. Sonst: Kopie.
     * Bricht es mittendrin ab, bleibt die neue Fassung als Kopie sichtbar: nichts geht verloren.
     */
    fun saveEdit(photo: NasMedia, jpeg: ByteArray, recipe: JSONObject, replace: Boolean): Long = io {
        fs.sync()
        val n = nodeOf(photo.id) ?: throw E2eException(404, "Foto nicht gefunden.")
        if (n.space != own) throw E2eException(403, "Familienfotos lassen sich hier nicht bearbeiten.")
        val plan = editPlan(photo, replace)
        val base = nid(plan.orig)?.let { fs.node(it) } ?: n
        val dir = fs.pathOf(n).substringBeforeLast('/', "")
        val taken = fs.place(dir)?.let { p -> fs.children(p.space, p.dir).mapTo(HashSet()) { it.name.lowercase() } } ?: emptySet()
        val x = PhotoData.image { jpeg.inputStream() } ?: JSONObject()
        val oldX = base.meta.optJSONObject("x")
        for (k in listOf("taken", "tz", "lat", "lon", "cam", "place", "desc")) if (!x.has(k) && oldX?.has(k) == true) x.put(k, oldX.get(k))
        photo.taken?.let { x.put("taken", it) }
        if (replace) x.put("orig", base.id)
        x.put("edit", recipe)          // eine Kopie behält ihr Rezept auch („Bearbeitung kopieren“)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg)
        val id = fs.upload(dir, editedName(photo.name, taken), System.currentTimeMillis() / 1000, "image/jpeg", "edit:${E2e.hex(sha)}",
            { jpeg.inputStream() }, photo.taken, replace = false, thumbs = AndroidThumbs(), hashed = sha to jpeg.size.toLong(),
            extra = JSONObject().put("x", x))
        ids[lid(id)] = id
        // Favorit/Archiv und Alben übernehmen (ein Fehler dabei kostet nur das, nicht die Fassung)
        runCatching { fs.flags(n.id)?.let { (fav, arch) -> if (fav || arch) fs.setFlags(listOf(id), favorite = fav.takeIf { it }, archived = arch.takeIf { it }) } }
        for (a in fs.albums()) if (n.id in a.items) runCatching { fs.albumItems(a.id, add = listOf(id)) }
        plan.hide?.let(::nid)?.let { fs.node(it) }?.let { updateX(it, mapOf("hiddenBy" to id)) }
        plan.trash?.let(::nid)?.let { fs.deleteIds(listOf(it)) }          // die ältere Fassung
        fs.sync()
        lid(id)
    }

    /** Quelle einer Video-Bearbeitung: das Original, solange es da ist (wie Fotos), mit Größe wie angezeigt und Länge. */
    data class VideoSource(val url: String, val w: Int, val h: Int, val dur: Double)

    fun videoSource(video: NasMedia): VideoSource = io {
        val v = nodeOf(video.id) ?: throw E2eException(404, "Video nicht gefunden.")
        if (v.space != own) throw E2eException(403, "Familienvideos lassen sich hier nicht bearbeiten.")
        val n = video.orig?.takeIf { video.canRevert }?.let(::nodeOf) ?: v
        val x = n.meta.optJSONObject("x")?.takeIf { it.optInt("w") > 0 && it.optInt("h") > 0 && it.has("dur") }
            ?: PhotoData.video(fs, n) ?: throw E2eException(0, de.bcc.fotos.editor.VIDEO_NOPE)
        val w = x.optInt("w"); val h = x.optInt("h")
        if (w <= 0 || h <= 0) throw E2eException(0, de.bcc.fotos.editor.VIDEO_NOPE)
        VideoSource(StoreWeb.fileUrl(n.id), w, h, x.optDouble("dur", 0.0))
    }

    /** Ein Bild der Quelle bei `tSec` (wie angezeigt), für Standbild und Vorschau. */
    fun videoFrame(video: NasMedia, tSec: Double): android.graphics.Bitmap? {
        val v = nodeOf(video.id) ?: return null
        val n = video.orig?.takeIf { video.canRevert }?.let(::nodeOf) ?: v
        return PhotoData.videoFrame(fs, n, (tSec * 1_000_000).toLong())
    }

    /**
     * Bearbeitetes Video `file` (MP4) im selben Ordner speichern („name_bearbeitet.mp4“), sonst wie [saveEdit]:
     * Favorit, Archiv, Alben gehen mit; `replace` versteckt das Original, eine ältere Fassung kommt in den Papierkorb.
     */
    fun saveVideoEdit(video: NasMedia, file: java.io.File, recipe: JSONObject, replace: Boolean, w: Int, h: Int, dur: Double,
                      thumbs: Map<Int, ByteArray>, progress: (Float) -> Unit = {}, stop: () -> Boolean = { false }): Long = io {
        fs.sync()
        val n = nodeOf(video.id) ?: throw E2eException(404, "Video nicht gefunden.")
        if (n.space != own) throw E2eException(403, "Familienvideos lassen sich hier nicht bearbeiten.")
        val plan = editPlan(video, replace)
        val base = nid(plan.orig)?.let { fs.node(it) } ?: n
        val dir = fs.pathOf(n).substringBeforeLast('/', "")
        val taken = fs.place(dir)?.let { p -> fs.children(p.space, p.dir).mapTo(HashSet()) { it.name.lowercase() } } ?: emptySet()
        val x = JSONObject().put("w", w).put("h", h).put("dur", dur)
        val oldX = base.meta.optJSONObject("x")
        for (k in listOf("taken", "tz", "lat", "lon", "cam", "place", "desc")) if (oldX?.has(k) == true) x.put(k, oldX.get(k))
        video.taken?.let { x.put("taken", it) }
        if (replace) x.put("orig", base.id)
        x.put("edit", recipe)
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val k = s.read(b); if (k < 0) break; md.update(b, 0, k) } }
        val sha = md.digest()
        val id = fs.upload(dir, editedName(video.name, taken, "mp4"), System.currentTimeMillis() / 1000, "video/mp4", "edit:${E2e.hex(sha)}",
            { file.inputStream() }, video.taken, replace = false, thumbs = { _, _, _ -> thumbs }, hashed = sha to file.length(),
            extra = JSONObject().put("x", x), progress = { progress(it.toFloat() / maxOf(1L, file.length())) }, stop = stop)
        ids[lid(id)] = id
        runCatching { fs.flags(n.id)?.let { (fav, arch) -> if (fav || arch) fs.setFlags(listOf(id), favorite = fav.takeIf { it }, archived = arch.takeIf { it }) } }
        for (a in fs.albums()) if (n.id in a.items) runCatching { fs.albumItems(a.id, add = listOf(id)) }
        plan.hide?.let(::nid)?.let { fs.node(it) }?.let { updateX(it, mapOf("hiddenBy" to id)) }
        plan.trash?.let(::nid)?.let { fs.deleteIds(listOf(it)) }
        fs.sync()
        lid(id)
    }

    /** Standbild `jpeg` eines eigenen Videos als neues Foto daneben („name_standbild.jpg“), Aufnahmezeit `taken`. */
    fun saveFrame(video: NasMedia, jpeg: ByteArray, taken: Long?): Long = io {
        fs.sync()
        val n = nodeOf(video.id) ?: throw E2eException(404, "Video nicht gefunden.")
        if (n.space != own) throw E2eException(403, "Familienvideos lassen sich hier nicht bearbeiten.")
        val dir = fs.pathOf(n).substringBeforeLast('/', "")
        val used = fs.place(dir)?.let { p -> fs.children(p.space, p.dir).mapTo(HashSet()) { it.name.lowercase() } } ?: emptySet()
        val x = PhotoData.image { jpeg.inputStream() } ?: JSONObject()
        val oldX = n.meta.optJSONObject("x")
        for (k in listOf("tz", "lat", "lon", "cam", "place", "desc")) if (!x.has(k) && oldX?.has(k) == true) x.put(k, oldX.get(k))
        taken?.let { x.put("taken", it) }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg)
        val id = fs.upload(dir, frameName(video.name, used), System.currentTimeMillis() / 1000, "image/jpeg", "frame:${E2e.hex(sha)}",
            { jpeg.inputStream() }, taken, replace = false, thumbs = AndroidThumbs(), hashed = sha to jpeg.size.toLong(),
            extra = JSONObject().put("x", x))
        ids[lid(id)] = id
        fs.sync()
        lid(id)
    }

    /** Neues Bild (z. B. Collage) im eigenen Raum unter Galerie/JJJJ/MM des Aufnahmedatums; gleicher Name -> "name (2).jpg". */
    fun uploadNew(name: String, jpeg: ByteArray, taken: Long): Long = io {
        fs.sync()
        val t = java.time.Instant.ofEpochSecond(taken).atZone(java.time.ZoneId.systemDefault())
        val dir = de.bcc.fotos.data.uploadDir(t.year, t.monthValue)
        val used = fs.place(dir)?.let { p -> fs.children(p.space, p.dir).mapTo(HashSet()) { it.name.lowercase() } } ?: emptySet()
        val stem = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.')
        var nm = name
        var i = 2
        while (nm.lowercase() in used) { nm = "$stem ($i).$ext"; i++ }
        val x = PhotoData.image { jpeg.inputStream() } ?: JSONObject()
        x.put("taken", taken)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg)
        val id = fs.upload(dir, nm, taken, "image/jpeg", "new:${E2e.hex(sha)}", { jpeg.inputStream() }, taken, replace = false,
            thumbs = AndroidThumbs(), hashed = sha to jpeg.size.toLong(), extra = JSONObject().put("x", x))
        ids[lid(id)] = id
        fs.sync()
        lid(id)
    }

    /** Original wieder zeigen und die bearbeitete Fassung in den Papierkorb. */
    fun revertEdit(version: NasMedia) = io {
        val o = version.orig?.takeIf { version.canRevert }?.let(::nodeOf) ?: throw E2eException(404, "Das Original ist nicht mehr da.")
        if (o.space != own) throw E2eException(403, "Familienfotos lassen sich hier nicht bearbeiten.")
        updateX(o, mapOf("hiddenBy" to null))
        nid(version.id)?.let { fs.deleteIds(listOf(it)) }
        fs.sync()
    }

    /** Nur die Kopie auf dem Handy (Momentaufnahme), ohne Netz: zum sofortigen Anzeigen beim Start. */
    fun localLibrary(): LibraryCache {
        io { fs.open() }
        return LibraryCache(JsonPrimitive(0), fs.files().filter(::visible).map(::media))
    }

    /** Momentaufnahme jetzt schreiben (App geht in den Hintergrund). */
    fun flush() = fs.flushCache()

    override fun syncLibrary(cache: LibraryCache): LibraryCache {
        io { refreshSpaces(); fs.sync() }
        try { io { partner() } } catch (e: Exception) { android.util.Log.w("BccPartner", "Partnerfreigabe: ${e.message}") }
        return LibraryCache(JsonPrimitive(0), fs.files().filter(::visible).map(::media))
    }

    /**
     * Schon geprüfte Einträge, nach ihrer Id: jedes Speichern macht aus einem Eintrag ein neues Objekt. Früher kam eine Datei, aus der
     * nichts zu lesen ist (kaputt, unbekanntes Format), deshalb gleich wieder dran, endlos.
     */
    private val enrichSeen = HashSet<String>()

    /** Dateien ohne lesbare Fotodaten: nicht bei jedem Start der App wieder laden. */
    @Volatile var noInfo = GivenUp(null, "")

    /** Fotos ohne Fotodaten (z. B. von der BCC-App gesichert) bekommen sie nachträglich, hier auf dem Handy gelesen. */
    fun enrich(limit: Int = 100): Int {
        var done = 0
        for (n in fs.files()) {
            if (done >= limit) break
            if (n.space != own || !visible(n) || noInfo.has(n.id) || synchronized(enrichSeen) { !enrichSeen.add(n.id) }) continue
            val old = n.meta.optJSONObject("x")
            if (old != null && (old.has("taken") || old.has("w") || old.has("dur"))) continue
            val x = PhotoInfo.found(old, if (AndroidThumbs.isVideo(n.name, n.mime)) PhotoData.video(fs, n) else PhotoData.image { fs.openStream(n) })
            if (x == null) {
                // liegt es an der Datei, oder ist das NAS gerade nicht da?
                if (n.chunks == 0 || runCatching { fs.chunk(n, 0) }.isSuccess) noInfo.add(n.id)
                continue
            }
            io { fs.updateMeta(n, JSONObject().put("x", x)) }
            done++
        }
        return done
    }

    /** Own photos and videos whose details do not say where they were taken: checksum → store ids. */
    fun withoutPlace(): Map<String, List<String>> = fs.files()
        .filter { n -> n.space == own && n.sha != null && visible(n) && n.meta.optJSONObject("x")?.has("lat") != true }
        .groupBy({ it.sha!!.lowercase() }) { it.id }

    /** The same photos by the size of their file, for [de.bcc.fotos.data.FilePlace.sameShot]. */
    fun placeless(): Map<Long, List<NasMedia>> = fs.files()
        .filter { n -> n.space == own && n.sha != null && visible(n) && n.meta.optJSONObject("x")?.has("lat") != true }
        .map(::media).groupBy { it.size }

    /** Adds the place to the (encrypted) details of these photos. */
    fun addPlace(ids: List<String>, lat: Double, lon: Double) = io {
        for (id in ids) fs.node(id)?.let { updateX(it, mapOf("lat" to lat, "lon" to lon)) }
    }

    override fun info(): Usage = legacy.info()

    // ---------------------------------------------------------------- Alben
    private fun albumInfo(l: Long): AlbumInfo = fs.albums().firstOrNull { lid(it.id) == l } ?: throw ApiException(404, "Album nicht gefunden.")

    private fun album(a: AlbumInfo): Album {
        if (a.space.startsWith("album:")) {
            val sp = keys()?.albumSpaces?.get(a.space)
            val items = fs.sharedItems(a.id).sortedByDescending { it.taken ?: it.mtime }
            val owner = sp?.owner ?: a.owner
            return Album(lid(a.id), a.name, owner == me, true, items.firstOrNull()?.let { n -> lid(n.id).also { ids.putIfAbsent(it, n.id) } },
                items.size.toLong(), owner, kind = Album.PEOPLE, members = sp?.members.orEmpty().filter { it != owner })
        }
        val alive = a.items.filter { id -> fs.node(id)?.let { it.deletedAt == null } == true }
        return Album(lid(a.id), a.name, a.owner == me, a.shared, (a.cover?.takeIf { it in alive } ?: alive.firstOrNull())?.let { lid(it) },
            alive.size.toLong(), a.owner, kind = if (a.space == "family") Album.FAMILY else Album.PRIVATE)
    }

    override fun albums(): List<Album> = fs.albums()
        .filter { it.space == own || it.space == "family" || (it.space.startsWith("album:") && keys()?.albumSpaces?.containsKey(it.space) == true) }
        .map(::album)

    override fun albumItems(album: Long): List<Long> = albumInfo(album).items.map { lid(it).also { l -> ids.putIfAbsent(l, it) } }

    // ---------------------------------------------------------------- Teilen (nur mit einzelnen Familienmitgliedern)
    private fun km() = keys() ?: throw E2eException(0, "Verschlüsselung noch nicht bereit.")

    /** Neue Alben, Personen und Schlüssel anderer Geräte holen (wie die Website beim Öffnen). */
    private suspend fun refreshSpaces() {
        val k = keys() ?: return
        runCatching { k.syncSpaces(); fs.redecrypt() }
    }

    /** Store-Id eines geteilten Albums (Zahlen-id der App). */
    private fun sharedId(l: Long): String = albumInfo(l).takeIf { it.space.startsWith("album:") }?.id
        ?: throw ApiException(404, "Album nicht gefunden.")

    /** Fotos eines geteilten Albums, neueste zuerst (nie in der Zeitleiste). */
    fun sharedMedia(album: Long): List<NasMedia> =
        fs.sharedItems(sharedId(album)).filter { isMedia(it.name, it.mime) }.map(::media).sortedByDescending { it.taken ?: it.mtime }

    /** Familienmitglieder mit BCC-Schlüssel, ohne mich: (Name, öffentlicher Schlüssel). */
    fun persons(): List<Pair<String, String>> = io { fs.persons() }

    /** Darf in ein geteiltes Album: eigenes oder Familienfoto mit Inhalt (nichts Gesperrtes, kein Eintrag eines anderen Albums). */
    fun shareable(m: NasMedia): Boolean = nodeOf(m.id)?.let { n -> (n.space == own || n.space == "family") && n.sha != null && !n.dir } == true

    fun createShared(name: String, people: List<Pair<String, String>>, photos: List<Long>): Long = io {
        val aid = fs.createShared(km(), name, people, photos.mapNotNull(::nid))
        lid(aid)
    }

    /** Partnerfreigabe: geteiltes Album mit einer Person; alle eigenen Fotos ab [since] kommen von selbst hinein. */
    fun createPartner(name: String, pub: String, since: Long): Long = io {
        lid(fs.createShared(km(), "Partnerfreigabe mit $name", listOf(name to pub), emptyList(), since))
    }

    /** Eigene neue Fotos in die eigenen Partnerfreigaben (Fehler hier stören das Laden der Bibliothek nicht). */
    private suspend fun partner() {
        val list = fs.files().filter { visible(it) && it.space == own }.map { n ->
            val m = media(n)                                   // Fotodaten schon gelesen (mediaMemo)
            Share.PartnerPhoto(n.id, m.taken ?: n.mtime, n.space, m.archived || m.hiddenBy != null, n.sha, true)
        }
        fs.syncPartner(list)
    }

    fun addToShared(album: Long, photos: List<Long>): Int = io { fs.addToShared(sharedId(album), photos.mapNotNull(::nid)) }

    fun addPeople(album: Long, people: List<Pair<String, String>>) = io { fs.addPeople(km(), sharedId(album), people) }

    fun removePerson(album: Long, name: String) = io { fs.removePerson(sharedId(album), name); refreshSpaces(); fs.sync(tidy = false) }

    fun leaveShared(album: Long) = io { fs.leave(km(), sharedId(album)) }

    fun deleteShared(album: Long) = io { fs.deleteShared(km(), sharedId(album)) }

    fun renameShared(album: Long, name: String) = io { fs.renameShared(sharedId(album), name) }

    /** Einträge aus dem geteilten Album nehmen (die Originale bleiben). */
    fun removeShared(entries: List<Long>) = io { fs.removeEntries(entries.mapNotNull(::nid)) }

    /** Darf ich diesen Eintrag herausnehmen? Eigene immer, als Besitzer alle. */
    fun canRemoveShared(m: NasMedia, album: Album): Boolean = album.mine || m.by == me


    override fun createAlbum(name: String): Album = io {
        val id = fs.putAlbum(null, own, name, false)
        album(fs.albums().first { it.id == id })
    }

    override fun updateAlbum(id: Long, name: String?, shared: Boolean?): Album {
        val a = albumInfo(id)
        if (a.space.startsWith("album:")) {          // mit Personen geteilt: nur umbenennen
            if (name != null) io { fs.renameShared(a.id, name) }
            return album(fs.albums().first { it.id == a.id })
        }
        if (shared == true && a.space != "family") {
            // privat -> Familie: ein Familienalbum mit Kopien der eigenen Fotos im Familienordner, das private verschwindet
            return io {
                val fid = fs.putAlbum(null, "family", name ?: a.name, true, null)
                val add = a.items.mapNotNull { fs.node(it) }.filter { it.deletedAt == null }.map { copyToFamily(it) }
                if (add.isNotEmpty()) fs.albumItems(fid, add = add)
                fs.deleteAlbum(a.id)
                album(fs.albums().first { it.id == fid })
            }
        }
        return io {
            fs.putAlbum(a.id, a.space, name ?: a.name, shared ?: a.shared, a.cover)
            album(fs.albums().first { it.id == a.id })
        }
    }

    /** Mit Personen geteilt: der Besitzer löscht es für alle, alle anderen verlassen es. */
    override fun deleteAlbum(id: Long) {
        val a = albumInfo(id)
        if (a.space.startsWith("album:")) { if (album(a).mine) deleteShared(id) else leaveShared(id); return }
        io { fs.deleteAlbum(a.id) }
    }

    override fun addToAlbum(id: Long, ids: List<Long>, copyToFamily: Boolean): Long {
        val a = albumInfo(id)
        if (a.space.startsWith("album:")) return addToShared(id, ids).toLong()
        val nodes = ids.mapNotNull(::nodeOf)
        return io {
            val add = if (a.space == "family") nodes.map { if (it.space == "family") it.id else copyToFamily(it) }
                      else nodes.filter { it.space == a.space }.map { it.id }      // Familienfotos passen nicht in ein privates Album
            if (add.isNotEmpty()) fs.albumItems(a.id, add = add)
            add.size.toLong()
        }
    }

    override fun removeFromAlbum(id: Long, ids: List<Long>) {
        val a = albumInfo(id)
        if (a.space.startsWith("album:")) { removeShared(ids); return }
        io { fs.albumItems(a.id, remove = ids.mapNotNull(::nid)) }
    }

    /** Kopiert ein eigenes Foto (neu verschlüsselt) nach Familie/Galerie/JJJJ/MM; gibt es den Inhalt dort schon, wird er genommen. */
    private suspend fun copyToFamily(n: Node): String {
        val sha = n.sha?.let { unhex(it) }
        if (sha != null) fs.findByFp("family", fs.fpOf("family", sha))?.let { return it.id }
        val t = Instant.ofEpochSecond(n.meta.optJSONObject("x")?.optLong("taken")?.takeIf { it > 0 } ?: n.taken ?: n.mtime).atZone(ZoneId.systemDefault())
        val dir = "%s/%s/%04d/%02d".format(StoreFs.FAMILY, GALLERY_ROOT, t.year, t.monthValue)
        val thumbs = object : Thumbnailer {
            override fun make(open: () -> InputStream, name: String, mime: String?) =
                listOf(256, 1024).mapNotNull { s -> fs.thumb(n, s)?.let { s to it } }.toMap()
        }
        return fs.upload(dir, n.name, n.mtime, n.mime, "copy:${n.id}", { fs.openStream(n) }, n.taken, replace = false, thumbs = thumbs,
            hashed = sha?.let { it to n.size }, extra = n.meta.optJSONObject("x")?.let { JSONObject().put("x", it) })
    }

    // ---------------------------------------------------------------- Favoriten, Archiv
    override fun setFavorite(ids: List<Long>, favorite: Boolean) = io { fs.setFlags(ids.mapNotNull(::nid), favorite = favorite) }
    override fun setInfo(id: Long, taken: Long?, place: String, desc: String) = io {
        val n = nid(id)?.let { fs.node(it) } ?: throw E2eException(404, "Foto nicht gefunden.")
        if (n.space.startsWith("album:")) throw E2eException(403, "Die Infos eines geteilten Fotos ändert nur, wer es geteilt hat.")
        fs.updateMeta(n, JSONObject().put("x", PhotoInfo.withInfo(n.meta.optJSONObject("x"), taken, place, desc)))
    }

    override fun setArchived(ids: List<Long>, archived: Boolean) = io { fs.setFlags(ids.mapNotNull(::nid), archived = archived) }

    // ---------------------------------------------------------------- Papierkorb
    /** Only photos and videos: other files (BCC app) and whole folders stay out of the photo app's trash. */
    override fun trash(sync: Boolean): List<NasTrash> {
        if (sync) io { fs.sync() }
        val list = fs.trash()
        val behind = fs.originalsOf(list.map { it.id }).filter { it.deletedAt != null }.map(::media).groupBy { it.hiddenBy }
        return list.mapNotNull { t ->
            val n = fs.node(t.id)?.takeIf { !it.dir && visible(it) } ?: return@mapNotNull null
            NasTrash(n.id, media(n), t.deletedAt, t.purgeAt, behind[lid(n.id)].orEmpty().mapNotNull { it.sha256?.lowercase() })
        }
    }

    override fun restoreTrash(ids: List<String>) = io { fs.restorePhotos(ids) }
    override fun purgeTrash(ids: List<String>) = io { fs.purgePhotos(ids) }

    // ---------------------------------------------------------------- Dateien
    override fun download(id: Long, out: OutputStream) {
        val n = nodeOf(id) ?: throw ApiException(404, "Foto nicht gefunden.")
        fs.openStream(n).use { it.copyTo(out) }
    }

    override fun move(items: List<NasMedia>, dest: String): Long = io {
        fs.mkdirs(dest)
        fs.move(items.map { it.path }, dest)
        items.size.toLong()
    }

    override fun delete(items: List<NasMedia>): Long {
        val list = items.mapNotNull { nid(it.id) }
        io { fs.deletePhotos(list) }
        return list.size.toLong()
    }

    override fun restore(items: List<NasMedia>): Int {
        val list = items.mapNotNull { nid(it.id) }
        return io { fs.restorePhotos(list) }
    }

    override fun exists(hashes: Collection<String>): Set<String> {
        if (hashes.isEmpty()) return emptySet()
        // eigene Dateien und der Familienordner (z. B. von einem geteilten Album) zählen
        return io { fs.known(listOf(own, "family"), hashes) }
    }

    override fun upload(dir: String, name: String, mtime: Long, sha256: String, size: Long, conflict: String, uri: Uri?,
                        open: () -> InputStream): Uploaded {
        val sha = unhex(sha256)
        io { fs.sync() }
        if (conflict == "skip") {
            fs.findByFp(own, fs.fpOf(own, sha), under = dir)?.let { return Uploaded(fs.pathOf(it), true, lid(it.id), sha256) }
        }
        var nm = name
        if (conflict == "rename" || conflict == "skip") {   // wie früher: anderer Inhalt unter gleichem Namen -> "bild (2).jpg"
            val taken = fs.place(dir)?.let { p -> fs.children(p.space, p.dir).mapTo(HashSet()) { it.name } } ?: emptySet()
            var i = 2
            val stem = name.substringBeforeLast('.', name)
            val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            while (nm in taken) nm = "$stem ($i)$ext".also { i++ }
        }
        val mime = mimeOf(name)
        val video = AndroidThumbs.isVideo(name, mime)
        val x = (if (uri != null) { if (video) PhotoData.video(c, uri) else PhotoData.image(c, uri) } else null)
            ?: (if (!video) PhotoData.image(open) else null) ?: JSONObject()
        val thumbs = if (uri != null) UriThumbs(c, uri) else AndroidThumbs()
        val id = io {
            fs.upload(dir, nm, mtime, mime, "up:$sha256", open, x.optLong("taken").takeIf { it > 0 }, replace = false, thumbs = thumbs,
                hashed = sha to size, extra = JSONObject().put("x", x))
        }
        return Uploaded("$dir/$nm", false, lid(id).also { ids[it] = id }, sha256)
    }

    // ---------------------------------------------------------------- gesperrter Ordner
    // Der Schlüssel steckt in der [LockedSession] – die hält nur das ViewModel; hier wird sie nur durchgereicht.
    private fun ownSpaceKey() = ownKey() ?: throw E2eException(0, "Verschlüsselung noch nicht bereit.")
    private fun lockedStore() = LockedStore(http() ?: throw E2eException(0, "Verschlüsselung noch nicht bereit."), me)

    /** Einrichten, Geräte, Notfallkopie (/api/store/locked). */
    fun lockedApi() = LockedApi(http() ?: throw E2eException(0, "Verschlüsselung noch nicht bereit."), me)

    /** Verschlüsselte Einstellung (mit dem eigenen Raum versiegelt, gemeinsam mit der Website). `null` = nicht gesetzt; Fehler werfen. */
    fun prefGet(key: String): String? = io { lockedApi().prefGet(ownSpaceKey(), key) }

    /** Lesen, ändern, mit Versionsprüfung schreiben (bei 409 neu lesen und zusammenführen, höchstens 3 Mal). */
    fun prefUpdate(key: String, change: (String?) -> String?): String? = io { lockedApi().prefUpdate(ownSpaceKey(), key, change) }

    /** Store-Id (so heißt ein Foto auf dem Server und auf der Website) zur Zahlen-id dieser App. */
    fun storeId(l: Long): String? = nid(l)

    /** Liest den gesperrten Ordner (feed mit locked=1) in die Sitzung. */
    fun syncLocked(s: LockedSession) = io { lockedStore().sync(s) }

    /** Die Fotos des offenen gesperrten Ordners, neueste zuerst (Schlüssel `k<store-id>`). */
    fun lockedPhotos(s: LockedSession): List<Photo> = withoutOriginals(s.files()).filter { isMedia(it.name, it.mime) }
        .map { Photo("k" + it.id, LockedStore.taken(it), it.name, AndroidThumbs.isVideo(it.name, it.mime)) }
        .sortedByDescending { it.time }

    fun lockedNode(s: LockedSession, key: String): Node? = s.node(key.removePrefix("k"))

    /** The originals hidden behind edited photos: they go along when these are deleted. */
    fun originalsOf(items: List<NasMedia>): List<NasMedia> = fs.originalsOf(items.mapNotNull { nid(it.id) }).map(::media)

    /** Everything that [moveToLocked] takes along: the photos, their hidden originals, their older versions in the trash. */
    fun wholePhotos(items: List<NasMedia>): List<NasMedia> = fs.wholePhotos(items.mapNotNull { nodeOf(it.id) }).map(::media)

    /**
     * Eigene Fotos in den gesperrten Ordner: erst „backup-skip“, dann verschieben. A hidden original goes along. What lies in the
     * trash stays "deleted" in there: nobody sees it any more, and the NAS removes it after its 30 days.
     */
    fun moveToLocked(s: LockedSession, ids: List<Long>) {
        val list = fs.wholePhotos(ids.map { nodeOf(it) ?: throw ApiException(404, "Foto nicht gefunden.") })
        io {
            lockedStore().moveIn(s, ownSpaceKey(), list)
            fs.sync(tidy = false)
        }
    }

    /**
     * Is the locked copy of a photo complete and readable? It is read back from the NAS and compared with [sha] and [size] of
     * the file on the phone: only then may that file go for good.
     */
    fun lockedIntact(s: LockedSession, id: String, sha: String, size: Long): Boolean {
        val n = s.node(id)?.takeIf { it.size == size && it.chunks == E2e.chunksFor(size) } ?: return false
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var read = 0L
        lockedStream(n).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
                read += r
            }
        }
        return read == size && E2e.hex(md.digest()).equals(sha, ignoreCase = true)
    }

    /** Zurück nach Galerie/JJJJ/MM (Schlüssel `k<store-id>` aus [lockedPhotos]). */
    fun moveFromLocked(s: LockedSession, keys: List<String>) = io { lockedStore().moveOut(s, ownSpaceKey(), keys.map { it.removePrefix("k") }, fs) }

    fun lockedThumb(n: Node, size: Int): ByteArray? = try { lockedStore().thumb(n, size)?.takeUnless { Still.none(n, it) } } catch (e: E2eException) {
        throw ApiException(e.code, e.message ?: "Das NAS antwortet mit Fehler ${e.code}.")
    }

    fun lockedStream(n: Node): InputStream = lockedStore().openStream(n)

    /**
     * SHA-256 (hex, klein) der Fotos im gesperrten Ordner – die Sicherung lädt sie nicht hoch. Wirft [java.io.IOException],
     * wenn die Liste nicht gelesen werden kann (dann lieber später sichern als ein gesperrtes Foto wieder hochladen).
     */
    fun backupSkip(): Set<String> = runBlocking { lockedApi().backupSkip(ownSpaceKey()) }

    /**
     * Beweis für „Speicher freigeben“, nur für die eigenen Dateien (der Familienordner zählt nicht: andere können ihn ändern).
     * known = der Speicher kennt den Inhalt (entschlüsselter Index oder Fingerabdruck, wie die Sicherung);
     * complete = der Upload ist abgeschlossen: der Server schickt nur fertige Knoten im Feed und zählt nur fertige bei
     * `/exists`; im Index zusätzlich alle Teile (chunks) passend zur Größe.
     * favorites = Inhalte, die irgendwo als Favorit markiert sind.
     */
    fun freeProof(shas: Collection<String>): FreeProof = io {
        fs.sync()
        val want = shas.mapTo(HashSet()) { it.lowercase() }
        val known = fs.known(listOf(own), want).mapTo(HashSet()) { it.lowercase() }
        val nodes = fs.files().map { n ->
            ProofNode(n.space, n.sha?.lowercase(), n.fp, n.size, n.chunks, fs.flags(n.id)?.first == true)
        }
        computeFreeProof(want, known, nodes, own, { space, sha -> runCatching { fs.fpOf(space, unhex(sha)) }.getOrNull() }) { fps ->
            fs.existing(own, fps)
        }
    }

    override fun thumbUrl(id: Long, size: Int) = StoreWeb.thumbUrl(nid(id), size)
    override fun fileUrl(id: Long) = StoreWeb.fileUrl(nid(id))
    override fun logout() = legacy.logout()

    companion object {
        /** Stabile Zahlen-id zu einer Store-id (die ersten 8 Bytes ihres SHA-256). */
        fun lid(id: String): Long {
            val d = E2e.sha256(id.toByteArray(Charsets.UTF_8))
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (d[i].toLong() and 0xff)
            return v and Long.MAX_VALUE
        }

        fun mimeOf(name: String): String? =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

        fun unhex(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        fun isMedia(name: String, mime: String?) = AndroidThumbs.isImage(name, mime) || AndroidThumbs.isVideo(name, mime)
    }
}
