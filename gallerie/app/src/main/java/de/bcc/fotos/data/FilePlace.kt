package de.bcc.fotos.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import de.bcc.fotos.backup.Backup
import de.bcc.fotos.e2e.PhotoData

/**
 * Android takes the place out of every photo and video that an app reads without ACCESS_MEDIA_LOCATION. Up to 1.0.39 this app did
 * not have that permission: what it saved on the NAS carries no place, and its checksum is not the one of the file on the phone.
 */
object FilePlace {
    fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * The photos were allowed before this version asked for the place as well. Both belong to the same group of permissions: asking
     * for it now is answered by Android itself, nobody sees a question. (With "nur ausgewählte Fotos" that is not certain.)
     */
    fun missing(context: Context): Boolean = !allowed(context) && context.checkSelfPermission(
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE,
    ) == PackageManager.PERMISSION_GRANTED

    /** Latitude and longitude as the file on the phone says; null = it says nothing. */
    fun of(context: Context, m: LocalMedia): Pair<Double, Double>? = PhotoData.header(context, m.uri, m.video)?.let(PhotoData::place)

    /** The checksum of the file without its place, as older versions saw it; null = this Android can't tell. */
    fun oldSha(context: Context, m: LocalMedia): String? {
        // (before Android 12 see [sameShot])
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !allowed(context)) return null
        return runCatching { MediaStore.getRedactedUri(context.contentResolver, m.uri) }.getOrNull()?.let { Backup.sha256(context, it) }
    }

    /**
     * Before Android 12 the old checksum cannot be computed. But taking the place out only blanks it: name, size to the byte and
     * the second it was taken stay the same. [taken] = that second as the file says, [nas] = saved photos of this size without a
     * place. The checksum of the saved one, null = there is none.
     */
    fun sameShot(m: LocalMedia, taken: Long?, nas: List<NasMedia>): String? = if (taken == null || taken <= 0) null
        else nas.firstOrNull { it.size == m.size && it.taken == taken && it.name.equals(m.name, ignoreCase = true) }?.sha256
}

/** Under which checksum a file counts as saved: its own, or the one without its place ([old]). null = it is not saved yet. */
inline fun savedAs(sha: String?, old: String?, known: (String) -> Boolean): String? = when {
    sha != null && known(sha) -> sha
    old != null && known(old) -> old
    else -> null
}
