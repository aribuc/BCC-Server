package de.bcc.fotos.editor

// Same as bcc-platform/web/apps/nas/src/photos/editor/exif.ts: read the orientation, carry the original's EXIF into the
// edited JPEG (all in memory).

private class Seg(val start: Int, val end: Int, val marker: Int)

private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 255

/** Header segments up to the image data (SOS). */
private fun segments(b: ByteArray): List<Seg> {
    val out = ArrayList<Seg>()
    if (b.size < 4 || u8(b, 0) != 0xff || u8(b, 1) != 0xd8) return out
    var i = 2
    while (i + 4 <= b.size && u8(b, i) == 0xff) {
        val marker = u8(b, i + 1)
        if (marker == 0xda || marker == 0xd9) break
        val end = i + 2 + ((u8(b, i + 2) shl 8) or u8(b, i + 3))
        if (end > b.size) break
        out += Seg(i, end, marker)
        i = end
    }
    return out
}

private fun isExif(b: ByteArray, s: Seg) = s.marker == 0xe1 && s.start + 8 <= b.size &&
    u8(b, s.start + 4) == 0x45 && u8(b, s.start + 5) == 0x78 && u8(b, s.start + 6) == 0x69 && u8(b, s.start + 7) == 0x66

/** Read/write on the TIFF block that starts at `base` in `t` (offsets relative to it, ending at `limit`). */
private class Tiff(val t: ByteArray, val base: Int, val limit: Int) {
    val le = u8(t, base) == 0x49
    private fun ok(o: Int, n: Int) = o >= 0 && base + o + n <= limit
    private fun b(o: Int) = u8(t, base + o)
    fun u16(o: Int): Int = if (!ok(o, 2)) -1 else if (le) b(o) or (b(o + 1) shl 8) else (b(o) shl 8) or b(o + 1)
    fun u32(o: Int): Long = if (!ok(o, 4)) -1 else if (le)
        (b(o).toLong() or (b(o + 1).toLong() shl 8) or (b(o + 2).toLong() shl 16) or (b(o + 3).toLong() shl 24))
    else ((b(o).toLong() shl 24) or (b(o + 1).toLong() shl 16) or (b(o + 2).toLong() shl 8) or b(o + 3).toLong())
    fun w16(o: Int, v: Int) {
        if (!ok(o, 2)) return
        val x = byteArrayOf((v shr 8).toByte(), v.toByte())
        if (le) { t[base + o] = x[1]; t[base + o + 1] = x[0] } else { t[base + o] = x[0]; t[base + o + 1] = x[1] }
    }
    fun w32(o: Int, v: Long) {
        if (!ok(o, 4)) return
        val x = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        for (k in 0 until 4) t[base + o + k] = if (le) x[3 - k] else x[k]
    }
    /** entry offset of `tag` in the IFD at `ifd`, or -1 */
    fun find(ifd: Int, tag: Int): Int {
        if (ifd < 0) return -1
        val n = u16(ifd)
        var k = 0
        while (n > 0 && k < n && k < 500) { val e = ifd + 2 + k * 12; if (u16(e) == tag) return e; k++ }
        return -1
    }
    val ifd0: Int get() = u32(4).let { if (it < 0 || it > Int.MAX_VALUE) -1 else it.toInt() }
}

/** EXIF orientation 1..8 (1 when missing or unreadable). */
fun exifOrientation(b: ByteArray): Int {
    for (s in segments(b)) {
        if (!isExif(b, s)) continue
        val io = Tiff(b, s.start + 10, s.end)
        val e = io.find(io.ifd0, 0x0112)
        val o = if (e >= 0) io.u16(e + 8) else 1
        return if (o in 1..8) o else 1
    }
    return 1
}

/**
 * New JPEG = `outJpeg` with the EXIF block of `srcJpeg`: orientation 1, pixel size w x h, the old thumbnail (IFD1) cut
 * off, the encoder's JFIF segment dropped. Without EXIF in the source, `outJpeg` is returned as is.
 */
fun copyExif(srcJpeg: ByteArray, outJpeg: ByteArray, w: Int, h: Int): ByteArray {
    val seg = segments(srcJpeg).firstOrNull { isExif(srcJpeg, it) }
    if (seg == null || outJpeg.size < 4 || u8(outJpeg, 0) != 0xff || u8(outJpeg, 1) != 0xd8) return outJpeg
    val app1 = srcJpeg.copyOfRange(seg.start, seg.end)
    val io = Tiff(app1, 10, app1.size)
    val ifd0 = io.ifd0
    if (ifd0 >= 0) {
        val o = io.find(ifd0, 0x0112)
        if (o >= 0) io.w16(o + 8, 1)
        val n = io.u16(ifd0)
        if (n > 0) io.w32(ifd0 + 2 + n * 12, 0)
        val sub = io.find(ifd0, 0x8769)
        val exif = if (sub >= 0) io.u32(sub + 8).let { if (it < 0 || it > Int.MAX_VALUE) -1 else it.toInt() } else -1
        for ((tag, v) in listOf(0xa002 to w, 0xa003 to h)) {
            val e = io.find(exif, tag)
            if (e < 0) continue
            if (io.u16(e + 2) == 3) io.w16(e + 8, minOf(v, 0xffff)) else io.w32(e + 8, v.toLong())
        }
    }
    val drop = segments(outJpeg).filter { it.marker == 0xe0 || isExif(outJpeg, it) }
    val out = java.io.ByteArrayOutputStream(outJpeg.size + app1.size)
    out.write(0xff); out.write(0xd8); out.write(app1)
    var i = 2
    for (s in drop) { out.write(outJpeg, i, s.start - i); i = s.end }
    out.write(outJpeg, i, outJpeg.size - i)
    return out.toByteArray()
}
