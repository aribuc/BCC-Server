package de.bcc.fotos.avi

import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Die eigenen Decoder in C (`src/main/native`, gebaut mit `bauen.sh`): Bilder von DivX und Xvid, Ton in AC-3. Android bringt für
 * beides oft nichts mit. Die Daten kommen in direkten Puffern.
 */
internal object Native {
    init { System.loadLibrary("bccavi") }

    external fun filmOpen(): Long
    external fun filmClose(film: Long)
    external fun filmDecode(film: Long, data: ByteBuffer, from: Int, size: Int): Int
    external fun filmFinish(film: Long): Int
    external fun filmRestart(film: Long)
    external fun filmHurry(film: Long, on: Int)
    external fun filmInfo(film: Long, what: Int): Int
    external fun filmPicture(film: Long, i: Int, to: ByteBuffer): Int

    external fun soundOpen(): Long
    external fun soundClose(sound: Long)
    external fun soundRestart(sound: Long)
    external fun soundDecode(sound: Long, data: ByteBuffer, from: Int, size: Int, to: ByteBuffer, at: Int): Int
}

/** Decodiert ein DivX- oder Xvid-Video. Alle Videos teilen sich Speicher in mpeg4.c: es geht immer nur ein Aufruf auf einmal. */
internal class Film : AutoCloseable {
    private var film = synchronized(ONE) { Native.filmOpen() }.also { if (it == 0L) throw OutOfMemoryError("Film") }

    /** Ein Paket der Datei. Zahl der Bilder, die jetzt fertig sind (auch ausgelassene zählen); -1 = das kann er nicht. */
    fun decode(data: ByteBuffer, from: Int, size: Int): Int = synchronized(ONE) { Native.filmDecode(film, data, from, size) }
    /** Es kommt nichts mehr: das Bild, das noch gewartet hat. */
    fun finish(): Int = synchronized(ONE) { Native.filmFinish(film) }
    /** Das nächste Paket fängt woanders an, mit einem ganzen Bild. */
    fun restart() = synchronized(ONE) { Native.filmRestart(film) }
    /** Bilder auslassen, die kein anderes braucht. */
    fun hurry(on: Boolean) = synchronized(ONE) { Native.filmHurry(film, if (on) 1 else 0) }
    /** Bild `i` des letzten Aufrufs als Rot, Grün, Blau, Deckkraft; false = ausgelassen oder kaputt. */
    fun picture(i: Int, to: ByteBuffer): Boolean = synchronized(ONE) { Native.filmPicture(film, i, to) != 0 }

    val width get() = info(0)
    val height get() = info(1)
    /** Breite : Höhe, wie es aussehen soll */
    val shape: Double get() { val h = info(1) * info(3); return if (h > 0) info(0) * info(2).toDouble() / h else 0.0 }
    /** Ein Bild ist fertig, kommt aber erst nach dem nächsten Paket dran. */
    val waiting get() = info(5) != 0
    private fun info(what: Int) = synchronized(ONE) { Native.filmInfo(film, what) }

    override fun close() = synchronized(ONE) { if (film != 0L) Native.filmClose(film); film = 0 }

    private companion object { val ONE = Any() }
}

/**
 * Sagt zu jedem fertigen Bild, an welchen Platz des Videos es gehört. Ein Paket der Datei kann kein, ein oder zwei Bilder enthalten, und
 * manches Bild kommt erst nach dem nächsten Paket dran.
 */
internal class FilmOrder(private val v: VideoTrack) : AutoCloseable {
    val film = Film()
    private var next = 0; private var first = true

    // Manche Programme schreiben die Angaben zum Video nur in den Kopf der Datei
    init { val x = v.extra; if (x.size > 8) film.decode(ByteBuffer.allocateDirect(x.size).put(x), 0, x.size) }

    /** Das nächste Paket ist ein ganzes Bild von irgendwo. */
    fun restart() { film.restart(); first = true }

    /**
     * Das Paket am Platz `place`: für jedes fertige Bild `on(Nummer für [Film.picture], Platz)`. Vor dem Platz `from` sieht es keiner:
     * dort fehlen die Bilder, die kein anderes braucht.
     */
    fun put(d: ByteBuffer, size: Int, place: Int, from: Int = 0, on: (i: Int, place: Int) -> Unit) {
        if (first) { next = place; first = false }
        next = max(next, if (film.waiting) place - 1 else place)        // davor waren leere Plätze: das Bild, das noch wartet, gehört an den letzten davon
        film.hurry(next + 1 < from)                                     // im Paket kann vor dem Zwischenbild noch das wartende Bild fertig werden
        val n = film.decode(d, 0, size)
        if (n < 0) throw UnknownFormat(AviFormat.codecName(v.codec))
        for (i in 0 until n) on(i, next++)
        next = max(next, if (film.waiting) place else place + 1)
    }
    fun end(on: (i: Int, place: Int) -> Unit) { for (i in 0 until film.finish()) on(i, next++) }

    override fun close() = film.close()
}

/** Decodiert AC-3 zu Stereo mit 16 Bit. */
internal class Ac3Sound : AutoCloseable {
    private var sound = synchronized(Native) { Native.soundOpen() }.also { if (it == 0L) throw OutOfMemoryError("Ton") }

    fun restart() = Native.soundRestart(sound)
    /** Ein Rahmen -> [BYTES] ab `at`; false = er war kaputt. */
    fun decode(data: ByteBuffer, from: Int, size: Int, to: ByteBuffer, at: Int): Boolean = Native.soundDecode(sound, data, from, size, to, at) != 0
    override fun close() { if (sound != 0L) Native.soundClose(sound); sound = 0 }

    companion object { const val SAMPLES = 1536; const val BYTES = SAMPLES * 4 }
}
