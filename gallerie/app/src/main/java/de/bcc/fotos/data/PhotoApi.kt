package de.bcc.fotos.data

import android.net.Uri
import java.io.InputStream
import java.io.OutputStream

/**
 * Was die Gallerie vom NAS braucht: der Ende-zu-Ende-verschlüsselte Speicher (de.bcc.fotos.e2e.StoreApi).
 * Alle Aufrufe blockieren (nur aus Dispatchers.IO aufrufen). Fehler: [ApiException] oder IOException (offline).
 */
interface PhotoApi {
    /** true = verschlüsselter Speicher: dann keine Bibliothek im Klartext auf dem Handy ablegen. */
    val encrypted: Boolean

    fun syncLibrary(cache: LibraryCache): LibraryCache
    fun info(): Usage
    fun albums(): List<Album>
    fun albumItems(album: Long): List<Long>
    fun setFavorite(ids: List<Long>, favorite: Boolean)
    fun setArchived(ids: List<Long>, archived: Boolean)
    /** Infos bearbeiten: [taken] null = Datum bleibt; leerer Text entfernt Ort/Beschreibung. */
    fun setInfo(id: Long, taken: Long?, place: String, desc: String)
    fun createAlbum(name: String): Album
    /** [shared] = true macht aus einem privaten Album ein Familienalbum (eigene Fotos werden in den Familienordner kopiert). */
    fun updateAlbum(id: Long, name: String? = null, shared: Boolean? = null): Album
    fun deleteAlbum(id: Long)
    fun addToAlbum(id: Long, ids: List<Long>, copyToFamily: Boolean): Long
    fun removeFromAlbum(id: Long, ids: List<Long>)
    /** Photos and videos in the trash of the NAS. [sync] = ask the NAS first, otherwise what this phone already knows. */
    fun trash(sync: Boolean): List<NasTrash>
    /** Many at once; returns how many were still in the trash. */
    fun restoreTrash(ids: List<String>): Int
    fun purgeTrash(ids: List<String>): Int
    fun download(id: Long, out: OutputStream)
    /** Verschiebt in den Ordner [dest] (wird angelegt). Liefert die Anzahl. */
    fun move(items: List<NasMedia>, dest: String): Long
    /** In den Papierkorb (30 Tage). Liefert die Anzahl. */
    fun delete(items: List<NasMedia>): Long
    /** Holt gelöschte Fotos aus dem Papierkorb zurück. Liefert die Anzahl. */
    fun restore(items: List<NasMedia>): Int
    /** Welche dieser SHA-256 sind schon auf dem NAS? */
    fun exists(hashes: Collection<String>): Set<String>
    /** [uri]: Datei auf dem Handy (für Video-Vorschau und Fotodaten), sonst `null`. */
    fun upload(dir: String, name: String, mtime: Long, sha256: String, size: Long, conflict: String = "skip", uri: Uri? = null,
               open: () -> InputStream): Uploaded
    fun thumbUrl(id: Long, size: Int): String
    fun fileUrl(id: Long): String
    fun logout()
}
