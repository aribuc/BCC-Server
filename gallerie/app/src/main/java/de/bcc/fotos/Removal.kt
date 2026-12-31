package de.bcc.fotos

import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.TrashEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/*
 * Deleting, bringing back and deleting for good when a photo lies on the phone and on the NAS. Android asks the person before
 * another app's file changes, and they may say no; the NAS may be out of reach. Whatever happens, no photo may end up deleted
 * on one side only without the person being told.
 */

/** Photos on this phone. Each call returns the ids of the files for which it really happened. */
interface PhoneBin {
    /** Removed files lie in Android's trash and can come back (Android 11 and later); otherwise they are gone at once. */
    val keeps: Boolean
    suspend fun remove(files: List<LocalMedia>): Set<Long>
    suspend fun bringBack(files: List<LocalMedia>): Set<Long>
    suspend fun purge(files: List<LocalMedia>): Set<Long>
}

/** Photos on the NAS ([NasMedia]) and in its trash (store ids). Each call works completely or throws. */
interface NasBin {
    suspend fun remove(items: List<NasMedia>)
    suspend fun bringBack(items: List<NasMedia>)
    suspend fun restore(ids: List<String>)
    suspend fun purge(ids: List<String>)
}

/** A photo chosen for deletion with everything that belongs to it: its original on the NAS and its copies on the phone. */
data class Doomed(val photo: Photo, val nas: NasMedia?, val phone: List<LocalMedia>)

/**
 * [done] = deleted everywhere, [refused] = the person told Android no, so they are where they were, [stuck] = refused, but the
 * NAS could no longer be reached to bring its part back: it lies in the trash there. [error] = the NAS did not take part, then
 * nothing was deleted at all (except for [stuck]).
 */
class Removed(val done: List<Doomed>, val refused: List<Doomed>, val stuck: Int = 0, val error: Exception? = null)

/** What the server takes in one request. */
private const val NAS_BLOCK = 1000

/** Deletes [list] into the trash on both sides. The NAS comes first: it can be taken back without another question. */
suspend fun removePhotos(list: List<Doomed>, phone: PhoneBin, nas: NasBin): Removed {
    val sent = ArrayList<NasMedia>()
    val all = list.mapNotNull { it.nas }
    try {
        for (part in all.chunked(NAS_BLOCK)) {
            nas.remove(part)
            sent += part
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) { takeBack(all.take(sent.size + NAS_BLOCK), nas) }
        throw e
    } catch (e: Exception) {
        return Removed(emptyList(), emptyList(), takeBack(sent, nas), e)
    }
    val files = list.flatMap { it.phone }
    val gone = try {
        if (files.isEmpty()) emptySet() else phone.remove(files)
    } catch (e: CancellationException) {
        // the page was closed before Android's question was answered: better on the NAS once more than on one side only
        withContext(NonCancellable) { takeBack(sent, nas) }
        throw e
    }
    val (done, refused) = list.partition { d -> d.phone.all { it.id in gone } }
    return Removed(done, refused, takeBack(refused.mapNotNull { it.nas }, nas))
}

/** How many could not be brought back. */
private suspend fun takeBack(items: List<NasMedia>, nas: NasBin): Int = if (items.isEmpty()) 0 else try {
    nas.bringBack(items)
    0
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    items.size
}

/**
 * What became of an undo or of a request in the trash. [refused] = the person told Android no. If the NAS did not take part
 * ([error]): [half] = done on the phone, still to do on the NAS, [failed] = lies on the NAS only, so nothing happened.
 */
class Outcome(val done: Int, val refused: Int = 0, val half: Int = 0, val failed: Int = 0, val error: Exception? = null)

/** Takes a deletion back on both sides, also when one of them does not take part. */
suspend fun undoRemoval(list: List<Doomed>, phone: PhoneBin, nas: NasBin): Outcome {
    val files = list.flatMap { it.phone }
    val back = if (files.isEmpty()) emptySet() else phone.bringBack(files)
    val (go, refused) = list.partition { d -> d.phone.all { it.id in back } }
    val items = list.mapNotNull { it.nas }
    try {
        if (items.isNotEmpty()) nas.bringBack(items)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val open = go.filter { it.nas != null }
        val half = open.count { it.phone.isNotEmpty() }
        return Outcome(go.size - open.size, refused.size, half, open.size - half, e)
    }
    return Outcome(go.size, refused.size)
}

/** Restores entries of the trash wherever they lie. */
suspend fun restoreEntries(list: List<TrashEntry>, phone: PhoneBin, nas: NasBin) = both(list, nas::restore, phone::bringBack)

/** Deletes entries of the trash for good, on both sides. What the NAS has outside its trash is never touched. */
suspend fun purgeEntries(list: List<TrashEntry>, phone: PhoneBin, nas: NasBin) = both(list, nas::purge, phone::purge)

/** The phone first, because the person can still say no there: then the NAS keeps its part as well. */
private suspend fun both(list: List<TrashEntry>, onNas: suspend (List<String>) -> Unit, onPhone: suspend (List<LocalMedia>) -> Set<Long>): Outcome {
    val files = list.flatMap { e -> e.phone.map { it.media } }
    val ok = if (files.isEmpty()) emptySet() else onPhone(files)
    // refused altogether = the person changed their mind: leave the NAS alone, too
    if (files.isNotEmpty() && ok.isEmpty()) return Outcome(0, list.size)
    val (go, refused) = list.partition { e -> e.phone.all { it.media.id in ok } }
    val open = go.filterTo(ArrayList()) { it.nas.isNotEmpty() }
    try {
        while (open.isNotEmpty()) {
            val part = open.take(NAS_BLOCK)
            onNas(part.flatMap { e -> e.nas.map { it.id } })
            open.subList(0, part.size).clear()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val half = open.count { it.phone.isNotEmpty() }
        return Outcome(go.size - open.size, refused.size, half, open.size - half, e)
    }
    return Outcome(go.size, refused.size)
}
