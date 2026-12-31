package de.bcc.fotos.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Was die Android-Fotoauswahl schon kennt: jede Foto-Kennung mit ihrem Stand (mtime) und der „Generation“, in der sie
 * neu oder geändert war. Die Auswahl fragt nur nach Änderungen seit ihrer letzten Generation.
 * Enthält nur Kennungen (Prüfsummen-Nummern) und Zahlen – keine Namen, nichts aus den verschlüsselten Fotos.
 */
@Serializable
data class CloudSync(
    val gen: Long = 0,
    /** id -> [stand, generation] */
    val items: Map<String, LongArray> = emptyMap(),
    /** id -> Generation, in der es verschwand */
    val deleted: Map<String, Long> = emptyMap(),
) {
    /** Neue Liste (id -> Stand): erhöht die Generation nur, wenn sich etwas geändert hat. */
    fun update(now: Map<String, Long>): CloudSync {
        val next = gen + 1
        var changed = false
        val items = HashMap<String, LongArray>(now.size)
        for ((id, v) in now) {
            val old = this.items[id]
            if (old != null && old[0] == v) items[id] = old
            else { items[id] = longArrayOf(v, next); changed = true }
        }
        val deleted = LinkedHashMap(this.deleted)
        now.keys.forEach { deleted.remove(it) }
        for (id in this.items.keys) if (id !in now) { deleted[id] = next; changed = true }
        if (!changed) return this
        val kept = if (deleted.size <= MAX_DELETED) deleted
            else deleted.entries.sortedByDescending { it.value }.take(MAX_DELETED).associate { it.key to it.value }
        return CloudSync(next, items, kept)
    }

    fun changedSince(g: Long): List<String> = items.filterValues { it[1] > g }.keys.toList()
    fun deletedSince(g: Long): List<String> = deleted.filterValues { it > g }.keys.toList()

    fun toJson(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private const val MAX_DELETED = 20_000
        private val JSON = Json { ignoreUnknownKeys = true }
        fun fromJson(text: String): CloudSync = try { JSON.decodeFromString(serializer(), text) } catch (e: Exception) { CloudSync() }
    }
}
