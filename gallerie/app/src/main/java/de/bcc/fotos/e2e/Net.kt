package de.bcc.fotos.e2e

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Abbrechen für die blockierenden Aufrufe: wer eine Kachel wegscrollt oder ein Video verlässt, soll keine Leitung weiter
 * belegen. [run] gilt für alles, was [JsonHttp.getBytes] in diesem Thread holt.
 */
class Cancel {
    @Volatile var cancelled = false; private set
    private val calls = HashSet<Call>()

    fun cancel() { cancelled = true; synchronized(calls) { calls.toList() }.forEach { it.cancel() } }

    fun <T> run(block: () -> T): T {
        val before = current.get()
        current.set(this)
        try { check(); return block() } finally { current.set(before) }
    }

    fun check() { if (cancelled) throw IOException("Abgebrochen.") }

    internal fun <T> track(call: Call, use: (Call) -> T): T {
        synchronized(calls) { calls += call }
        try { check(); return use(call) } finally { synchronized(calls) { calls -= call } }
    }

    companion object {
        private val current = ThreadLocal<Cancel?>()
        internal fun now(): Cancel? = current.get()
    }
}

/**
 * Höchstens [burst] Anfragen auf einmal und auf Dauer [perSecond] je Sekunde. Der Server erlaubt je Gerät 400 und 40/s
 * und sperrt es 30 Minuten aus, wenn es das dreimal in 2 Minuten überschreitet – so kommt die App nie in die Nähe.
 */
class Pace(private val burst: Double, private val perSecond: Double, private val now: () -> Long = System::nanoTime) {
    private var tokens = burst
    private var at = now()

    private fun fill() { val t = now(); tokens = minOf(burst, tokens + (t - at) / 1e9 * perSecond); at = t }

    /** ms bis zur nächsten freien Anfrage (0 = sofort), ohne sie zu verbrauchen. */
    @Synchronized fun waitMs(): Long { fill(); return if (tokens >= 1) 0 else ((1 - tokens) / perSecond * 1000).toLong() + 1 }

    @Synchronized private fun tryTake(): Boolean { fill(); return (tokens >= 1).also { if (it) tokens -= 1 } }

    /** Nimmt eine Anfrage und wartet, falls gerade keine frei ist. */
    fun take(cancel: Cancel? = null) {
        while (!tryTake()) {
            try { Thread.sleep(waitMs().coerceIn(1, 100)) } catch (e: InterruptedException) { throw IOException("Abgebrochen.") }
            cancel?.check()
        }
    }
}

/**
 * Schlüssel- und Store-API des BCC-Servers (/api/keys, /api/store, /api/auth/srp) über den
 * BCC-gepinnten Client. Fehler: [E2eException] mit Status und deutscher Meldung des Servers.
 */
class JsonHttp(base: String, private val client: OkHttpClient, @Volatile var token: String?) : StoreHttp {
    private val base = base.trim().trimEnd('/')

    private fun req(path: String) = Request.Builder().url(base + path).header("X-BCC-Request", "1").apply {
        token?.let { header("Authorization", "Bearer $it") }
    }

