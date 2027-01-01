package de.bcc.fotos.avi

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import de.bcc.fotos.avi.Hand.Way
import java.io.EOFException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** How it runs in the player: the way Media3 calls the [AviExtractor]. */
class AviExtractorTest {
    private class Sample(val timeUs: Long, val flags: Int, val data: ByteArray) {
        val key get() = flags and C.BUFFER_FLAG_KEY_FRAME != 0; val last get() = flags and C.BUFFER_FLAG_LAST_SAMPLE != 0
        /** For our own formats the number of the slot is behind the data. */
        val place get() = data.i32(data.size - 4)
    }
    private class Track : TrackOutput {
        val samples = ArrayList<Sample>(); lateinit var format: Format; private val waiting = java.io.ByteArrayOutputStream()
        override fun format(format: Format) { this.format = format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int = error("not like this")
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { waiting.write(data.data, data.position, length); data.position += length }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val b = waiting.toByteArray(); check(offset == 0 && size == b.size); waiting.reset(); samples += Sample(timeUs, flags, b)
        }
    }
    private class Player(val b: ByteArray, private val length: Long = b.size.toLong()) : ExtractorOutput {
        val picture = Track(); val sound = Track(); var loud = false; lateinit var map: SeekMap; var jumps = 0; private var ended = false
        /** Who comes when: the tracks were at most this far apart (seconds). */
        var apart = 0.0
        val x = AviExtractor().also { it.init(this) }
        override fun track(id: Int, type: Int) = if (type == C.TRACK_TYPE_VIDEO) picture else sound.also { loud = true }
        override fun endTracks() { ended = true }
        override fun seekMap(seekMap: SeekMap) { map = seekMap }

        private fun input(at: Long): DefaultExtractorInput {
            var p = at.toInt(); val random = java.util.Random(at)
            return DefaultExtractorInput(DataReader { to, from, n -> if (p >= b.size) C.RESULT_END_OF_INPUT else min(min(n, b.size - p), 1 + random.nextInt(9000)).also { b.copyInto(to, from, p, p + it); p += it } }, at, length)
        }
        fun play(seekUs: Long? = null): Player {
            picture.samples.clear(); sound.samples.clear(); jumps = 0; apart = 0.0
            var i = input(if (seekUs == null) 0 else map.getSeekPoints(seekUs).first.position.also { x.seek(it, seekUs) }); val to = PositionHolder(); var n = 0
            while (true) {
                when (x.read(i, to)) { Extractor.RESULT_SEEK -> { jumps++; i = input(to.position) }; Extractor.RESULT_END_OF_INPUT -> break }
                if (loud && picture.samples.size > 1 && sound.samples.size > 1 && !picture.samples.last().last && !sound.samples.last().last) apart = max(apart, abs(picture.samples.last().timeUs - sound.samples.last().timeUs) / 1e6)
                check(++n < 200_000 + b.size) { "does not stop" }
            }
            check(ended)
            return this
        }
    }
    private fun oneEnd(t: Track, what: String) = assertEquals("$what: exactly the last piece is marked as the last", listOf(t.samples.size - 1), t.samples.indices.filter { t.samples[it].last })

    @Test fun `recognises AVI at the start of the file`() {
        fun sniff(b: ByteArray) = AviExtractor().sniff(DefaultExtractorInput(DataReader { to, from, n -> min(n, b.size).also { b.copyInto(to, from, 0, it) } }, 0, b.size.toLong()))
        assertTrue(sniff(Hand.camera(Way.NONE))); assertEquals(false, sniff("....ftypisom....".toByteArray()))
    }

    @Test fun `video from a camera - frames, sound and times`() {
        for (way in Way.entries) {
            val p = Player(Hand.camera(way)).play()
            assertEquals("video/x-bcc-jpeg", p.picture.format.sampleMimeType); assertEquals(VideoKind.JPEG, (p.picture.format.customData as VideoTrack).kind)
            assertEquals(listOf(0L, 100_000L, 200_000L, 300_000L), p.picture.samples.map { it.timeUs }); assertEquals(listOf(0, 1, 2, 3), p.picture.samples.map { it.place })
            assertEquals(Hand.JPEGS.map { it.toList() }, p.picture.samples.map { it.data.dropLast(4) }); assertTrue(p.picture.samples.all { it.key })
            assertEquals(MimeTypes.AUDIO_RAW, p.sound.format.sampleMimeType); assertEquals(listOf(8000, 1, C.ENCODING_PCM_16BIT), listOf(p.sound.format.sampleRate, p.sound.format.channelCount, p.sound.format.pcmEncoding))
            assertEquals("$way: aller Ton", 3200 * 2, p.sound.samples.sumOf { it.data.size }); assertEquals(0L, p.sound.samples[0].timeUs)
            assertEquals(400_000L, p.map.durationUs); oneEnd(p.picture, "$way Bild"); oneEnd(p.sound, "$way Ton")
        }
    }

