package net.bcc.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class Item(val name: String, val dir: Boolean, val size: Long, val mtime: Long, val mime: String?, val path: String?, val by: String?)
data class Usage(val used: Long, val quota: Long, val familyUsed: Long, val familyQuota: Long, val diskTotal: Long, val parts: Int)
data class TrashItem(val id: String, val name: String, val from: String, val deletedAt: Long, val dir: Boolean, val size: Long, val purgeAt: Long)

class ApiException(val code: Int, message: String) : IOException(message)

/** e.g. "BCC-App/1.0.123 (Android 15; Pixel 8)" – shown in the administration under "Devices". */
fun userAgent(c: Context): String {
    val v = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (e: Exception) { "?" }
    return "BCC-App/$v (Android ${android.os.Build.VERSION.RELEASE}; ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})"
}

/** The NAS API for the native app. Only data goes over the network – all screens and icons are in the app. */
class NasApi(private val c: Context) {

    companion object {
        val BASE: String get() = "https://${MainActivity.HOST}:8443"
        /** Fires when the server says the login is gone. */
        val loggedOut = MutableStateFlow(0)
    }

    private val prefs = SyncPrefs(c)

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .sslSocketFactory(ServerTrust.context(c).socketFactory, ServerTrust.manager(c))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                if (chain.request().url.host == StoreWeb.HOST) return@addInterceptor StoreWeb.serve(c, chain.request())   // decrypted on the phone
                val b = chain.request().newBuilder().header("X-BCC-Request", "1").header("User-Agent", userAgent(c))
                prefs.token?.let { b.header("Authorization", "Bearer $it") }
                chain.proceed(b.build())
            }
            .build()
    }

    private fun url(path: String, vararg q: Pair<String, Any?>): HttpUrl {
        val b = (BASE + path).toHttpUrl().newBuilder()
        q.forEach { (k, v) -> if (v != null) b.addQueryParameter(k, v.toString()) }
        return b.build()
    }

    /** The encrypted store (null while the BCC key is not unlocked on this phone). Files only live there. */
    fun store(): StoreFs? = BccStore.get(c)
    private fun fs(): StoreFs = store() ?: throw ApiException(423, if (BccKeys.state.value == BccKeys.State.ERROR) NO_CONNECTION else "The BCC key is locked on this phone. Please unlock it under Account → BCC key.")

    fun fileUrl(path: String) = StoreWeb.fileUrl(store()?.find(path)?.id)
    fun thumbUrl(path: String, size: Int) = StoreWeb.thumbUrl(store()?.find(path)?.id, size)

    suspend fun table(path: String): List<List<String>> {
        val fs = fs()
        val n = fs.find(path) ?: return emptyList()
        return withContext(Dispatchers.IO) {
            val out = ByteArrayOutputStream()
            if (n.size > 0) fs.read(n, 0, minOf(n.size, 5L * 1024 * 1024) - 1) { b, o, l -> out.write(b, o, l) }
            parseTable(out.toString("UTF-8").removePrefix("\uFEFF"))
        }
    }
    fun backupFileUrl(path: String) = fileUrl("${StoreFs.BACKUP}/$path")

    private fun check(r: Response): String {
        val text = r.body?.string() ?: ""
        if (!r.isSuccessful) {
            // only forget the login if THIS request used the current token (an older request may still be on the way)
            val sent = r.request.header("Authorization")?.removePrefix("Bearer ")
            if (r.code == 401 && sent != null && sent == prefs.token) { prefs.token = null; loggedOut.update { it + 1 } }
            val detail = try { JSONObject(text).optString("detail") } catch (e: Exception) { "" }
            throw ApiException(r.code, detail.ifBlank { "Error ${r.code}" })
        }
        return text
    }

    private suspend fun get(path: String, vararg q: Pair<String, Any?>): String = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url(path, *q)).build()).execute().use { check(it) }
    }

    private suspend fun post(path: String, body: JSONObject = JSONObject()): String = withContext(Dispatchers.IO) {
        val rb = body.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url(path)).post(rb).build()).execute().use { check(it) }
    }

    // generic JSON calls for the key and store APIs
    suspend fun getJson(path: String, vararg q: Pair<String, Any?>) = JSONObject(get(path, *q))
    suspend fun postJson(path: String, body: JSONObject = JSONObject()) = JSONObject(post(path, body))
    suspend fun putJson(path: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val rb = body.toString().toRequestBody("application/json".toMediaType())
        JSONObject(client.newCall(Request.Builder().url(url(path)).put(rb).build()).execute().use { check(it) })
    }
    suspend fun deleteJson(path: String): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(client.newCall(Request.Builder().url(url(path)).delete().build()).execute().use { check(it) })
    }
    fun putBytes(path: String, data: ByteArray, len: Int = data.size) {
        val rb = data.toRequestBody("application/octet-stream".toMediaType(), 0, len)
        client.newCall(Request.Builder().url(url(path)).put(rb).build()).execute().use { check(it) }
    }
    fun getBytes(path: String): ByteArray =
        client.newCall(Request.Builder().url(url(path)).build()).execute().use { r -> if (!r.isSuccessful) check(r); r.body!!.bytes() }

    // ------------------------------------------------------------------ account
    /**
     * Login without sending the PIN (SRP). Accounts that have no SRP data yet log in the old way once; right after that
     * the app stores the SRP verifier for the PIN just typed, so from the next login on the PIN never leaves the phone.
     */
    suspend fun login(name: String, pin: String): String {
        val start = try { JSONObject(post("/api/auth/srp/start", JSONObject().put("name", name).put("app", "nas"))) }
            catch (e: ApiException) { if (e.code == 404) JSONObject().put("mode", "legacy") else throw e }   // server without SRP yet
        val o: JSONObject
        if (start.optString("mode") == "srp") {
            val p = withContext(Dispatchers.Default) {
                Srp.proof(name, pin, E2e.unb64(start.getString("salt")), start.getInt("iter"), Srp.unb64(start.getString("B")))
            }
            o = JSONObject(post("/api/auth/srp/finish", JSONObject().put("sid", start.getString("sid")).put("A", Srp.b64(p.A))
                .put("M1", E2e.b64(p.m1)).put("device", Vault.deviceId(c))))
            // the server proves it knows the verifier too (protects against a fake server in between)
            if (!java.security.MessageDigest.isEqual(E2e.unb64(o.getString("M2")), p.expectedM2())) throw ApiException(0, "The answer of the server is not valid.")
        } else {
            o = JSONObject(post("/api/nas/login", JSONObject().put("name", name).put("password", pin)))
        }
        val user = o.getString("user")
        // the login of somebody else had only expired (nobody tapped "Sign out"): with the list of files and the memory of saved photos
        // of that person this one would not see their own older files, and their photos would count as saved
        if (otherPerson(prefs.user, user)) forgetPerson(c)
        prefs.token = o.getString("token")
        prefs.signedIn(user)
        if (start.optString("mode") == "legacy") {
            try {
                val (salt, iter, v) = withContext(Dispatchers.Default) { Srp.registration(o.getString("user"), pin) }
                post("/api/auth/srp/register", JSONObject().put("salt", salt).put("iter", iter).put("v", v))
            } catch (e: Exception) { }   // next login tries again
        }
        return o.getString("user")
    }

    suspend fun logout() {
        try { post("/api/nas/logout") } catch (_: Exception) {}
        prefs.token = null
    }

    /** VPN profile the admin left for this person in the Verwaltung (only handed out once, only in the home network). */
    suspend fun vpnClaim(): String? = JSONObject(post("/api/nas/vpn/claim")).let { if (it.isNull("config")) null else it.optString("config") }

    suspend fun usage(): Usage = JSONObject(get("/api/nas/usage")).let {
        Usage(it.optLong("used"), it.optLong("quota"), it.optLong("family_used"), it.optLong("family_quota"), it.optLong("disk_total"), it.optInt("parts"))
    }

    // ------------------------------------------------------------------ files
    /** Screens: fresh list at once; the (possibly long) tidy-up runs in the background. */
    private suspend fun synced(): StoreFs = fs().also { fs ->
        withContext(Dispatchers.IO) { fs.sync(tidy = false) }
        tidyScope.launch { try { fs.sync() } catch (e: Exception) { } }
    }

    suspend fun list(path: String): List<Item> = synced().let { fs -> withContext(Dispatchers.IO) { fs.list(path) } }
    suspend fun search(q: String): List<Item> = synced().let { fs -> withContext(Dispatchers.IO) { fs.search(q) } }
    suspend fun backups(path: String): List<Item> = synced().let { fs -> withContext(Dispatchers.IO) { fs.list(if (path.isEmpty()) StoreFs.BACKUP else "${StoreFs.BACKUP}/$path") } }
    suspend fun mkdir(path: String, name: String) = synced().let { withContext(Dispatchers.IO) { it.mkdir(path, name) } }
    suspend fun rename(path: String, name: String) = synced().let { withContext(Dispatchers.IO) { it.rename(path, name) } }
    suspend fun move(paths: List<String>, dest: String) = synced().let { withContext(Dispatchers.IO) { it.move(paths, dest) } }
    suspend fun delete(paths: List<String>) = synced().let { withContext(Dispatchers.IO) { it.delete(paths) } }

    suspend fun trash(): Pair<List<TrashItem>, Int> = synced().let { withContext(Dispatchers.IO) { it.trash() } to StoreFs.TRASH_DAYS }
    suspend fun restore(id: String) = fs().let { withContext(Dispatchers.IO) { it.restore(id) } }
    suspend fun purge(id: String) = fs().let { withContext(Dispatchers.IO) { it.purge(id) } }
    suspend fun emptyTrash() = fs().let { withContext(Dispatchers.IO) { it.emptyTrash() } }

    /** Upload one file from the phone (content:// URI) with progress. */
    fun upload(dir: String, uri: Uri, name: String, size: Long, progress: (Long) -> Unit) {
        val fs = fs()
        runBlocking {
            fs.sync()
            fs.upload(dir, name, System.currentTimeMillis() / 1000, c.contentResolver.getType(uri), "up:$dir:$uri:$size",
                { c.contentResolver.openInputStream(uri) ?: throw IOException("The file cannot be read.") },
                thumbs = UriThumbs(c, uri), progress = progress)
        }
    }

    /** Download into the phone's "Downloads" folder. */
    suspend fun download(url: String, name: String, mime: String?) = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) check(r)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime ?: "application/octet-stream")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val target = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Saving is not possible")
            try {
                c.contentResolver.openOutputStream(target)!!.use { out -> r.body!!.byteStream().copyTo(out) }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                c.contentResolver.update(target, values, null, null)
            } catch (e: Exception) {          // connection lost, phone full: no invisible half file stays behind
                runCatching { c.contentResolver.delete(target, null, null) }
                throw e
            }
        }
    }

    /** Load into the app's cache (to open it with another app, e.g. a PDF or video player). */
    suspend fun toCache(url: String, name: String): File = withContext(Dispatchers.IO) {
        val dir = File(c.cacheDir, "open").apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3600_000 }?.forEach { it.delete() }
        val f = File(dir, safeFileName(name))
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) check(r)
            f.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
        }
        f
    }
}

