package de.bcc.fotos.data

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.storage.StorageManager
import de.bcc.fotos.e2e.E2e

const val DAY_MS = 24L * 3600 * 1000

/**
 * „Speicher freigeben“: Handy-Fotos und -Videos, deren Inhalt nachweislich vollständig und verschlüsselt auf dem NAS liegt.
 *
 * Ein Foto kommt nur in die Liste, wenn alles zutrifft:
 *  - seine Prüfsumme ist bekannt ([shaOf] liefert sie; ohne Prüfsumme nie),
 *  - der Speicher kennt sie ([known]) und der Upload ist abgeschlossen ([complete]; halb hochgeladene nie),
 *  - sie ist kein Favorit ([favorites], SHA-256 in Kleinbuchstaben) – Favoriten bleiben auf dem Handy,
 *  - bei [olderThanDays] != null: das Foto ist mindestens so viele Tage alt (genau an der Grenze zählt es schon).
 *
 * Alter = der spätere von Aufnahmezeit und Änderungszeit, damit ein frisch bearbeitetes Foto nicht als „alt“ gilt.
 * [now] in Millisekunden (wie `System.currentTimeMillis()`).
 * Abweichung von der Plan-Signatur: [shaOf] als letzter Parameter, weil [LocalMedia] selbst keine Prüfsumme trägt.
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

/** Zeitpunkt (ms) des Fotos für die Altersprüfung: der spätere von Aufnahme- und Änderungszeit. */
fun ageReference(m: LocalMedia): Long = maxOf(m.dateTaken ?: 0L, m.modified * 1000)

/** Mindestens [days] Tage alt (genau an der Grenze schon ja); `null` = keine Altersgrenze. */
fun oldEnough(m: LocalMedia, days: Int?, now: Long): Boolean = days == null || now - ageReference(m) >= days * DAY_MS

/** Wenig Platz: weniger als 10 % des Handy-Speichers frei. */
fun lowStorage(free: Long, total: Long): Boolean = total > 0 && free * 10 < total

/** Hinweis in den Einstellungen: meldet `StorageStatsManager` weniger als 10 % frei? `false`, wenn es sich nicht lesen lässt. */
fun deviceStorageLow(context: Context): Boolean = runCatching {
    val s = context.getSystemService(StorageStatsManager::class.java)
    lowStorage(s.getFreeBytes(StorageManager.UUID_DEFAULT), s.getTotalBytes(StorageManager.UUID_DEFAULT))
}.getOrDefault(false)

/** Was `freeProof` über einen Knoten des Speichers wissen muss (ohne Krypto). */
class ProofNode(val space: String, val sha: String?, val fp: String?, val size: Long, val chunks: Int, val favorite: Boolean)

/** Siehe [computeFreeProof]. */
class FreeProof(val known: Set<String>, val complete: Set<String>, val favorites: Set<String>)

/**
 * Der reine Teil von `StoreApi.freeProof`. [want] = gesuchte SHA-256 (klein), [known] = vom Speicher gekannte davon.
 *  - complete: eigener Knoten im Index mit passender SHA, Größe > 0 und `chunks == chunksFor(size)`; sonst, wenn nur der
 *    Fingerabdruck bekannt ist, ein Treffer von [serverHas] (der Server zählt nur abgeschlossene Uploads).
 *  - favorites: Favorit-Knoten mit SHA; Favorit-Knoten ohne SHA (noch nicht aufgeräumt) über ihren Fingerabdruck
 *    ([fpOf] je Raum). Lässt sich der Fingerabdruck eines solchen Knotens nicht berechnen (Raumschlüssel fehlt), gilt im
 *    Zweifel alles als Favorit (nichts wird angeboten).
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
        if (fp == null) { fav += want; continue }          // weder SHA noch Fingerabdruck: nicht zuordenbar
        for (sha in want) {
            val f = fpOf(n.space, sha)
            if (f == null) { fav += want; break }
            if (f == fp) fav += sha
        }
    }
    return FreeProof(known, complete, fav)
}
