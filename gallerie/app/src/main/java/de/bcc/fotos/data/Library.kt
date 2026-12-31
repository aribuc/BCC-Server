package de.bcc.fotos.data

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Foto/Video auf diesem Handy (MediaStore). */
data class LocalMedia(
    val id: Long,
    val name: String,
    val video: Boolean,
    /** Aufnahme laut MediaStore in ms (bei Videos aus den Metadaten), sonst `null`. */
    val dateTaken: Long?,
    /** Unix-Sekunden. */
    val modified: Long,
    val size: Long,
    val mime: String,
    /** Ordner auf dem Handy (z. B. „Camera“, „WhatsApp Images“). */
    val folder: String = "",
    val width: Int = 0,
    val height: Int = 0,
    /** Drehung laut MediaStore (0/90/180/270). */
    val orientation: Int = 0,
    /** Where the folder is ("DCIM/Camera/"). */
    val path: String = "",
    /** A picture another app handed over for viewing that is not in the phone's own library. */
    val link: Uri? = null,
) {
    val uri: Uri
        get() = link ?: ContentUris.withAppendedId(
            if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            id,
        )

    /** Ändert sich, wenn die Datei sich ändert → Prüfsumme neu berechnen. */
    val hashKey: String get() = "$id:$size:$modified"
}

/** Ein Eintrag der Zeitleiste: NAS, Handy oder beides (gleiche Prüfsumme → nur NAS). */
data class Photo(
    val key: String,
    /** Unix-Sekunden (UTC) der Aufnahme. */
    val time: Long,
    val name: String,
    val video: Boolean,
    val nas: NasMedia? = null,
    val local: LocalMedia? = null,
    /** Dieselbe Datei (gleiche Prüfsumme) auf diesem Handy, nur zum Anzeigen: sofort da und in voller Schärfe. */
    val twin: LocalMedia? = null,
    /** Liegt auf dem NAS (im Ordner „Auf diesem Handy“ steht das Handy-Foto, auch wenn es längst gesichert ist). */
    val saved: Boolean = nas != null,
) {
    /** Woher das Bild ohne Netz kommt. */
    val onPhone: LocalMedia? get() = local ?: twin

    fun day(zone: ZoneId = ZoneId.systemDefault()): LocalDate = Instant.ofEpochSecond(time).atZone(zone).toLocalDate()
}

/** Seitenverhältnis wie angezeigt (Drehung berücksichtigt), `null` wenn unbekannt. */
val Photo.ratio: Float?
    get() {
        val n = nas
        if (n?.width != null && n.height != null && n.width > 0 && n.height > 0) return n.width.toFloat() / n.height
        val l = local ?: return null
        if (l.width <= 0 || l.height <= 0) return null
        return if (l.orientation % 180 == 90) l.height.toFloat() / l.width else l.width.toFloat() / l.height
    }

fun NasMedia.toPhoto() = Photo("n$id", taken ?: mtime, name.ifEmpty { safeName(path) }, kind == "video" || mime.startsWith("video/"), nas = this)

fun LocalMedia.toPhoto(zone: ZoneId = ZoneId.systemDefault()): Photo {
    val time = dateTaken?.div(1000)
        ?: FileDate.fromFileName(name, zone)?.atZone(zone)?.toEpochSecond()
        ?: modified
    return Photo("l$id", time, name, video, local = this)
}

/**
 * Zeitleiste: NAS (ohne Archiv) + Handy-Fotos, die das NAS noch nicht hat (Vergleich per SHA-256),
 * neueste zuerst.
 */
fun mergeTimeline(nas: Collection<NasMedia>, local: List<LocalMedia>, localSha: Map<String, String>): List<Photo> {
    val nasShas = nas.mapNotNullTo(HashSet()) { it.sha256 }
    val twins = phoneTwins(local, localSha)
    val fromNas = withEdits(nas.toList()).asSequence().filter { !it.archived }.map { it.toPhoto(twins) }
    val onlyLocal = local.asSequence().filter { localSha[it.hashKey] !in nasShas }.map { it.toPhoto() }
    return (fromNas + onlyLocal).sortedByDescending { it.time }.toList()
}

/** Prüfsumme → Datei auf dem Handy. */
fun phoneTwins(local: List<LocalMedia>, localSha: Map<String, String>): Map<String, LocalMedia> {
    val out = HashMap<String, LocalMedia>()
    for (m in local) localSha[m.hashKey]?.let { out.putIfAbsent(it, m) }
    return out
}

/**
 * The list the large view is showing, with its entries as they are in [now]. A photo that was only on the phone has another key as
 * soon as it is on the NAS as well: it is found by its file, otherwise deleting it would leave the copy on the NAS.
 */
fun renewed(list: List<Photo>, now: List<Photo>): List<Photo> {
    val byKey = now.associateBy { it.key }
    val byFile = HashMap<Long, Photo>()
    for (p in now) p.onPhone?.let { byFile.putIfAbsent(it.id, p) }
    return list.map { p -> byKey[p.key] ?: p.local?.let { byFile[it.id] } ?: p }.distinctBy { it.key }
}

fun NasMedia.toPhoto(twins: Map<String, LocalMedia>): Photo = toPhoto().let { p -> sha256?.let { twins[it] }?.let { p.copy(twin = it) } ?: p }

