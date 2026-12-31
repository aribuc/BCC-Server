// Kopie aus bcc-platform/android (net.bcc.app/Store.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import de.bcc.fotos.avi.AviStill
import de.bcc.fotos.ui.metered
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * The encrypted store in the app (all files and photos live there). Available once the BCC-Schlüssel is
 * unlocked on this phone.
 */
object BccStore {
    @Volatile private var fs: StoreFs? = null
    @Volatile private var owner: KeyManager? = null

    fun get(c: Context): StoreFs? {
        val km = GalleryKeys.ready() ?: return null
        fs?.let { if (owner === km) return it }
        synchronized(this) {
            if (fs == null || owner !== km) {
                val app = c.applicationContext
                fs = StoreFs(GalleryKeys.http ?: return null, { km.spaces }, km.me, SqlIndex(app), VaultPending(app), VaultNodeCache(app), AndroidThumbs())
                    .apply {
                        sharedAlbums = true   // geteilte Alben (v=2)
                        albumList = { km.albumsAt.let { at -> if (at == 0L) null else AlbumList(km.albumSpaces.keys, at) } }   // Zeit zuerst: nie eine alte Liste mit neuer Zeit
                        // Fotos geteilter Alben, die das Gerät verlassen: entschlüsselte Vorschaubilder/Kopien mit weg
                        onGone = { g -> try { de.bcc.fotos.ThumbCache.forget(app, g.map { StoreApi.lid(it.id) to it.mtime }) } catch (e: Exception) { } }
                    }
                owner = km
            }
            return fs
        }
    }

    /** Logout: forget everything of this person on the phone. */
    fun close(c: Context) {
        synchronized(this) { fs = null; owner = null }
        c.deleteDatabase(SqlIndex.NAME)
        VaultNodeCache(c).clear()
    }
}

/**
 * The decrypted file list for a fast start, in one private file: AES-256-GCM with a fresh random key per save; that key
 * is sealed with the phone's Keystore key (Vault), so the file is useless without this phone.
 */
class VaultNodeCache(c: Context) : NodeCache {
    private val file = java.io.File(c.applicationContext.noBackupFilesDir, "store-snapshot.bin")
    private val aad = "bcc-store-snapshot-v1".toByteArray()

