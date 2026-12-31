package de.bcc.fotos.e2e

import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Infos bearbeiten: Datum, Ort, Beschreibung im Feld "x" der verschlüsselten Metadaten (wie auf der Website). */
object PhotoInfo {
    /** Leerer Text entfernt den Eintrag; [taken] null oder unsinnig = Datum bleibt. Die Eingabe wird nicht verändert. */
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
     * Fotodaten, die nachträglich aus der Datei gelesen wurden, zusammen mit dem, was schon dabeistand (z. B. die Verweise einer
     * bearbeiteten Fassung: orig, edit, hiddenBy). null = nichts Neues, dann soll auch nichts gespeichert werden.
     */
    fun found(old: JSONObject?, x: JSONObject?): JSONObject? {
        val n = JSONObject((x ?: return null).toString())       // Zahlen so, wie sie gespeichert wieder herauskommen
        if (n.keys().asSequence().all { old?.opt(it)?.toString() == n.get(it).toString() }) return null
        old?.keys()?.forEach { k -> if (!n.has(k)) n.put(k, old.get(k)) }
        return n
    }

    private val FMT = DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm")
    private val PARSE = DateTimeFormatter.ofPattern("d.M.uuuu H:m").withResolverStyle(ResolverStyle.STRICT)

    fun formatDate(sec: Long, zone: ZoneId): String = FMT.format(java.time.Instant.ofEpochSecond(sec).atZone(zone))

    /** "TT.MM.JJJJ HH:MM" (Ortszeit) → UTC-Sekunden, sonst null. */
    fun parseDate(text: String, zone: ZoneId): Long? = try {
        LocalDateTime.parse(text.trim().replace(Regex(" +"), " "), PARSE).atZone(zone).toEpochSecond()
    } catch (e: Exception) { null }
}
