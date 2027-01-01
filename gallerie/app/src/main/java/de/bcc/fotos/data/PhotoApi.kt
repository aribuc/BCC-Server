package de.bcc.fotos.data

import android.net.Uri
import java.io.InputStream
import java.io.OutputStream

/**
 * What the Gallerie needs from the NAS: the end-to-end encrypted store (de.bcc.fotos.e2e.StoreApi).
 * All calls block (only call them from Dispatchers.IO). Errors: [ApiException] or IOException (offline).
 */
interface PhotoApi {
    /** true = encrypted store: then do not put a library in plain text on the phone. */
    val encrypted: Boolean

    fun syncLibrary(cache: LibraryCache): LibraryCache
    fun info(): Usage
    fun albums(): List<Album>
    fun albumItems(album: Long): List<Long>
    fun setFavorite(ids: List<Long>, favorite: Boolean)
    fun setArchived(ids: List<Long>, archived: Boolean)
    /** Editing info: [taken] null = the date stays; empty text removes place/description. */
    fun setInfo(id: Long, taken: Long?, place: String, desc: String)
    fun createAlbum(name: String): Album
    /** [shared] = true turns a private album into a family album (own photos are copied to the family folder). */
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
    /** Moves to the folder [dest] (is created). Returns the number. */
    fun move(items: List<NasMedia>, dest: String): Long
    /** To the trash (30 days). Returns the number. */
    fun delete(items: List<NasMedia>): Long
    /** Brings deleted photos back from the trash. Returns the number. */
    fun restore(items: List<NasMedia>): Int
    /** Which of these SHA-256 are on the NAS already? */
    fun exists(hashes: Collection<String>): Set<String>
    /** [uri]: file on the phone (for the video preview and photo data), otherwise `null`. */
    fun upload(dir: String, name: String, mtime: Long, sha256: String, size: Long, conflict: String = "skip", uri: Uri? = null,
               open: () -> InputStream): Uploaded
    fun thumbUrl(id: Long, size: Int): String
    fun fileUrl(id: Long): String
    fun logout()
}
