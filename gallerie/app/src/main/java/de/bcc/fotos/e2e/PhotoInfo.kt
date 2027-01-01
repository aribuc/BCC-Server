package de.bcc.fotos.e2e

import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Editing info: date, place, description in the field "x" of the encrypted metadata (as on the website). */
object PhotoInfo {
    /** Empty text removes the entry; [taken] null or nonsense = the date stays. The input is not changed. */
    fun withInfo(ox: JSONObject?, taken: Long?, place: String?, desc: String?): JSONObject {
        val x = if (ox != null) JSONObject(ox.toString()) else JSONObject()
        if (taken != null && taken > 0) x.put("taken", taken)
        fun text(k: String, v: String?, max: Int) {
            if (v == null) return
            val t = v.trim().take(max)
            if (t.isEmpty()) x.remove(k) else x.put(k, t)
        }
        text("place", place, 200)
        text("desc", desc, 2000)
        return x
    }

    /**
     * Photo data that was read from the file afterwards, together with what was already there (e.g. the references of an
     * edited version: orig, edit, hiddenBy). null = nothing new, then nothing should be stored either.
     */
    fun found(old: JSONObject?, x: JSONObject?): JSONObject? {
        val n = JSONObject((x ?: return null).toString())       // Numbers the way they come out again after storing
        if (n.keys().asSequence().all { old?.opt(it)?.toString() == n.get(it).toString() }) return null
        old?.keys()?.forEach { k -> if (!n.has(k)) n.put(k, old.get(k)) }
        return n
    }

    private val FMT = DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm")
    private val PARSE = DateTimeFormatter.ofPattern("d.M.uuuu H:m").withResolverStyle(ResolverStyle.STRICT)

    fun formatDate(sec: Long, zone: ZoneId): String = FMT.format(java.time.Instant.ofEpochSecond(sec).atZone(zone))

    /** "DD.MM.YYYY HH:MM" (local time) → UTC seconds, otherwise null. */
    fun parseDate(text: String, zone: ZoneId): Long? = try {
        LocalDateTime.parse(text.trim().replace(Regex(" +"), " "), PARSE).atZone(zone).toEpochSecond()
    } catch (e: Exception) { null }
}
