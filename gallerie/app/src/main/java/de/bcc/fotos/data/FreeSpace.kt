package de.bcc.fotos.data

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.storage.StorageManager
import de.bcc.fotos.e2e.E2e

const val DAY_MS = 24L * 3600 * 1000

/**
 * "Speicher freigeben": phone photos and videos whose content provably lies on the NAS completely and encrypted.
 *
 * A photo only gets onto the list if all of this is true:
 *  - its checksum is known ([shaOf] gives it; never without a checksum),
 *  - the store knows it ([known]) and the upload is finished ([complete]; never half-uploaded ones),
 *  - it is not a favourite ([favorites], SHA-256 in lower case) – favourites stay on the phone,
 *  - with [olderThanDays] != null: the photo is at least this many days old (exactly at the limit already counts).
 *
 * Age = the later one of time taken and time of change, so that a photo edited just now does not count as "old".
 * [now] in milliseconds (like `System.currentTimeMillis()`).
 * Differs from the planned signature: [shaOf] as the last parameter, because [LocalMedia] itself has no checksum.
 */
fun freeable(
    local: List<LocalMedia>,
    known: (sha: String) -> Boolean,
    complete: (sha: String) -> Boolean,
    favorites: Set<String>,
    olderThanDays: Int?,
    now: Long,
    shaOf: (LocalMedia) -> String?,
): List<LocalMedia> {
    val fav = favorites.mapTo(HashSet()) { it.lowercase() }
    return local.filter { m ->
        val sha = shaOf(m)?.lowercase() ?: return@filter false
        if (!known(sha) || !complete(sha) || sha in fav) return@filter false
        oldEnough(m, olderThanDays, now)
    }
}

/** Point in time (ms) of the photo for checking its age: the later one of time taken and time of change. */
fun ageReference(m: LocalMedia): Long = maxOf(m.dateTaken ?: 0L, m.modified * 1000)

/** At least [days] days old (exactly at the limit already yes); `null` = no age limit. */
fun oldEnough(m: LocalMedia, days: Int?, now: Long): Boolean = days == null || now - ageReference(m) >= days * DAY_MS

/** Little room: less than 10 % of the phone's storage is free. */
fun lowStorage(free: Long, total: Long): Boolean = total > 0 && free * 10 < total

/** Note in the settings: does `StorageStatsManager` report less than 10 % free? `false` if it cannot be read. */
fun deviceStorageLow(context: Context): Boolean = runCatching {
    val s = context.getSystemService(StorageStatsManager::class.java)
    lowStorage(s.getFreeBytes(StorageManager.UUID_DEFAULT), s.getTotalBytes(StorageManager.UUID_DEFAULT))
}.getOrDefault(false)

/** What `freeProof` must know about a node of the store (without crypto). */
class ProofNode(val space: String, val sha: String?, val fp: String?, val size: Long, val chunks: Int, val favorite: Boolean)

/** See [computeFreeProof]. */
class FreeProof(val known: Set<String>, val complete: Set<String>, val favorites: Set<String>)

/**
 * The pure part of `StoreApi.freeProof`. [want] = SHA-256 looked for (lower case), [known] = those of them the store knows.
 *  - complete: own node in the index with a matching SHA, size > 0 and `chunks == chunksFor(size)`; otherwise, if only the
 *    fingerprint is known, a match of [serverHas] (the server only counts finished uploads).
 *  - favorites: favourite nodes with a SHA; favourite nodes without a SHA (not tidied up yet) through their fingerprint
 *    ([fpOf] per space). If the fingerprint of such a node cannot be computed (space key missing), everything counts
 *    as a favourite when in doubt (nothing is offered).
 */
suspend fun computeFreeProof(
    want: Set<String>, known: Set<String>, nodes: List<ProofNode>, own: String,
    fpOf: (space: String, sha: String) -> String?, serverHas: suspend (List<String>) -> Set<String>,
): FreeProof {
    val complete = HashSet<String>()
    for (n in nodes) {
        val h = n.sha ?: continue
        if (n.space == own && h in want && n.size > 0 && n.chunks == E2e.chunksFor(n.size)) complete += h
    }
    val byFp = (want - complete).filter { it in known }.mapNotNull { sha -> fpOf(own, sha)?.let { it to sha } }.toMap()
    if (byFp.isNotEmpty()) serverHas(byFp.keys.toList()).mapNotNullTo(complete) { byFp[it] }
    val fav = HashSet<String>()
    for (n in nodes) {
        if (!n.favorite) continue
        if (n.sha != null) { fav += n.sha; continue }
        val fp = n.fp
        if (fp == null) { fav += want; continue }          // neither SHA nor fingerprint: cannot be assigned
        for (sha in want) {
            val f = fpOf(n.space, sha)
            if (f == null) { fav += want; break }
            if (f == fp) fav += sha
        }
    }
    return FreeProof(known, complete, fav)
}