    private fun check(r: Response) {
        if (r.isSuccessful) return
        val detail = runCatching { JSONObject(r.peekBody(64 * 1024).string()).optString("detail") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "Das NAS antwortet mit Fehler ${r.code}."
        throw E2eException(r.code, detail)
    }

    /** Fotos und Vorschauen: bleibt die Verbindung stumm (WLAN gewechselt), nach 20 s neu versuchen statt nach 2 Minuten. */
    private val quick = client.newBuilder().readTimeout(20, TimeUnit.SECONDS).build()

    /**
     * Führt [req] aus. Sagt der Flutschutz des NAS „zu viele Anfragen“ (429 mit Retry-After), hat es noch nichts getan:
     * kurz warten und noch einmal, statt z. B. eine Sicherung mitten in der Arbeit abzubrechen.
     */
    private fun <T> send(req: Request, with: OkHttpClient = client, use: (Response) -> T): T {
        val cancel = Cancel.now()
        var tries = 0
        while (true) {
            pace.take(cancel)
            var wait = 0L
            val run = { c: Call -> c.execute().use { r ->
                val after = r.header("Retry-After")
                if (r.code == 429 && after != null && tries < 4) { wait = waitMs(after); null } else { check(r); use(r) }
            } }
            val call = with.newCall(req)
            val out = if (cancel != null) cancel.track(call, run) else run(call)
            if (wait == 0L) return out!!
            tries++
            try { Thread.sleep(wait) } catch (e: InterruptedException) { throw IOException("Abgebrochen.") }
            cancel?.check()
        }
    }

    fun call(b: Request.Builder): JSONObject = send(b.build()) { r ->
        val s = r.body.string()
        if (s.isBlank()) JSONObject() else JSONObject(s)
    }

    private fun json(o: JSONObject) = o.toString().toRequestBody(JSON)

    fun getSync(path: String) = call(req(path).get())
    fun postSync(path: String, body: JSONObject = JSONObject()) = call(req(path).post(json(body)))

    override suspend fun get(path: String) = withContext(Dispatchers.IO) { getSync(path) }
    override suspend fun post(path: String, body: JSONObject) = withContext(Dispatchers.IO) { postSync(path, body) }
    override suspend fun put(path: String, body: JSONObject) = withContext(Dispatchers.IO) { call(req(path).put(json(body))) }
    override suspend fun delete(path: String) = withContext(Dispatchers.IO) { call(req(path).delete()) }

    override fun putBytes(path: String, data: ByteArray, len: Int) {
        send(req(path).put(data.toRequestBody(OCTET, 0, len)).build()) { }
    }

    /** Binary POST (the eraser cut-out); the answer's bytes. */
    fun postBytes(path: String, data: ByteArray): ByteArray = client.newCall(req(path).post(data.toRequestBody(OCTET)).build()).execute().use { r ->
        check(r)
        r.body.bytes()
    }

    override fun getBytes(path: String): ByteArray = send(req(path).get().build(), quick) { it.body.bytes() }

    /**
     * Viele Vorschauen in einer Anfrage (gleiche Reihenfolge wie [ids], null = gibt es nicht). null = der Server kennt das
     * noch nicht, dann einzeln holen.
     */
    fun thumbs(ids: List<String>, size: Int): List<ByteArray?>? = try {
        send(req("/api/store/thumbs").post(json(JSONObject().put("size", "$size").put("ids", JSONArray(ids)))).build(), quick) { r ->
            parseThumbs(r.body.bytes(), ids.size)
        }
    } catch (e: E2eException) { if (e.code == 404 || e.code == 405) null else throw e }

    companion object {
        /** Jede Vorschau: 4 Byte Länge (höchstes zuerst, 0 = gibt es nicht), dann die verschlüsselten Bytes. */
        internal fun parseThumbs(b: ByteArray, count: Int): List<ByteArray?> {
            val buf = java.nio.ByteBuffer.wrap(b)
            return List(count) {
                if (buf.remaining() < 4) throw IOException("Die Antwort des NAS ist unvollständig.")
                val len = buf.int
                if (len < 0 || len > buf.remaining()) throw IOException("Die Antwort des NAS ist unvollständig.")
                if (len == 0) null else ByteArray(len).also { buf.get(it) }
            }
        }

        /** Gilt für die ganze App (Bilder, Sicherung, Abgleich zusammen). */
        val pace = Pace(burst = 200.0, perSecond = 25.0)

        /** Wartezeit nach einer 429: wie vom Server gewünscht, 1–10 s. */
        internal fun waitMs(after: String): Long = (after.trim().toLongOrNull() ?: 5L).coerceIn(1, 10) * 1000

        private val JSON = "application/json".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
    }
}
