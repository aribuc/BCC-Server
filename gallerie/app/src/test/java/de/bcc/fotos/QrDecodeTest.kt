package de.bcc.fotos

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrDecodeTest {
    /** Camera-like grey frame (1 byte per pixel, rows padded to rowStride) with a QR code in the middle. */
    private fun frame(text: String, w: Int, h: Int, rowStride: Int, qr: Int = 240): ByteArray {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, qr, qr)
        val out = ByteArray(rowStride * h) { 0xC8.toByte() }      // light grey background
        val x0 = (w - qr) / 2; val y0 = (h - qr) / 2
        for (y in 0 until qr) for (x in 0 until qr) if (m[x, y]) out[(y0 + y) * rowStride + x0 + x] = 0x10
        return out
    }

    @Test fun readsAPairingCode() {
        val text = "bccpair:ABCD-EFGH-1234"
        assertEquals(text, decodeQr(frame(text, 640, 480, 640), 640, 480, 640))
    }

    @Test fun ignoresRowPaddingOfTheCamera() {
        val text = "[Interface]\nPrivateKey = test\nAddress = 10.0.0.2/32"
        assertEquals(text, decodeQr(frame(text, 640, 480, 704), 640, 480, 704))
    }

    @Test fun emptyFrameGivesNull() {
        assertNull(decodeQr(ByteArray(640 * 480) { 0x80.toByte() }, 640, 480, 640))
    }
}
