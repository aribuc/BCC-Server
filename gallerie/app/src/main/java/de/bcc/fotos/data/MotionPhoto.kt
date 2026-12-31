package de.bcc.fotos.data

/**
 * Bewegungsfotos (Google "Motion Photo", älter "MicroVideo", Samsung): ein kurzes MP4 am Ende der JPEG-Datei.
 * Das XMP am Anfang sagt, wie lang das Video am Ende ist; Samsung markiert es mit "MotionPhoto_Data".
 * Gleiche Logik wie auf der Website (motion.ts).
 */
object MotionPhoto {
    private const val HEAD = 256 * 1024
    private const val NEAR = 4096
    private val MARK = "MotionPhoto_Data".toByteArray(Charsets.ISO_8859_1)
    private val OFFSET = Regex("""MicroVideoOffset(?:="|>)(\d+)""")
    private val ITEM = Regex("""<Container:Item\b([^>]*?)/?>""")
    private val LENGTH = Regex("""Item:Length="(\d+)"""")

    /** Bereich des MP4 in [b], sonst null. */
    fun find(b: ByteArray): IntRange? {
        if (b.size < 32 || b[0] != 0xff.toByte() || b[1] != 0xd8.toByte()) return null
        val xmp = String(b, 0, minOf(b.size, HEAD), Charsets.ISO_8859_1)
        val len = lengthFromXmp(xmp)
        if (len != null && len > 0 && len < b.size) {
            val guess = (b.size - len).toInt()
            if (isMp4(b, guess)) return guess until b.size
            for (d in 1..NEAR) {
                if (isMp4(b, guess - d)) return guess - d until b.size
                if (isMp4(b, guess + d)) return guess + d until b.size
            }
        }
        val at = lastIndexOf(b, MARK)
        if (at >= 0 && isMp4(b, at + MARK.size)) return at + MARK.size until b.size
        return null
    }

    private fun lengthFromXmp(xmp: String): Long? {
        OFFSET.find(xmp)?.let { return it.groupValues[1].toLongOrNull() }
        for (m in ITEM.findAll(xmp)) {
            val attrs = m.groupValues[1]
            if (!attrs.contains("""Item:Semantic="MotionPhoto"""")) continue
            LENGTH.find(attrs)?.let { return it.groupValues[1].toLongOrNull() }
        }
        val i = xmp.indexOf("""Item:Semantic="MotionPhoto"""")
        if (i >= 0) {
            val near = xmp.substring(maxOf(0, i - 300), minOf(xmp.length, i + 300))
            LENGTH.find(near)?.let { return it.groupValues[1].toLongOrNull() }
        }
        return null
    }

    private fun isMp4(b: ByteArray, i: Int): Boolean {
        if (i < 2 || i + 12 > b.size) return false
        if (b[i + 4] != 'f'.code.toByte() || b[i + 5] != 't'.code.toByte() || b[i + 6] != 'y'.code.toByte() || b[i + 7] != 'p'.code.toByte()) return false
        val size = ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)
        return size in 8..4096
    }

    private fun lastIndexOf(b: ByteArray, m: ByteArray): Int {
        var i = b.size - m.size
        outer@ while (i >= 2) {
            if (b[i] == m[0]) {
                for (j in 1 until m.size) if (b[i + j] != m[j]) { i--; continue@outer }
                return i
            }
            i--
        }
        return -1
    }
}
