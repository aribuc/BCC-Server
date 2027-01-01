package de.bcc.fotos.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What Android's photo picker already knows: every photo id with its state (mtime) and the "generation" in which it
 * was new or changed. The picker only asks for changes since its last generation.
 * Contains only ids (checksum numbers) and numbers – no names, nothing from the encrypted photos.
 */
@Serializable
data class CloudSync(
    val gen: Long = 0,
    /** id -> [stand, generation] */
    val items: Map<String, LongArray> = emptyMap(),
    /** id -> generation in which it disappeared */
    val deleted: Map<String, Long> = emptyMap(),
) {
    /** New list (id -> state): raises the generation only if something has changed. */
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