    override fun load(): ByteArray? {
        if (!file.exists()) return null
        val all = file.readBytes()
        val i = java.io.DataInputStream(all.inputStream())
        val wrapped = ByteArray(i.readInt().also { require(it in 1..4096) }).also { i.readFully(it) }
        val dk = Vault.openLocal(wrapped)
        val off = 4 + wrapped.size
        val cph = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cph.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(dk, "AES"), javax.crypto.spec.GCMParameterSpec(128, all, off, 12))
        cph.updateAAD(aad)
        return cph.doFinal(all, off + 12, all.size - off - 12)
    }

    override fun save(data: ByteArray) {
        val dk = E2e.newKey()
        val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val cph = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cph.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(dk, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
        cph.updateAAD(aad)
        val sealed = cph.doFinal(data)
        val wrapped = Vault.sealLocal(dk)
        java.util.Arrays.fill(dk, 0)
        val tmp = java.io.File(file.path + ".tmp")
        java.io.DataOutputStream(tmp.outputStream().buffered()).use { o -> o.writeInt(wrapped.size); o.write(wrapped); o.write(iv); o.write(sealed) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    override fun clear() { file.delete(); java.io.File(file.path + ".tmp").delete() }
}

/** Local copy of the feed (rows stay encrypted as they come from the server). */
class SqlIndex(c: Context) : SQLiteOpenHelper(c, NAME, null, 1), IndexStore {
    companion object { const val NAME = "store.db" }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE rows (id TEXT PRIMARY KEY, j TEXT NOT NULL)")
        db.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v INTEGER NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    private fun meta(db: SQLiteDatabase, k: String) =
        db.rawQuery("SELECT v FROM meta WHERE k = ?", arrayOf(k)).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    override fun load(): Triple<Long, Long, List<JSONObject>> {
        val db = readableDatabase
        val rows = ArrayList<JSONObject>()
        db.rawQuery("SELECT j FROM rows", null).use { while (it.moveToNext()) rows += JSONObject(it.getString(0)) }
        return Triple(meta(db, "seq"), meta(db, "purged"), rows)
    }

    override fun rows(ids: Collection<String>): List<JSONObject> {
        val db = readableDatabase
        val out = ArrayList<JSONObject>()
        for (part in ids.chunked(500)) {
            db.rawQuery("SELECT j FROM rows WHERE id IN (${part.joinToString(",") { "?" }})", part.toTypedArray())
                .use { while (it.moveToNext()) out += JSONObject(it.getString(0)) }
        }
        return out
    }

    override fun position(): Pair<Long, Long> = readableDatabase.let { meta(it, "seq") to meta(it, "purged") }

    override fun loadInParts(part: Int, use: (List<JSONObject>) -> Unit): Pair<Long, Long> {
        val db = readableDatabase
        var buf = ArrayList<JSONObject>(part)
        db.rawQuery("SELECT j FROM rows", null).use {
            while (it.moveToNext()) {
                buf += JSONObject(it.getString(0))
                if (buf.size >= part) { use(buf); buf = ArrayList(part) }
            }
        }
        if (buf.isNotEmpty()) use(buf)
        return meta(db, "seq") to meta(db, "purged")
    }

    override fun save(rows: List<JSONObject>, seq: Long, purged: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in rows) db.insertWithOnConflict("rows", null, ContentValues().apply { put("id", r.getString("id")); put("j", r.toString()) },
                SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL("INSERT OR REPLACE INTO meta (k, v) VALUES ('seq', ?)", arrayOf(seq))
            db.execSQL("INSERT OR REPLACE INTO meta (k, v) VALUES ('purged', ?)", arrayOf(purged))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    override fun clear() {
        writableDatabase.execSQL("DELETE FROM rows")
        writableDatabase.execSQL("DELETE FROM meta")
    }
}

/** Unfinished uploads, sealed with the phone's Keystore key (they hold file keys). */
class VaultPending(private val c: Context) : PendingStore {
    private fun name(key: String) = "up_" + E2e.hex(E2e.sha256(key.toByteArray())).take(32)
    override fun get(key: String) = Vault.get(c, name(key))?.let { JSONObject(String(it, Charsets.UTF_8)) }
    override fun put(key: String, value: JSONObject?) = Vault.put(c, name(key), value?.toString()?.toByteArray(Charsets.UTF_8))
}

/** Preview pictures (JPEG, longest side 256 and 1024) - made on the phone, stored encrypted. */
open class AndroidThumbs : Thumbnailer {
    companion object {
        val SIZES = listOf(256, 1024)

        fun jpegs(b: Bitmap): Map<Int, ByteArray> = SIZES.associateWith { s ->
            val f = minOf(1f, s.toFloat() / maxOf(b.width, b.height))
            val sc = if (f < 1f) Bitmap.createScaledBitmap(b, maxOf(1, (b.width * f).toInt()), maxOf(1, (b.height * f).toInt()), true) else b
            // JPG kennt keine Durchsicht: durchsichtige Stellen (GIF-Sticker, PNG) sonst schwarz -> auf Weiß legen
            val flat = if (sc.hasAlpha()) {
                val px = IntArray(sc.width * sc.height).also { sc.getPixels(it, 0, sc.width, 0, 0, sc.width, sc.height) }
                for (i in px.indices) px[i] = flattenOnWhite(px[i])
                Bitmap.createBitmap(px, sc.width, sc.height, Bitmap.Config.ARGB_8888)
            } else sc
            ByteArrayOutputStream().also { flat.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
        }

        fun image(open: () -> InputStream): Bitmap? {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open().use { BitmapFactory.decodeStream(it, null, o) }
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            var sample = 1
            while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= 1024) sample *= 2
            val b = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return null
            val rot = try {
                open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
            } catch (e: Exception) { ExifInterface.ORIENTATION_NORMAL }
            val deg = when (rot) { ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f }
            return if (deg == 0f) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg) }, true)
        }

        fun isImage(name: String, mime: String?) = mime?.startsWith("image/") == true ||
            name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
        fun isVideo(name: String, mime: String?) = mime?.startsWith("video/") == true ||
            name.substringAfterLast('.', "").lowercase() in setOf("mp4", "mov", "3gp", "mkv", "webm", "m4v", "avi", "divx")
    }

    override fun make(open: () -> InputStream, name: String, mime: String?): Map<Int, ByteArray> =
        if (isImage(name, mime)) image(open)?.let { jpegs(it) } ?: emptyMap() else emptyMap()
}

/** Ein Pixel (ARGB) auf weißem Grund, voll deckend – für JPG-Vorschauen. */
fun flattenOnWhite(argb: Int): Int {
    val a = argb ushr 24
    fun ch(c: Int) = (c * a + 255 * (255 - a) + 127) / 255
    return (0xFF shl 24) or (ch(argb shr 16 and 0xFF) shl 16) or (ch(argb shr 8 and 0xFF) shl 8) or ch(argb and 0xFF)
}

/** Same, for a file on the phone: videos get a frame as preview. */
class UriThumbs(private val c: Context, private val uri: Uri) : AndroidThumbs() {
    override fun make(open: () -> InputStream, name: String, mime: String?): Map<Int, ByteArray> {
        if (!isVideo(name, mime)) return super.make(open, name, mime)
        return try {
            // AVI kann Android nicht
            (AviStill.picture(c.contentResolver, uri, 1024) ?: Still.picture(1024) { it.setDataSource(c, uri) })?.let { jpegs(it) }
        } catch (e: Exception) { null } ?: emptyMap()
    }
}

/**
 * Serves decrypted content inside the app under https://store.bcc/... so Coil, ExoPlayer and downloads
 * work as before: /n/<id> = file (with Range), /t/<id>/<256|1024|full> = preview picture.
 */
