package de.bcc.fotos

import de.bcc.fotos.data.MotionPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Same cases as the website's motion.test.ts. */
class MotionPhotoTest {
    private fun enc(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun jpeg(xmp: String) = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe1.toByte()) +
        enc("http://ns.adobe.com/xap/1.0/\u0000$xmp") + ByteArray(200) + byteArrayOf(0xff.toByte(), 0xd9.toByte())
    private val mp4 = byteArrayOf(0, 0, 0, 0x18) + enc("ftypmp42") + ByteArray(12) + enc("moov") + ByteArray(50)

    @Test fun googleContainer() {
        val head = jpeg("""<Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${mp4.size}"/>""")
        val f = head + mp4
        assertEquals(head.size until f.size, MotionPhoto.find(f))
    }

    @Test fun microVideoOffset() {
        val head = jpeg("""GCamera:MicroVideo="1" GCamera:MicroVideoOffset="${mp4.size}"""")
        val f = head + mp4
        assertEquals(head.size until f.size, MotionPhoto.find(f))
    }

    @Test fun samsungMarker() {
        val head = jpeg("<x:xmpmeta>nothing</x:xmpmeta>")
        val f = head + enc("MotionPhoto_Data") + mp4
        assertEquals(head.size + 16 until f.size, MotionPhoto.find(f))
    }

    @Test fun wrongOffsetFoundNearby() {
        val head = jpeg("""GCamera:MicroVideoOffset="${mp4.size + 3}"""")
        val f = head + mp4
        assertEquals(head.size until f.size, MotionPhoto.find(f))
    }

    @Test fun normalPhotosGiveNothing() {
        assertNull(MotionPhoto.find(jpeg("<x:xmpmeta/>")))
        assertNull(MotionPhoto.find(enc("PNG....") + mp4))
        assertNull(MotionPhoto.find(jpeg("""GCamera:MicroVideoOffset="99999999"""")))
        assertNull(MotionPhoto.find(jpeg("""Item:Semantic="MotionPhoto" Item:Length="40"""") + ByteArray(40)))
    }
}
