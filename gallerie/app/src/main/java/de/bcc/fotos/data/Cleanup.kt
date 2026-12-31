package de.bcc.fotos.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Aufräum-Vorschläge: Screenshots, unscharfe Fotos, Serienbilder. Reine Logik, Port von
 * web/apps/nas/src/photos/cleanup.ts (gleiche Zahlen und Regeln). Die Pixel kommen aus dem 256-px-Vorschaubild.
 */
object Cleanup {
    /** Typische Bildschirmgrößen von Handys und Rechnern (beide Ausrichtungen). */
    private val SCREENS = setOf(
        "720x1280", "720x1440", "750x1334", "828x1792", "1080x1920", "1080x2160", "1080x2220", "1080x2340", "1080x2400", "1080x2408",
        "1170x2532", "1179x2556", "1284x2778", "1290x2796", "1440x2560", "1440x3040", "1440x3088", "1440x3200", "1344x2992",
        "1280x720", "1366x768", "1440x900", "1536x864", "1600x900", "1920x1080", "1920x1200", "2560x1440", "2560x1600", "3440x1440", "3840x2160",
    )
    private val SHOT_NAME = Regex("^Screenshot[_ -]", RegexOption.IGNORE_CASE)

    /**
     * Unter dieser Laplace-Varianz (256-px-Vorschau) gilt ein Foto als unscharf. Wie auf der Website abgestimmt an
     * 64x64-Testbildern (Schachbrett 4 px, Kontrast 25/230): scharf 60 000, Box-Weichzeichner r=1 4 800, r=2 690, r=3 31, leer 0.
     * Lieber ein unscharfes Foto zu wenig vorschlagen als ein scharfes zu viel.
     */
    const val BLUR_LIMIT = 100.0

    fun isVideo(p: NasMedia) = p.kind == "video" || p.mime.startsWith("video/")
    fun isLocked(p: NasMedia) = p.space.startsWith("locked:")
    fun whenOf(p: NasMedia): Long = p.taken ?: p.mtime
    private fun cam(p: NasMedia) = p.camera?.takeIf { it.isNotEmpty() }

    fun isScreenshot(p: NasMedia): Boolean {
        if (isVideo(p)) return false
        if (SHOT_NAME.containsMatchIn(p.name) || p.path.contains("/Screenshots/")) return true
        val w = p.width ?: 0
        val h = p.height ?: 0
        if (cam(p) != null || w == 0 || h == 0) return false
        return "${w}x$h" in SCREENS || "${h}x$w" in SCREENS
    }

    /** Gleiche Kamera, jedes Bild höchstens 2 s nach dem vorigen, mindestens 2 je Gruppe, zeitlich geordnet. */
    fun bursts(ps: List<NasMedia>): List<List<NasMedia>> {
        val s = ps.filter { !isVideo(it) && cam(it) != null }.sortedWith(compareBy<NasMedia> { whenOf(it) }.thenBy { it.name })
        val out = ArrayList<List<NasMedia>>()
        var cur = ArrayList<NasMedia>()
        fun flush() { if (cur.size >= 2) out.add(cur); cur = ArrayList() }
        for (p in s) {
            val last = cur.lastOrNull()
            if (last != null && (cam(last) != cam(p) || whenOf(p) - whenOf(last) > 2)) flush()
            cur.add(p)
        }
        flush()
        return out
    }

    /** Varianz des 3x3-Laplace (0 1 0 / 1 -4 1 / 0 1 0) über die inneren Pixel eines 8-Bit-Graubilds. */
    fun sharpness(gray: ByteArray, w: Int, h: Int): Double {
        if (w < 3 || h < 3) return 0.0
        var n = 0
        var sum = 0.0
        var sq = 0.0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val l = (gray[i - 1].toInt() and 0xff) + (gray[i + 1].toInt() and 0xff) + (gray[i - w].toInt() and 0xff) +
                    (gray[i + w].toInt() and 0xff) - 4 * (gray[i].toInt() and 0xff)
                sum += l
                sq += l.toDouble() * l
                n++
            }
        }
        val mean = sum / n
        return sq / n - mean * mean
    }

    data class Suggestions(val screens: List<NasMedia>, val blurry: List<NasMedia>, val bursts: List<List<NasMedia>>)

    /** Nie gesperrte oder archivierte Fotos, nichts schon Gemerktes, keine Videos (Screenshots/Unschärfe nur für Bilder). */
    fun suggestions(ps: List<NasMedia>, sharp: Map<Long, Double>, kept: Set<Long>): Suggestions {
        val ok = ps.filter { !isLocked(it) && !it.archived && it.id !in kept && !isVideo(it) }
        val screens = ok.filter(::isScreenshot)
        val rest = ok.filter { !isScreenshot(it) }
        val blurry = rest.filter { val s = sharp[it.id]; s != null && s < BLUR_LIMIT }
        return Suggestions(screens, blurry, bursts(rest))
    }

    /**
     * Liest die gemerkten Ids (Store-Ids als JSON-Liste, gemeinsam mit der Website). Fehlt der Eintrag: leer. Ein
     * fehlgeschlagenes Lesen WIRFT (und gilt nie als „nichts gemerkt“, sonst würde es beim Speichern überschrieben).
     */
    suspend fun loadKept(read: suspend () -> String?): Set<String> {
        return parseKept(read())
    }

    /** Die gemerkte Liste aus ihrem JSON-Text (null = keine). */
    fun parseKept(json: String?): Set<String> {
        if (json == null) return emptySet()
        val v = Json.parseToJsonElement(json)
        if (v is JsonNull) return emptySet()
        return (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }?.toSet() ?: emptySet()
    }

    fun keptJson(ids: Set<String>): String = JsonArray(ids.map { JsonPrimitive(it) }).toString()

    /** Schärfe-Zwischenspeicher als Text: „id:mtime=wert“ je Zeile. */
    fun encodeScores(m: Map<String, Double>): ByteArray = m.entries.joinToString("\n") { "${it.key}=${it.value}" }.toByteArray(Charsets.UTF_8)

    fun decodeScores(b: ByteArray?): MutableMap<String, Double> {
        val out = HashMap<String, Double>()
        if (b == null) return out
        for (line in String(b, Charsets.UTF_8).lineSequence()) {
            val i = line.lastIndexOf('=')
            val v = if (i > 0) line.substring(i + 1).toDoubleOrNull() else null
            if (v != null && v.isFinite()) out[line.substring(0, i)] = v
        }
        return out
    }

    fun scoreKey(p: NasMedia) = "${p.id}:${p.mtime}"
}
