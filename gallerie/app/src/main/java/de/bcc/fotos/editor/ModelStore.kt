package de.bcc.fotos.editor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * KI models for the editor (Stufe 4). They come only from the own server (`/updates/models.json` + `/updates/models/<file>`),
 * are checked against the SHA-256 in that list and kept in filesDir/models. A wrong checksum is never used or kept.
 * `base` is the server's site address (AppUpdate.site), without a trailing slash.
 */
class ModelStore(private val dir: File, private val http: OkHttpClient, private val base: String, val inpaint: InpaintApi? = null) {
    constructor(ctx: Context, http: OkHttpClient, base: String, inpaint: InpaintApi? = null) : this(File(ctx.filesDir, "models"), http, base, inpaint)

    private companion object { val lock = Mutex() }   // one download at a time, also across instances

    private fun list(): JSONObject =
        http.newCall(Request.Builder().url("$base/updates/models.json").header("Cache-Control", "no-cache").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("The AI models are not on the server yet.")
            JSONObject(r.body.string())
        }

    /** Can this phone load the model from the server? */
    suspend fun offers(name: String): Boolean = withContext(Dispatchers.IO) { runCatching { list().has(name) }.getOrDefault(false) }

    /** The model if it is on this phone already, without asking the server for a newer one. */
    suspend fun kept(name: String): File? = lock.withLock { withContext(Dispatchers.IO) { offline(name) } }

    suspend fun get(name: String, onProgress: (Float) -> Unit): File = lock.withLock {
        withContext(Dispatchers.IO) {
            val list = try { list() } catch (e: IOException) {
                if (e.message == "The AI models are not on the server yet.") throw e
                // no network: the file already loaded, if its checksum still fits the name ("name-<sha8>.onnx")
                return@withContext offline(name) ?: throw IOException("The AI model needs a connection to the server once.")
            }
            val e = list.optJSONObject(name)
            val file = e?.optString("file") ?: ""
            val sha = e?.optString("sha256")?.lowercase() ?: ""
            val size = e?.optLong("size") ?: 0
            if (e == null || !Regex("^[a-z0-9-]+\\.onnx$").matches(file) || sha.length != 64 || size <= 0) throw IOException("The AI model is missing on the server.")
            dir.mkdirs()
            val target = File(dir, file)
            // older versions of this model go
            dir.listFiles()?.filter { it.name.startsWith("$name-") && it.name != file }?.forEach { it.delete() }
            if (target.length() == size && hash(target) == sha) { onProgress(1f); return@withContext target }
            target.delete()
            val part = File(dir, "$file.part")
            val md = MessageDigest.getInstance("SHA-256")
            try {
                http.newCall(Request.Builder().url("$base/updates/models/$file").build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("The AI model could not be loaded.")
                    var n = 0L
                    r.body.byteStream().use { input ->
                        part.outputStream().use { out ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val k = input.read(buf)
                                if (k < 0) break
                                n += k
                                if (n > size) throw IOException("The model is damaged")
                                out.write(buf, 0, k); md.update(buf, 0, k)
                                onProgress(n.toFloat() / size)
                            }
                        }
                    }
                    if (n != size) throw IOException("The model is not complete – please try again")
                }
                if (hex(md.digest()) != sha) throw IOException("The model is damaged")
                if (!part.renameTo(target)) throw IOException("The AI model could not be saved.")
                target
            } finally {
                part.delete()
            }
        }
    }

    private fun offline(name: String): File? = dir.listFiles()
        ?.filter { Regex("^${Regex.escape(name)}-([0-9a-f]{8})\\.onnx$").matches(it.name) }
        ?.maxByOrNull { it.lastModified() }
        ?.takeIf { hash(it).startsWith(it.name.removePrefix("$name-").take(8)) }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun hash(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) { val k = input.read(buf); if (k < 0) break; md.update(buf, 0, k) }
        }
        return hex(md.digest())
    }
}