    @Test fun `real files from start to end and after jumps`() {
        for (name in listOf("xvid", "halb")) {
            val b = Hand.file("$name.avi"); val v = Hand.open(b).video; val p = Player(b).play()
            val whole = p.picture.samples.map { it.place to it.data.toList() }; val times = p.picture.samples.associate { it.place to it.timeUs }
            assertEquals((0 until v.count).filter { v.len[it] > 0 }, whole.map { it.first }); assertTrue(p.jumps <= 3)
            oneEnd(p.picture, name); oneEnd(p.sound, name)
            val pcm = java.io.ByteArrayOutputStream().apply { p.sound.samples.forEach { write(it.data) } }.toByteArray()
            assertEquals(if (name == "xvid") "c0bc28d1dc9fbcd047990afa" else "57ea7796f375de630e230d76", SoundTest().sum(pcm))
            for (i in 1 until p.sound.samples.size) p.sound.samples.let { assertEquals("gap in the sound", it[i - 1].timeUs + it[i - 1].data.size / 2 * 1e6 / p.sound.format.sampleRate, it[i].timeUs.toDouble(), 2.0) }
            for (at in listOf(0L, 50_000, 500_000, 920_000, 1_300_000, 1_990_000, 60_000_000)) {
                p.play(at)
                val first = p.picture.samples.first(); val want = v.placeAt(at / 1e6)
                assertTrue("$name $at: starts with a whole frame", first.key && first.place <= want && AviFormat.startsKey(VideoKind.MPEG4, first.data) == true)
                assertEquals("$name $at: no later whole frame before it", first.place, p.picture.samples.last { it.place <= want && it.key }.place)
                assertEquals("$name $at: derselbe Rest", whole.filter { it.first >= first.place }, p.picture.samples.map { it.place to it.data.toList() })
                p.picture.samples.forEach { if (!it.last) assertEquals(times[it.place], it.timeUs) }
                assertTrue("$name $at: Ton da", p.sound.samples.first().timeUs <= at || at == 0L); oneEnd(p.picture, "$name $at"); oneEnd(p.sound, "$name $at")
                assertTrue("$name $at: the end is not before the jump", p.sound.samples.last().timeUs >= min(at, 1_900_000))
            }
        }
    }

    @Test fun `H264 - every frame with the time at which it can be seen`() {
        val b = Hand.file("h264.avi"); val p = Player(b).play(); val f = p.picture.format
        assertEquals(listOf(MimeTypes.VIDEO_H264, 96, 64), listOf(f.sampleMimeType, f.width, f.height)); assertTrue(f.codecs!!.startsWith("avc1.")); assertEquals(2, f.initializationData.size)
        // what ffprobe says for this file, in the order of the file
        val want = listOf(0, 4, 2, 1, 3, 8, 6, 5, 7, 12, 10, 9, 11, 13, 14, 18, 16, 15, 17, 22, 20, 19, 21, 26, 24, 23, 25, 27, 28, 32, 30, 29, 31, 36, 34, 33, 35, 39, 37, 38)
        assertEquals(want, p.picture.samples.map { (it.timeUs / 40_000.0).let(Math::round).toInt() })
        assertEquals(listOf(0, 14, 28), p.picture.samples.indices.filter { p.picture.samples[it].key }); oneEnd(p.picture, "h264")
        assertEquals(MimeTypes.AUDIO_MPEG, p.sound.format.sampleMimeType); assertEquals(22050, p.sound.format.sampleRate)
        for (i in 1 until p.sound.samples.size) assertEquals(576 / 22050.0 * 1e6, (p.sound.samples[i].timeUs - p.sound.samples[i - 1].timeUs).toDouble(), 2.0)
        for ((at, key) in listOf(0L to 0, 559_000L to 0, 560_000L to 14, 1_119_000L to 14, 1_550_000L to 28)) {
            // (the last piece of the file never lies before the jump, otherwise the player would see no end)
            p.play(at); assertEquals("jump $at", want.drop(key).map { it * 40_000L }.let { it.dropLast(1) + max(it.last(), at) }, p.picture.samples.map { it.timeUs })
        }
    }