/** Everything the app knows about the person who was signed in: keys, list of files, previews, opened files, saved photos. */
suspend fun forgetPerson(c: Context) {
    SyncJob.cancelAll(c)
    Syncer.stop.set(true)
    withTimeoutOrNull(5_000) { while (Syncer.running.get()) delay(100) }       // a running backup would write its last photo into the emptied list
    withContext(Dispatchers.IO) { PhotoDb(c).use { it.clear() } }
    BccKeys.logout(c)
    withContext(Dispatchers.IO) { BccStore.close(c) }
}

/** A name from the store as a file name of the phone: no way out of the folder, not longer than 255 bytes. */
fun safeFileName(name: String): String {
    val n = name.replace(Regex("[/\\\\\\x00-\\x1f]"), "_").trim('.', ' ').ifBlank { "File" }
    val dot = n.lastIndexOf('.').takeIf { it > 0 && n.length - it <= 12 } ?: n.length
    var stem = n.substring(0, dot)
    while ((stem + n.substring(dot)).toByteArray().size > 200) stem = stem.dropLast(1)
    return stem + n.substring(dot)
}

private val tidyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Uploads started in the app (run one after another, also when the screen changes). */
object Uploads {
    data class Job(val id: Long, val name: String, val dir: String, val size: Long, val done: Long = 0, val state: String = "waiting", val error: String? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs.asStateFlow()
    /** Increases after every finished upload -> file lists reload. */
    val version = MutableStateFlow(0)
    private var next = 0L

    fun add(api: NasApi, c: Context, dir: String, uris: List<Uri>) {
        val list = uris.map { uri ->
            var name = "datei"
            var size = 0L
            c.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { name = it.getString(0) ?: name; size = it.getLong(1) }
            }
            Job(++next, name, dir, size) to uri
        }
        _jobs.update { old -> old.filter { it.state == "running" || it.state == "waiting" } + list.map { it.first } }
        scope.launch {
            for ((job, uri) in list) {
                _jobs.update { js -> js.map { if (it.id == job.id) it.copy(state = "running") else it } }
                try {
                    api.upload(job.dir, uri, job.name, job.size) { done -> _jobs.update { js -> js.map { if (it.id == job.id) it.copy(done = done) else it } } }
                    _jobs.update { js -> js.map { if (it.id == job.id) it.copy(state = "done", done = job.size) else it } }
                    version.update { it + 1 }
                } catch (e: Exception) {
                    _jobs.update { js -> js.map { if (it.id == job.id) it.copy(state = "error", error = e.message) else it } }
                }
            }
        }
    }

    fun clear() = _jobs.update { js -> js.filter { it.state == "running" || it.state == "waiting" } }
}
