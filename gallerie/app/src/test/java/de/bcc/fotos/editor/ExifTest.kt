package de.bcc.fotos.editor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Same cases as bcc-platform/web/apps/nas/src/photos/editor/exif.test.ts. */
class ExifTest {
    /** TIFF block: IFD0 (Orientation, ExifIFD pointer) -> ExifIFD (PixelX/YDimension, DateTimeOriginal), IFD1 present. */
    private fun tiff(le: Boolean, orientation: Int): List<Int> {
        val out = ArrayList<Int>()
        fun u16(v: Int) { if (le) { out += v and 255; out += v shr 8 } else { out += v shr 8; out += v and 255 } }
        fun u32(v: Int) {
            val b = listOf((v ushr 24) and 255, (v shr 16) and 255, (v shr 8) and 255, v and 255)
            out += if (le) b.reversed() else b
        }
        fun entry(tag: Int, type: Int, count: Int, v: Int) { u16(tag); u16(type); u32(count); if (type == 3) { u16(v); u16(0) } else u32(v) }
        out += if (le) listOf(0x49, 0x49, 42, 0) else listOf(0x4d, 0x4d, 0, 42); u32(8)
        u16(2); entry(0x0112, 3, 1, orientation); entry(0x8769, 4, 1, 38); u32(100)
        u16(3); entry(0xa002, 4, 1, 4000); entry(0xa003, 4, 1, 3000); entry(0x9003, 2, 20, 80); u32(0)
        for (ch in "2024:05:06 07:08:09\u0000") out += ch.code
        while (out.size < 120) out += 0
        return out
    }
    private fun bytes(l: List<Int>) = ByteArray(l.size) { l[it].toByte() }
    private fun jpegWithExif(le: Boolean, orientation: Int): ByteArray {
        val body = listOf(0x45, 0x78, 0x69, 0x66, 0, 0) + tiff(le, orientation)
        val len = body.size + 2
        return bytes(listOf(0xff, 0xd8, 0xff, 0xe1, len shr 8, len and 255) + body + listOf(0xff, 0xdb, 0, 3, 7, 0xff, 0xd9))
    }
    private fun canvasJpeg() = bytes(listOf(0xff, 0xd8, 0xff, 0xe0, 0, 7, 0x4a, 0x46, 0x49, 0x46, 0, 0xff, 0xdb, 0, 3, 9, 0xff, 0xd9))

    @Test fun orientationIsRead() {
        assertEquals(6, exifOrientation(jpegWithExif(true, 6)))
        assertEquals(8, exifOrientation(jpegWithExif(false, 8)))
        assertEquals(1, exifOrientation(canvasJpeg()))
        assertEquals(1, exifOrientation(byteArrayOf(1, 2, 3)))
    }

    @Test fun copyExifCarriesOver() {
        for (le in listOf(true, false)) {
            val out = copyExif(jpegWithExif(le, 6), canvasJpeg(), 1200, 900)
            assertEquals(listOf(0xff, 0xd8, 0xff, 0xe1), out.take(4).map { it.toInt() and 255 })
            assertEquals(listOf(0xff, 0xd9), out.takeLast(2).map { it.toInt() and 255 })
            assertEquals(1, exifOrientation(out))
            val s = String(out, Charsets.ISO_8859_1)
            assertTrue(s.contains("2024:05:06 07:08:09"))
            assertFalse(s.contains("JFIF"))
            fun u32(o: Int): Int {
                val b = IntArray(4) { out[12 + o + it].toInt() and 255 }
                return if (le) b[0] or (b[1] shl 8) or (b[2] shl 16) or (b[3] shl 24) else (b[0] shl 24) or (b[1] shl 16) or (b[2] shl 8) or b[3]
            }
            assertEquals(listOf(1200, 900), listOf(u32(40 + 8), u32(52 + 8)))
            assertEquals(0, u32(8 + 2 + 24))
        }
    }

    @Test fun noExifLeavesOutput() {
        assertArrayEquals(canvasJpeg(), copyExif(canvasJpeg(), canvasJpeg(), 10, 10))
    }
}
