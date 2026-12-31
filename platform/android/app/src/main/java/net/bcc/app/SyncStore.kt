package net.bcc.app

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Settings of the sync (who is logged in, what to sync, last result). */
class SyncPrefs(c: Context) {
    private val p: SharedPreferences = c.getSharedPreferences("sync", Context.MODE_PRIVATE)

    var token: String? get() = p.getString("token", null); set(v) = p.edit().putString("token", v).apply()
    var user: String? get() = p.getString("user", null); set(v) = p.edit().putString("user", v).apply()
    var photos: Boolean get() = p.getBoolean("photos", false); set(v) = p.edit().putBoolean("photos", v).apply()
    /** Photo deleted on the phone -> also delete it on the NAS (goes to the NAS trash). */
    var deleteMirror: Boolean get() = p.getBoolean("delete_mirror", false); set(v) = p.edit().putBoolean("delete_mirror", v).apply()
    /** Storage volumes (phone, memory card) the photos were seen on: with a card taken out its photos are not deleted ones. */
    var volumes: Set<String> get() = p.getStringSet("volumes", null)?.toSet() ?: emptySet(); set(v) = p.edit().putStringSet("volumes", v).apply()
    var lastRun: Long get() = p.getLong("last_run", 0); set(v) = p.edit().putLong("last_run", v).apply()
    var lastResult: String get() = p.getString("last_result", "") ?: ""; set(v) = p.edit().putString("last_result", v).apply()
    var lastOk: Boolean get() = p.getBoolean("last_ok", true); set(v) = p.edit().putBoolean("last_ok", v).apply()
    var progress: String get() = p.getString("progress", "") ?: ""; set(v) = p.edit().putString("progress", v).apply()

    /** Name of this phone on the server (folder in the backups). */
    val device: String
        get() = p.getString("device", null) ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
            .replace("/", "-").trim().also { p.edit().putString("device", it).apply() }

    /** Backup folders picked by the user: tree URI + label (folder name on the server). */
    data class Folder(val uri: String, val label: String)

    var folders: List<Folder>
        get() {
            val a = JSONArray(p.getString("folders", "[]"))
            return (0 until a.length()).map { a.getJSONObject(it).let { o -> Folder(o.getString("uri"), o.getString("label")) } }
        }
        set(v) {
            val a = JSONArray()
            v.forEach { a.put(JSONObject().put("uri", it.uri).put("label", it.label)) }
            p.edit().putString("folders", a.toString()).apply()
        }

    /**
     * [name] signed in. The previous person chose what gets backed up from this phone: with another account that would
     * put their photos and folders into it, so it starts switched off there. The same person finds everything as it was.
     */
    fun signedIn(name: String) {
        if (otherPerson(user, name)) { photos = false; deleteMirror = false; folders = emptyList() }
        user = name
    }

    fun logout() {
        p.edit().remove("token").remove("user").remove("last_run").remove("last_result").remove("progress").apply()
    }
}

/** Is [now] somebody else than the person who was signed in [before]? Nobody was: no. */
fun otherPerson(before: String?, now: String) = before != null && !before.equals(now, ignoreCase = true)

/** PhotoDb path of a photo on the NAS: "store:<node id>". */
const val STORE = "store:"
/** PhotoDb path of a photo in the locked folder (not uploaded): "skip:<sha-256 hex>". */
const val SKIPPED = "skip:"
/** PhotoDb path of a photo taken back out of the locked folder (now e.g. in Galerie/…, not in Handy-Backup):
 *  "else:<node id>". Counts as backed up, but is never mirror-deleted (it is not a Handy-Backup copy). */
const val ELSEWHERE = "else:"

/**
 * PhotoDb entry for a photo whose content is already on the NAS, or null = upload it. [inBackup] = node with this content
 * in Handy-Backup; [anywhere] = such a node anywhere in the own space. Only a photo that was in the locked folder
 * ([known] "skip:") counts when it is elsewhere: taken out, it lands in Galerie/JJJJ/MM and must not come up twice.
 */
fun existingEntry(known: String?, inBackup: String?, anywhere: () -> String?): String? =
    inBackup?.let { STORE + it } ?: if (known?.startsWith(SKIPPED) == true) anywhere()?.let { ELSEWHERE + it } else null

/** Must this photo (PhotoDb entry [known], current [size]) be looked at again? New, changed, or skipped but no longer locked. */
fun photoTodo(known: Pair<String, Long>?, size: Long, skip: Set<String>): Boolean =
    known == null || known.second != size || (known.first.startsWith(SKIPPED) && known.first.removePrefix(SKIPPED) !in skip)

/** The saved photos that are really gone from the phone. One moved from the camera folder into an album ([other] = id -> size of all
 *  photos outside DCIM) keeps its number or, when it was copied there, at least its size: nobody deleted it, the NAS keeps it. */
fun leftPhone(known: Map<Long, Pair<String, Long>>, present: Set<Long>, other: Map<Long, Long>): Map<Long, Pair<String, Long>> {
    val sizes = other.values.toHashSet()
    return known.filter { (id, e) -> id !in present && id !in other && e.second !in sizes }
}

/** May a photo that left the phone be mirror-deleted on the NAS? Only a real store entry that is still there ([exists]);
 *  a skipped one or one whose row became a tombstone (moved into the locked folder) or was purged is just forgotten.
 *  [here] = entries of the photos that are on the phone now: a photo moved to another folder (it gets a new number) or
 *  one of two copies has left, but its content is still there and the NAS holds it only once. */
fun mirrorable(path: String, here: Set<String> = emptySet(), exists: (String) -> Boolean): Boolean =
    path.startsWith(STORE) && path !in here && exists(path.removePrefix(STORE))

/** Which photos are already on the NAS (MediaStore id -> NAS path + size). */
class PhotoDb(c: Context) : SQLiteOpenHelper(c, "sync.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE photos (id INTEGER PRIMARY KEY, path TEXT NOT NULL, size INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun all(): Map<Long, Pair<String, Long>> {
        val out = HashMap<Long, Pair<String, Long>>()
        readableDatabase.rawQuery("SELECT id, path, size FROM photos", null).use { c ->
            while (c.moveToNext()) out[c.getLong(0)] = c.getString(1) to c.getLong(2)
        }
        return out
    }

    fun put(id: Long, path: String, size: Long) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO photos (id, path, size) VALUES (?, ?, ?)", arrayOf<Any>(id, path, size))
    }

    fun remove(ids: Collection<Long>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.execSQL("DELETE FROM photos WHERE id = ?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clear() = writableDatabase.execSQL("DELETE FROM photos")
}
