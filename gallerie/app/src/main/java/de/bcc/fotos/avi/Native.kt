package de.bcc.fotos.avi

import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Our own decoders in C (`src/main/native`, built with `build.sh`): frames of DivX and Xvid, sound in AC-3. Android often brings
 * nothing for either. The data comes in direct buffers.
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

/** Decodes a DivX or Xvid video. All videos share memory in mpeg4.c: only one call works at a time. */
internal class Film : AutoCloseable {
    private var film = synchronized(ONE) { Native.filmOpen() }.also { if (it == 0L) throw OutOfMemoryError("Film") }

    /** A packet of the file. Number of frames that are finished now (left out ones count too); -1 = it cannot do that. */
    fun decode(data: ByteBuffer, from: Int, size: Int): Int = synchronized(ONE) { Native.filmDecode(film, data, from, size) }
    /** Nothing more is coming: the frame that was still waiting. */
    fun finish(): Int = synchronized(ONE) { Native.filmFinish(film) }
    /** The next packet starts somewhere else, with a whole frame. */
    fun restart() = synchronized(ONE) { Native.filmRestart(film) }
    /** Leave out frames that no other needs. */
    fun hurry(on: Boolean) = synchronized(ONE) { Native.filmHurry(film, if (on) 1 else 0) }
    /** Frame `i` of the last call as red, green, blue, opacity; false = left out or broken. */
    fun picture(i: Int, to: ByteBuffer): Boolean = synchronized(ONE) { Native.filmPicture(film, i, to) != 0 }

    val width get() = info(0)
    val height get() = info(1)
    /** Width : height, how it should look */
    val shape: Double get() { val h = info(1) * info(3); return if (h > 0) info(0) * info(2).toDouble() / h else 0.0 }
    /** A frame is finished, but its turn only comes after the next packet. */
    val waiting get() = info(5) != 0
    private fun info(what: Int) = synchronized(ONE) { Native.filmInfo(film, what) }

    override fun close() = synchronized(ONE) { if (film != 0L) Native.filmClose(film); film = 0 }

    private companion object { val ONE = Any() }
}

/**
 * Says for every finished frame which slot of the video it belongs to. A packet of the file can contain no, one or two frames, and
 * for some frames the turn only comes after the next packet.
 */
internal class FilmOrder(private val v: VideoTrack) : AutoCloseable {
    val film = Film()
    private var next = 0; private var first = true

    // Some programs write the details of the video only into the header of the file
    init { val x = v.extra; if (x.size > 8) film.decode(ByteBuffer.allocateDirect(x.size).put(x), 0, x.size) }

    /** The next packet is a whole frame from anywhere. */
    fun restart() { film.restart(); first = true }

    /**
     * The packet at the slot `place`: for every finished frame `on(number for [Film.picture], slot)`. Before the slot `from` nobody sees it:
     * the frames that no other needs are missing there.
     */
    fun put(d: ByteBuffer, size: Int, place: Int, from: Int = 0, on: (i: Int, place: Int) -> Unit) {
        if (first) { next = place; first = false }
        next = max(next, if (film.waiting) place - 1 else place)        // there were empty slots before: the frame that is still waiting belongs to the last of them
        film.hurry(next + 1 < from)                                     // in the packet the waiting frame can still be finished before the frame in between
        val n = film.decode(d, 0, size)
        if (n < 0) throw UnknownFormat(AviFormat.codecName(v.codec))
        for (i in 0 until n) on(i, next++)
        next = max(next, if (film.waiting) place else place + 1)
    }
    fun end(on: (i: Int, place: Int) -> Unit) { for (i in 0 until film.finish()) on(i, next++) }

    override fun close() = film.close()
}

/** Decodes AC-3 to stereo with 16 bits. */
internal class Ac3Sound : AutoCloseable {
    private var sound = synchronized(Native) { Native.soundOpen() }.also { if (it == 0L) throw OutOfMemoryError("sound") }

    fun restart() = Native.soundRestart(sound)
    /** One frame -> [BYTES] from `at`; false = it was broken. */
    fun decode(data: ByteBuffer, from: Int, size: Int, to: ByteBuffer, at: Int): Boolean = Native.soundDecode(sound, data, from, size, to, at) != 0
    override fun close() { if (sound != 0L) Native.soundClose(sound); sound = 0 }

    companion object { const val SAMPLES = 1536; const val BYTES = SAMPLES * 4 }
}
