package de.bcc.fotos

import android.app.PendingIntent
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.MEDIA_FILES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Android refuses requests with more than 2,000 files. */
const val PHONE_BLOCK = 2000

/** A question only Android may ask before an app changes files of other apps. The page shows it once ([shown]). */
class SystemAsk(val sender: IntentSender) {
    var shown = false
    internal val answer = CompletableDeferred<Boolean>()
}

/**
 * Changes photos in the phone's own library. It belongs to the ViewModel, not to a page: turning the phone while Android asks
 * must not lose the answer.
 */
class PhoneFiles(private val context: Context) : PhoneBin {
    /** Android's question that is open right now. */
    var ask by mutableStateOf<SystemAsk?>(null)
        private set

    /** One request after the other. */
    private val turn = Mutex()

    fun answered(ok: Boolean) { ask?.answer?.complete(ok) }

    override val keeps = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** The person has not allowed "Medienverwaltung" (possible since Android 12), so Android asks at every deletion. */
    val canStopAsking: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !MediaStore.canManageMedia(context)

    /** Android asks once more by itself. */
    val asks: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || canStopAsking

    /** Android 11 and later: into the trash for 30 days. Before that there is none: deleted for good. */
    override suspend fun remove(files: List<LocalMedia>): Set<Long> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) request(files, { MediaStore.createTrashRequest(context.contentResolver, it, true) }) { it != false }
        else each(files) { context.contentResolver.delete(it.uri, null, null) > 0 }

    override suspend fun bringBack(files: List<LocalMedia>): Set<Long> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) request(files, { MediaStore.createTrashRequest(context.contentResolver, it, false) }) { it == false }
        else emptySet()

    /** Only what still lies in the trash: a photo another app has brought back in the meantime stays. */
    override suspend fun purge(files: List<LocalMedia>): Set<Long> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) request(files, { MediaStore.createDeleteRequest(context.contentResolver, it) }, { it }) { it == null }
        else emptySet()

    /** Deletes normal photos for good, past the trash. */
    suspend fun erase(files: List<LocalMedia>): Set<Long> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) request(files, { MediaStore.createDeleteRequest(context.contentResolver, it) }) { it == null }
        else each(files) { context.contentResolver.delete(it.uri, null, null) > 0 }

    /** Moves files into another folder of the phone ([path] = "Pictures/Urlaub/"). */
    suspend fun move(files: List<LocalMedia>, path: String): Set<Long> {
        val done = HashSet<Long>()
        fun put(f: LocalMedia) = (context.contentResolver.update(f.uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, path) }, null, null) > 0)
            .also { if (it) done += f.id }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return each(files, ::put)
        turn.withLock {
            for (part in files.chunked(PHONE_BLOCK)) {
                if (!question(MediaStore.createWriteRequest(context.contentResolver, part.map { it.uri }).intentSender)) break
                withContext(Dispatchers.IO) { part.forEach { f -> runCatching { put(f) } } }
            }
        }
        return done
    }

    /**
     * Asks in blocks, a refusal ends it. What counts is not the answer but what the files are afterwards: [good] gets
     * null = gone, true = in the trash, false = a normal photo. [may] gets the same (true = in the trash) and says which files
     * may be touched at all.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun request(files: List<LocalMedia>, make: (List<Uri>) -> PendingIntent, may: (Boolean) -> Boolean = { true },
                                good: (Boolean?) -> Boolean): Set<Long> = turn.withLock {
        val done = HashSet<Long>()
        for (part in files.distinctBy { it.id }.chunked(PHONE_BLOCK)) {
            // already as wanted (another app was faster): Android would refuse the whole request because of a missing file
            val before = withContext(Dispatchers.IO) { trashed(part.map { it.id }) }
            val (ready, todo) = part.partition { good(before[it.id]) }
            done += ready.map { it.id }
            val there = todo.filter { f -> before[f.id]?.let(may) == true }
            if (there.isEmpty()) continue
            val sender = withContext(Dispatchers.IO) { runCatching { make(there.map { it.uri }).intentSender } }.getOrNull() ?: break
            val ok = question(sender)
            val now = withContext(Dispatchers.IO) { trashed(there.map { it.id }) }
            done += there.filter { good(now[it.id]) }.map { it.id }
            if (!ok) break
        }
        done
    }

    private suspend fun question(sender: IntentSender): Boolean = withContext(Dispatchers.Main) {
        val a = SystemAsk(sender)
        ask = a
        try { a.answer.await() } finally { ask = null }
    }

    /** Which of these files exist and whether they lie in the trash. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun trashed(ids: List<Long>): Map<Long, Boolean> {
        val out = HashMap<Long, Boolean>(ids.size * 2)
        for (part in ids.chunked(500)) {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns._ID} IN (${part.joinToString(",")})")
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }
            context.contentResolver.query(MEDIA_FILES, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED), args, null)
                ?.use { c -> while (c.moveToNext()) out[c.getLong(0)] = c.getInt(1) == 1 }
        }
        return out
    }

    /** Android 10: one file after the other, each with Android's question if another app made it. A refusal ends it. */
    private suspend fun each(files: List<LocalMedia>, change: (LocalMedia) -> Boolean): Set<Long> = turn.withLock {
        val done = HashSet<Long>()
        for (f in files.distinctBy { it.id }) {
            val need = try {
                if (withContext(Dispatchers.IO) { change(f) }) done += f.id
                continue
            } catch (e: SecurityException) {
                (e as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender ?: continue
            }
            if (!question(need)) break
            if (withContext(Dispatchers.IO) { runCatching { change(f) }.getOrDefault(false) }) done += f.id
        }
        done
    }
}
