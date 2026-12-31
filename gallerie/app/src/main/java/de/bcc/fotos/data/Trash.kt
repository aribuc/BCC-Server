package de.bcc.fotos.data

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore

/** How long Android and the NAS keep what was deleted. */
const val TRASH_SECONDS = 30L * 24 * 3600

/** Photo or video in the phone's trash (Android 11 and later), whichever app put it there. */
data class PhoneTrash(
    val media: LocalMedia,
    /** Unix seconds at which Android removes it (0 = unknown). */
    val expires: Long,
    /** Length of a video in ms (0 = unknown). */
    val duration: Long = 0,
) {
    val deletedAt: Long get() = if (expires > 0) expires - TRASH_SECONDS else media.modified
}

/** Photo or video in the trash of the NAS; [id] = store id. [behind] = checksums of the original hidden behind an edited photo. */
data class NasTrash(val id: String, val media: NasMedia, val deletedAt: Long, val purgeAt: Long, val behind: List<String> = emptyList())

/** One picture in the app's trash: on the phone, on the NAS or on both (same content). */
data class TrashEntry(
    val photo: Photo,
    val phone: List<PhoneTrash>,
    val nas: List<NasTrash>,
    /** The NAS still has this photo outside its trash: only a copy of it was deleted. */
    val kept: Boolean,
) {
    val key: String get() = photo.key
    val deletedAt: Long = maxOf(phone.maxOfOrNull { it.deletedAt } ?: 0, nas.maxOfOrNull { it.deletedAt } ?: 0)

    /** From then on it is gone from the last place, too (0 = unknown). */
    val ends: Long = maxOf(phone.maxOfOrNull { it.expires } ?: 0, nas.maxOfOrNull { it.purgeAt } ?: 0)

    /** Length of a video in ms, null = unknown. */
    val duration: Long? =
        phone.firstOrNull { it.duration > 0 }?.duration ?: nas.firstNotNullOfOrNull { it.media.duration }?.let { (it * 1000).toLong() }

    /** A day that has begun counts: just deleted = 30 days left. null = unknown. */
    fun daysLeft(now: Long): Int? = if (ends <= 0) null else ((ends - now + DAY - 1) / DAY).coerceIn(0, 30).toInt()

    private companion object { const val DAY = 24 * 3600L }
}

/**
 * One trash for phone and NAS, what was deleted last comes first. The same content (checksum) is one entry.
 * [sha] = checksums of the phone files (`hashKey` → SHA-256), [alive] = what the NAS still has outside its trash, [hide] = phone
 * copies with this content must not show up here (locked folder). The trash of the family folder belongs to everybody, so its
 * entries stay on their own.
 */
fun joinTrash(phone: List<PhoneTrash>, nas: List<NasTrash>, sha: Map<String, String>, alive: Set<String>, hide: (String) -> Boolean): List<TrashEntry> {
    class Slot(val sha: String?) { val phone = ArrayList<PhoneTrash>(1); val nas = ArrayList<NasTrash>(1) }
    val slots = LinkedHashMap<String, Slot>(phone.size + nas.size)
    val behind = HashMap<String, String>()          // the phone's copy of a hidden original belongs to the edited photo
    for (n in nas) {
        val s = n.media.sha256?.lowercase()
        val key = if (s != null && n.media.space != SPACE_FAMILY) s else "n:${n.id}"
        slots.getOrPut(key) { Slot(s) }.nas += n
        for (b in n.behind) behind.putIfAbsent(b.lowercase(), key)
    }
    for (p in phone) {
        val s = sha[p.media.hashKey]?.lowercase()
        if (s != null && hide(s)) continue
        slots.getOrPut(s?.let { if (it in slots) it else behind[it] ?: it } ?: "p:${p.media.id}") { Slot(s) }.phone += p
    }
    return slots.values.map { slot ->
        val kept = slot.sha != null && slot.sha in alive
        // the picture of the phone, but not the original in place of the edited photo
        val file = slot.phone.firstOrNull { slot.nas.isEmpty() || sha[it.media.hashKey].equals(slot.sha, ignoreCase = true) }?.media
        val photo = slot.nas.maxByOrNull { it.deletedAt }?.media?.toPhoto()?.copy(twin = file) ?: file!!.toPhoto().copy(saved = kept)
        TrashEntry(photo, slot.phone, slot.nas, kept)
    }.sortedWith(compareByDescending<TrashEntry> { it.deletedAt }.thenByDescending { it.photo.time }.thenBy { it.key })
}

/** Phone files without a checksum that could be on the NAS as well (same size): only for them it is worth computing one. */
fun unhashed(files: List<LocalMedia>, sha: Map<String, String>, nasSizes: Set<Long>): List<LocalMedia> =
    files.filter { it.size > 0 && it.size in nasSizes && it.hashKey !in sha }

private const val TRASH_FOLDER = ".trash-storage/"

/** Photos and videos in the phone's trash. Without the permission and before Android 11 (there is no trash): empty. */
fun queryPhoneTrash(context: Context): List<PhoneTrash> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
    val out = ArrayList<PhoneTrash>()
    val args = Bundle().apply {
        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MEDIA_ONLY)
        putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
    }
    val more = arrayOf(MediaStore.MediaColumns.DATE_EXPIRES, MediaStore.MediaColumns.DURATION)
    runCatching {
        context.contentResolver.query(MEDIA_FILES, MEDIA_COLUMNS + more, args, null)?.use { c ->
            while (c.moveToNext()) {
                val m = readMedia(c)
                // newer Android versions move the file into a hidden folder and add that to its path
                out += PhoneTrash(m.copy(path = m.path.removePrefix(TRASH_FOLDER)), c.getLong(MEDIA_COLUMNS.size), c.getLong(MEDIA_COLUMNS.size + 1))
            }
        }
    }
    return out
}