internal val MEDIA_FILES: Uri get() = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
internal val MEDIA_COLUMNS = arrayOf(
    MediaStore.Files.FileColumns._ID,
    MediaStore.Files.FileColumns.DISPLAY_NAME,
    MediaStore.Files.FileColumns.MEDIA_TYPE,
    MediaStore.MediaColumns.DATE_TAKEN,
    MediaStore.Files.FileColumns.DATE_MODIFIED,
    MediaStore.Files.FileColumns.SIZE,
    MediaStore.Files.FileColumns.MIME_TYPE,
    MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
    MediaStore.MediaColumns.WIDTH,
    MediaStore.MediaColumns.HEIGHT,
    MediaStore.MediaColumns.ORIENTATION,
    MediaStore.MediaColumns.RELATIVE_PATH,
)
internal const val MEDIA_ONLY = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (" +
    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + ", " + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")"

/** One row with [MEDIA_COLUMNS]. */
internal fun readMedia(c: Cursor) = LocalMedia(
    id = c.getLong(0),
    name = c.getString(1) ?: "datei",
    video = c.getInt(2) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO,
    dateTaken = if (c.isNull(3)) null else c.getLong(3).takeIf { it > 0 },
    modified = c.getLong(4),
    size = c.getLong(5),
    mime = c.getString(6) ?: "",
    folder = c.getString(7) ?: "",
    width = c.getInt(8),
    height = c.getInt(9),
    orientation = c.getInt(10),
    path = c.getString(11) ?: "",
)

/** Liest alle Fotos und Videos des Handys. Ohne Berechtigung: leere Liste. */
fun queryLocalMedia(context: Context): List<LocalMedia> {
    val result = ArrayList<LocalMedia>()
    runCatching {
        context.contentResolver.query(MEDIA_FILES, MEDIA_COLUMNS, MEDIA_ONLY, null, null)?.use { c -> while (c.moveToNext()) result += readMedia(c) }
    }
    return result
}

/** Prüfsummen der Handy-Fotos (`hashKey` → SHA-256), damit sie nur einmal berechnet werden. */
@Serializable
data class HashCache(val sha: Map<String, String> = emptyMap())

/** Kleine JSON-Dateien im App-Speicher (atomar ersetzt). */
class Store(private val dir: File) {
    fun loadLibrary(): LibraryCache = read("library.json") ?: LibraryCache()
    fun saveLibrary(cache: LibraryCache) = write("library.json", cache)
    fun loadHashes(): HashCache = read("hashes.json") ?: HashCache()
    fun saveHashes(cache: HashCache) = write("hashes.json", cache)

    /** Adds checksums; the backup and the trash both compute some, neither may lose those of the other. */
    @Synchronized
    fun addHashes(more: Map<String, String>) { if (more.isNotEmpty()) saveHashes(HashCache(loadHashes().sha + more)) }

    /** Forgets the checksums of files that are gone for good. */
    @Synchronized
    fun dropHashes(keys: Set<String>) {
        val old = loadHashes().sha
        if (old.keys.any { it in keys }) saveHashes(HashCache(old - keys))
    }

    /** Keeps only [keys] and adds [fresh] (end of a backup: files that no longer exist drop out). */
    @Synchronized
    fun tidyHashes(fresh: Map<String, String>, keys: Set<String>) = saveHashes(HashCache(loadHashes().sha.filterKeys { it in keys } + fresh))

    @Synchronized
    fun clear() {
        File(dir, "library.json").delete()
        File(dir, "hashes.json").delete()
    }

    private inline fun <reified T> read(name: String): T? =
        runCatching { NasJson.decodeFromString<T>(File(dir, name).readText()) }.getOrNull()

    @Synchronized
    private fun replace(name: String, text: String) {
        val tmp = File(dir, "$name.part")
        tmp.writeText(text)
        tmp.renameTo(File(dir, name))
    }

    private inline fun <reified T> write(name: String, value: T) = replace(name, NasJson.encodeToString(value))
}

/**
 * Folders of the phone [files] can be moved to (path → photos in it, fullest first). Android only lets apps put pictures into
 * the folders for camera and pictures, videos also into the one for films.
 */
fun targetFolders(local: List<LocalMedia>, files: List<LocalMedia>): List<Pair<String, List<LocalMedia>>> {
    val roots = listOf("DCIM/", "Pictures/") + if (files.all { it.video }) listOf("Movies/") else emptyList()
    val from = files.mapTo(HashSet()) { it.path }.singleOrNull()
    return local.filter { f -> f.path != from && roots.any { f.path.startsWith(it, ignoreCase = true) } }.groupBy { it.path }.entries
        .sortedByDescending { it.value.size }.map { it.key to it.value }
}

/** Path for a new folder called [name]; characters that no file name may have are left out. null = nothing is left. */
fun newFolderPath(name: String): String? =
    name.filter { it !in "/\\:*?\"<>|" && !it.isISOControl() }.trim().trim('.').trim().take(60).takeIf { it.isNotEmpty() }?.let { "Pictures/$it/" }

/** Ordner auf dem Handy mit Anzahl, größte zuerst. */
fun deviceFolders(local: List<LocalMedia>): List<Pair<String, List<LocalMedia>>> =
    local.filter { it.folder.isNotEmpty() }.groupBy { it.folder }.entries
        .sortedWith(compareByDescending<Map.Entry<String, List<LocalMedia>>> { it.key.equals("Camera", true) }.thenByDescending { it.value.size })
        .map { it.key to it.value.sortedByDescending { m -> m.toPhoto().time } }