object StoreWeb {
    const val HOST = "store.bcc"

    fun fileUrl(id: String?) = "https://$HOST/n/${id ?: "-"}"
    fun thumbUrl(id: String?, size: Int) = "https://$HOST/t/${id ?: "-"}/" + when { size <= 256 -> "256"; size <= 1024 -> "1024"; else -> "full" }

    private fun res(req: Request, code: Int, body: ResponseBody, vararg h: Pair<String, String>): Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message(if (code < 300) "OK" else "Fehler")
            .apply { h.forEach { (k, v) -> header(k, v) } }.body(body).build()

    private fun missing(req: Request) = res(req, 404, "".toResponseBody(null))

    fun serve(c: Context, req: Request): Response {
        val fs = BccStore.get(c) ?: throw java.io.IOException("Der BCC-Schlüssel ist noch nicht bereit.")
        val seg = req.url.pathSegments
        val n = seg.getOrNull(1)?.let { fs.node(it) } ?: return missing(req)
        if (seg[0] == "t") {
            val size = seg.getOrNull(2) ?: "256"
            // full view of a picture: the original (decoded and scaled by Coil), very large ones as 1024 preview
            if (size == "full" && AndroidThumbs.isImage(n.name, n.mime) && n.size in 1..40L * 1024 * 1024) return file(req, fs, n)
            val b = Previews.get(fs, n, if (size == "256") 256 else 1024, mend = !metered(c)) ?: return missing(req)   // IOException = später noch einmal
            return res(req, 200, b.toResponseBody("image/jpeg".toMediaTypeOrNull()), "Cache-Control" to "max-age=31536000")
        }
        return file(req, fs, n)
    }

    private fun file(req: Request, fs: StoreFs, n: Node): Response {
        val total = n.size
        val type = n.mime ?: "application/octet-stream"
        val range = req.header("Range")?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) }
        if (range != null && total > 0) {
            val (a, b) = range.destructured
            val from = if (a.isEmpty()) maxOf(0, total - (b.toLongOrNull() ?: 0)) else a.toLong()
            val to = if (a.isEmpty() || b.isEmpty()) total - 1 else minOf(b.toLong(), total - 1)
            if (from >= total || from > to) return res(req, 416, "".toResponseBody(null), "Content-Range" to "bytes */$total")
            return res(req, 206, NodeBody(fs, n, from, to, type), "Accept-Ranges" to "bytes", "Content-Range" to "bytes $from-$to/$total", "Content-Length" to "${to - from + 1}")
        }
        // Der Player liest die Länge nur aus dieser Zeile; ohne sie weiß er nicht, wo ein Video zu Ende ist
        return res(req, 200, NodeBody(fs, n, 0, total - 1, type), "Accept-Ranges" to "bytes", "Content-Length" to "$total")
    }

    /** Streams the decrypted bytes chunk by chunk (a 2 GB video never sits in memory). */
    private class NodeBody(private val fs: StoreFs, private val n: Node, private val from: Long, private val to: Long,
                           private val type: String) : ResponseBody() {
        override fun contentType() = type.toMediaTypeOrNull()
        override fun contentLength() = maxOf(0, to - from + 1)
        private val src: BufferedSource by lazy {
            object : Source {
                var pos = from
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (pos > to) return -1
                    val end = minOf(to, pos + byteCount - 1, (pos / E2e.CHUNK + 1) * E2e.CHUNK - 1)
                    var got = 0L
                    fs.read(n, pos, end) { b, o, l -> sink.write(b, o, l); got += l }
                    if (got == 0L) return -1
                    pos += got
                    return got
                }
                override fun timeout() = Timeout.NONE
                override fun close() {}
            }.buffer()
        }
        override fun source() = src
    }
}

/** CSV/TSV read on the phone (the server can't read encrypted files): ; , or tab, quotes as in Excel. */
fun parseTable(text: String, maxRows: Int = 2000): List<List<String>> {
    val first = text.lineSequence().firstOrNull() ?: return emptyList()
    val sep = listOf('\t', ';', ',').maxByOrNull { ch -> first.count { it == ch } } ?: ','
    val rows = ArrayList<List<String>>()
    var row = ArrayList<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    while (i < text.length && rows.size < maxRows) {
        val ch = text[i]
        when {
            quoted && ch == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
            ch == '"' && (quoted || cell.isEmpty()) -> quoted = !quoted
            !quoted && ch == sep -> { row += cell.toString(); cell.clear() }
            !quoted && (ch == '\n' || ch == '\r') -> {
                if (ch == '\r' && text.getOrNull(i + 1) == '\n') i++
                row += cell.toString(); cell.clear(); rows += row; row = ArrayList()
            }
            else -> cell.append(ch)
        }
        i++
    }
    if (cell.isNotEmpty() || row.isNotEmpty()) { row += cell.toString(); if (rows.size < maxRows) rows += row }
    return rows
}
