package de.bcc.fotos.avi

import kotlin.math.max
import kotlin.math.min

/** Kleine AVI-Dateien, von Hand zusammengesetzt: so steht genau fest, was der Leser darin finden muss. */
internal object Hand {
    /** Wo das Verzeichnis steht und ab wo seine Stellen zählen. */
    enum class Way { PICTURES, FILE, LISTS, WRONG, NONE, CUT }

    fun s4(x: String) = ByteArray(x.length) { x[it].code.toByte() }
    fun w2(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte())
    fun w4(n: Int) = w2(n) + w2(n shr 16)
    private fun join(p: List<ByteArray>): ByteArray { val o = java.io.ByteArrayOutputStream(); p.forEach(o::write); return o.toByteArray() }
    fun chunk(id: String, vararg b: ByteArray): ByteArray { val all = join(b.toList()); return join(listOf(s4(id), w4(all.size), all, ByteArray(all.size and 1))) }
    fun list(id: String, vararg b: ByteArray) = chunk("LIST", s4(id), *b)
    private fun strh(kind: String, handler: String, scale: Int, rate: Int, n: Int, unit: Int) =
        chunk("strh", s4(kind), s4(handler), w4(0), w4(0), w4(0), w4(scale), w4(rate), w4(0), w4(n), w4(0), w4(0), w4(unit), ByteArray(8))

    /** Bilder einer Kamera: ohne die Tabellen, die jeder kennt, und in zwei Hälften. */
    val JPEGS = List(4) { n ->
        val k = n + 1
        byteArrayOf(-1, 0xd8.toByte(), -1, 0xc0.toByte(), 0, 11, 8, 0, 16, 0, 16, 1, 1, 0x11, 0, -1, 0xda.toByte(), 0, 8, 1, 1, 0, 0, 63, 0) +
            ByteArray(10 * k + (k and 1)) { (it and 127).toByte() } + byteArrayOf(-1, 0xd9.toByte())
    }
    val SOUNDS = List(4) { n -> ByteArray(800) { (it * (n + 1)).toByte() } }

    fun camera(way: Way, codec: String = "MJPG") = build(way, codec, JPEGS, SOUNDS, 10)

    /** `rate` Bilder je Sekunde und Ton mit 8000 Werten zu 8 Bit; `order` = in welcher Reihenfolge die Stücke in der Datei liegen (Spur, Nummer). */
    fun build(
        way: Way, codec: String, pictures: List<ByteArray>, sounds: List<ByteArray>, rate: Int,
        order: List<Pair<Int, Int>> = List(max(pictures.size, sounds.size)) { k -> listOf(0 to k, 1 to k) }.flatten().filter { (t, k) -> k < (if (t == 0) pictures else sounds).size },
    ): ByteArray {
        fun heads(v: ByteArray, s: ByteArray) = list(
            "hdrl", chunk("avih", w4(1_000_000 / rate), ByteArray(52)),
            list("strl", strh("vids", codec, 1, rate, pictures.size, 0), chunk("strf", w4(40), w4(16), w4(16), w2(1), w2(24), s4(codec), ByteArray(20)), v),
            list("strl", strh("auds", "\u0000\u0000\u0000\u0000", 1, 8000, sounds.sumOf { it.size }, 1), chunk("strf", w2(1), w2(1), w4(8000), w4(8000), w2(1), w2(8), w2(0)), s),
        )
        val none = if (way == Way.LISTS) chunk("indx", ByteArray(40)) else ByteArray(0)
        val head = heads(none, none); val base = 12 + head.size + 8
        class At(val track: Int, val from: Int, val len: Int) { val id get() = if (track == 0) "00dc" else "01wb" }
        val at = ArrayList<At>(); val movie = java.io.ByteArrayOutputStream().apply { write(s4("movi")) }
        for ((t, k) in order) { val b = (if (t == 0) pictures else sounds)[k]; at += At(t, movie.size(), b.size); movie.write(chunk(at.last().id, b)) }
        var top = head; var tail = ByteArray(0)
        if (way == Way.LISTS) {
            val (v, s) = List(2) { n ->
                val mine = at.filter { it.track == n }; val place = base + movie.size(); val id = if (n == 0) "00dc" else "01wb"
                val ix = chunk("ix0$n", w2(2), byteArrayOf(0, 1), w4(mine.size), s4(id), w4(base), w4(0), w4(0), *mine.map { w4(it.from + 8) + w4(it.len) }.toTypedArray())
                movie.write(ix)
                chunk("indx", w2(4), byteArrayOf(0, 0), w4(1), s4(id), w4(0), w4(0), w4(0), w4(place), w4(0), w4(ix.size), w4(4))
            }
            top = heads(v, s)
        } else if (way == Way.PICTURES || way == Way.FILE || way == Way.WRONG) {
            val add = when (way) { Way.FILE -> base; Way.WRONG -> 7; else -> 0 }
            tail = chunk("idx1", *at.map { s4(it.id) + w4(16) + w4(it.from + add) + w4(it.len) }.toTypedArray())
        }
        val open = way == Way.CUT                           // die Aufnahme brach ab: die Längen stehen noch auf 0
        val body = join(listOf(s4("AVI "), top, s4("LIST"), w4(if (open) 0 else movie.size()), movie.toByteArray(), tail))
        return join(listOf(s4("RIFF"), w4(if (open) 0 else body.size), body))
    }

    fun file(name: String) = javaClass.classLoader!!.getResourceAsStream("avi/$name")!!.readBytes()
    fun part(b: ByteArray, from: Long, to: Long) = b.copyOfRange(min(from, b.size.toLong()).toInt(), min(to, b.size.toLong()).toInt())
    fun give(r: AviReader, steps: Iterator<Need>, b: ByteArray): List<Need> { val all = ArrayList<Need>(); for (n in steps) { all += n; r.give(n.from, part(b, n.from, n.to)) }; return all }
    fun open(b: ByteArray): Avi = AviReader(b.size.toLong()).also { give(it, it.steps(), b) }.avi!!
    fun pieces(p: Pieces) = List(p.count) { p.at[it] to p.len[it] }
}