    @Test fun `AC-3 goes to our own decoder, unknown sound does not disturb the picture`() {
        val p = Player(Hand.file("ac3.avi")).play()
        assertEquals(listOf(AviExtractor.MIME_AC3, 48000, 2), listOf(p.sound.format.sampleMimeType, p.sound.format.sampleRate, p.sound.format.channelCount)); assertEquals(13, p.sound.samples.size); oneEnd(p.sound, "ac3")
        val b = Hand.file("ac3.avi"); for (i in 0 until b.size - 20) if (String(b, i, 4, Charsets.ISO_8859_1) == "strf" && b.u16(i + 8) == 0x2000) Hand.w2(0x161).copyInto(b, i + 8)
        val q = Player(b).play(); assertEquals(AviExtractor.MIME_SILENT to "Windows Media", q.sound.format.sampleMimeType to q.sound.format.label); assertEquals(5, q.picture.samples.size); assertEquals(0, q.sound.samples.size)
    }

    @Test fun `a format that nobody can show has a name`() {
        val b = Hand.camera(Way.PICTURES, "DIV3").also { for (i in 0 until it.size - 1) if (it.u8(i) == 0xff && it.u8(i + 1) == 0xd8) it[i] = 0 }
        assertEquals("DivX 3", assertThrows(AviFormatException::class.java) { Player(b).play() }.format)
    }

    @Test fun `picture and sound far apart in the file - load in turns instead of all at once`() {
        // 40 seconds: first all frames, then all the sound (or the other way round)
        val pictures = List(400) { Hand.JPEGS[it % 4] + ByteArray(20_000) }; val sounds = List(400) { ByteArray(800) { 9 } }
        val v = List(400) { 0 to it }; val s = List(400) { 1 to it }
        for (order in listOf(v + s, s + v)) {
            val p = Player(Hand.build(Way.PICTURES, "MJPG", pictures, sounds, 10, order)).play()
            assertEquals((0 until 400).toList(), p.picture.samples.map { it.place }); assertEquals(400 * 1600, p.sound.samples.sumOf { it.data.size })
            assertTrue("at most a few seconds apart: ${p.apart}", p.apart < 7); assertTrue("do not start again with every piece: ${p.jumps}", p.jumps < 40)
        }
        val near = Player(Hand.build(Way.PICTURES, "MJPG", pictures, sounds, 10)).play()
        assertTrue("a normal file is read in one go (only to the end and back for opening): ${near.jumps}", near.jumps <= 3)
    }

    @Test fun `the sound stops before the picture, and a jump behind it`() {
        val p = Player(Hand.build(Way.PICTURES, "MJPG", List(60) { Hand.JPEGS[it % 4] }, List(10) { ByteArray(800) { 9 } }, 10)).play(); oneEnd(p.sound, "sound"); oneEnd(p.picture, "Bild")
        p.play(4_000_000); assertEquals(40, p.picture.samples.first().place); oneEnd(p.sound, "nach dem Sprung"); assertTrue(p.sound.samples.last().timeUs >= 4_000_000)
    }

    /** Only the start of the file is there (copying was cancelled): say "broken", not "network gone", and do not try again three times. */
    @Test fun `a file without frames is called damaged, whether its length is known or not`() {
        val b = Hand.file("kopf.avi")
        for (length in listOf(b.size.toLong(), C.LENGTH_UNSET.toLong())) for (n in listOf(b.size, 8916, 4000, 200, 40)) {
            val e = try { Player(b.copyOf(n), if (length > 0) n.toLong() else length).play(); null } catch (e: Exception) { e }
            assertTrue("$length, $n Bytes: $e", e is ParserException && e.contentIsMalformed)
        }
    }

    @Test fun `cut off and damaged files always end`() {
        val random = java.util.Random(11); var played = 0
        for (name in listOf("xvid.avi", "halb.avi", "h264.avi", "ac3.avi")) {
            val b = Hand.file(name)
            repeat(150) { k ->
                val d = b.copyOf(if (k % 3 == 0) 3000 + random.nextInt(b.size - 3000) else b.size)
                repeat(k % 25) { d[random.nextInt(if (k % 2 == 0) min(d.size, 2500) else d.size)] = random.nextInt().toByte() }
                try {
                    val p = Player(d).play()
                    p.play(p.map.durationUs / 2)
                    // what comes out must be bearable for the decoder too
                    val v = p.picture.format.customData as? VideoTrack
                    if (v?.kind == VideoKind.MPEG4) FilmOrder(v).use { o -> try { p.picture.samples.forEach { s -> o.put(java.nio.ByteBuffer.allocateDirect(s.data.size).put(s.data), s.data.size - 4, s.place) { _, _ -> } } } catch (e: UnknownFormat) { } }
                    played++
                } catch (e: ParserException) { /* says that it is broken */ }
            }
        }
        assertTrue("$played", played > 300)
    }
}
