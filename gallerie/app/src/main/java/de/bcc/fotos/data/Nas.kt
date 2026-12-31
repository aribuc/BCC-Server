package de.bcc.fotos.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/** Client für die BCC Foto-API (docs/photo-api.md im MediaSorter-Repo). */

/** Address of the first BCC server. Only for phones that signed in there before the app kept the address, see [Prefs.base]. */
const val DEFAULT_URL = "https://192.168.178.89:8443"
const val GALLERY_ROOT = "Galerie"
const val SPACE_FAMILY = "family"
const val SPACE_OWN = "own"
const val SPACE_PHONE = "phone"
/** In einem mit Personen geteilten Album (gehört dem Album, nicht der eigenen Zeitleiste). */
const val SPACE_SHARED = "shared"

/** Album, Archiv, Sperren, Löschen usw.: nur für NAS-Fotos außerhalb geteilter Alben (dort: „Aus Album entfernen“). */
fun photoTools(m: NasMedia?): Boolean = m != null && m.space != SPACE_SHARED

/** `null` vom NAS wird wie ein fehlendes Feld behandelt (Standardwert). */
val NasJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
    explicitNulls = false
}

/** Fehlerantwort `{"detail": "..."}`; `detail` ist deutsch und darf angezeigt werden. */
class ApiException(val status: Int, val detail: String) : Exception(detail)

@Serializable
data class NasMedia(
    val id: Long = 0,
    val path: String = "",
    val space: String = "",
    val name: String = "",
    val size: Long = 0,
    val mtime: Long = 0,
    val sha256: String? = null,
    val kind: String = "",
    val mime: String = "",
    /** UTC-Sekunden der Aufnahme. */
    val taken: Long? = null,
    val tz: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val duration: Double? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val camera: String? = null,
    val added: Long = 0,
    val favorite: Boolean = false,
    val archived: Boolean = false,
    /** Bearbeitete Fassung: Store-Id (lokal) des Originals, sonst null. */
    val orig: Long? = null,
    /** Original, das von dieser Fassung ersetzt wurde (versteckt, solange es sie gibt). */
    val hiddenBy: Long? = null,
    /** Rezept der Bearbeitung (JSON), zum erneuten Bearbeiten. */
    val edit: String? = null,
    /** Original ist noch da → „Original wiederherstellen“ (von [withEdits] gesetzt). */
    val canRevert: Boolean = false,
    /** Geteiltes Album: wer das Foto hineingelegt hat („Geteilt von …“). */
    val by: String? = null,
    /** Infos bearbeiten: Ort (Text) und Beschreibung. */
    val place: String? = null,
    val desc: String? = null,
    /** Fotofarbe (x.col, 0xRRGGBB) – nur bei neueren Uploads; sonst rechnet das Gerät sie (App.colors). */
    val color: Int? = null,
)

/** Speicher laut `/api/photos/info` (Bytes). */
@Serializable
data class Usage(
    val used: Long = 0,
    val quota: Long = 0,
    @kotlinx.serialization.SerialName("family_used") val familyUsed: Long = 0,
    @kotlinx.serialization.SerialName("family_quota") val familyQuota: Long = 0,
)

@Serializable
data class Uploaded(
    val path: String = "",
    val skipped: Boolean = false,
    val id: Long? = null,
    val sha256: String? = null,
)

@Serializable
data class Album(
    val id: Long = 0,
    val name: String = "",
    val mine: Boolean = false,
    val shared: Boolean = false,
    val cover: Long? = null,
    val count: Long = 0,
    val owner: String = "",
    val updated: JsonElement = JsonNull,
    /** PEOPLE = mit einzelnen Familienmitgliedern geteilt (eigener Schlüssel), sonst privat bzw. Familie ([shared]). */
    val kind: String = PRIVATE,
    /** Geteiltes Album: wer außer dem Besitzer drin ist. */
    val members: List<String> = emptyList(),
) {
    val people get() = kind == PEOPLE

    companion object {
        const val PRIVATE = "private"; const val FAMILY = "family"; const val PEOPLE = "people"
    }
}

@Serializable
private data class LoginReply(val user: JsonElement = JsonNull, val token: String = "")

/** Nur https; Klartext-HTTP ausschließlich für Test-Attrappen auf 127.0.0.1/localhost. */
fun isAllowedBase(base: String): Boolean {
    if (base.startsWith("https://")) return true
    val host = base.removePrefix("http://").takeIf { it != base }?.split('/', ':')?.firstOrNull()
    return host == "127.0.0.1" || host == "localhost"
}

/** What the person typed as the address of the server: "192.168.1.20" is enough, the rest is the same for every BCC server. */
fun fullBase(typed: String): String {
    val t = typed.trim().trimEnd('/')
    if (t.isEmpty() || "://" in t) return t
    return "https://" + if (Regex(":\\d+$").containsMatchIn(t) || '/' in t) t else "$t:8443"
}

/**
 * OkHttp-Client, der ausschließlich der BCC-CA vertraut (keine System-CAs).
 * Hostname-Prüfung bleibt aktiv; Weiterleitungen werden nicht verfolgt.
 */
fun pinnedClient(caPem: InputStream): OkHttpClient = pinnedClient(ServerTrust(readCerts(caPem)))

fun pinnedClient(trust: ServerTrust): OkHttpClient {
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    return OkHttpClient.Builder()
        .sslSocketFactory(ssl.socketFactory, trust)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        // viele Vorschaubilder gleichzeitig: Verbindungen offen halten statt jedes Mal neu verschlüsseln (TLS-Aufbau)
        .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()
}

/** Upload-Ordner der Galerie für ein Aufnahmedatum: `Galerie/JJJJ/MM`. */
fun uploadDir(year: Int, month: Int): String = "%s/%04d/%02d".format(GALLERY_ROOT, year, month)

/** Dateiname vom Server ohne Pfadanteile. */
fun safeName(name: String): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\')
    return if (base.isEmpty() || base == "." || base == "..") "datei" else base
}

class NasApi(base: String, private val http: OkHttpClient, @Volatile var token: String? = null) {
    val base: String = base.trim().trimEnd('/')

    init {
        require(isAllowedBase(this.base)) { "Die NAS-Adresse muss mit https:// beginnen." }
    }

    fun url(path: String, vararg query: Pair<String, String>): HttpUrl =
        "$base/api/photos/$path".toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()

    private fun request(url: HttpUrl) = Request.Builder().url(url).apply {
        token?.let { header("Authorization", "Bearer $it") }
    }

    private fun call(request: Request): String = http.newCall(request).execute().use { response ->
        check(response)
        response.body.string()
    }

    private fun get(path: String, vararg query: Pair<String, String>): String = call(request(url(path, *query)).build())

    private fun post(path: String, body: JsonElement): String = call(
        request(url(path))
            .header("X-BCC-Request", "1")
            .post(NasJson.encodeToString(JsonElement.serializer(), body).toRequestBody(JSON))
            .build(),
    )

    /**
     * Anmeldung, ohne dass die PIN das Handy verlässt (SRP): Handy und Server beweisen sich gegenseitig, dass sie
     * dasselbe wissen. Konten ohne SRP-Daten melden sich ein letztes Mal auf die alte Art an; gleich danach legt die
     * Gallerie die SRP-Daten für diese PIN an. Merkt sich das Token und liefert den Nutzernamen.
     */
    fun login(name: String, pin: String, device: String? = null): String {
        val j = de.bcc.fotos.e2e.JsonHttp(base, http, null)
        fun <T> api(block: () -> T): T = try { block() } catch (e: de.bcc.fotos.e2e.E2eException) {
            throw ApiException(e.code, e.message ?: "Das NAS antwortet mit Fehler ${e.code}.")
        }
        val start = try { j.postSync("/api/auth/srp/start", org.json.JSONObject().put("name", name).put("app", "photos")) }
            catch (e: de.bcc.fotos.e2e.E2eException) {
                if (e.code == 404) org.json.JSONObject().put("mode", "legacy")      // Server noch ohne SRP
                else throw ApiException(e.code, e.message ?: "Das NAS antwortet mit Fehler ${e.code}.")
            }
        if (start.optString("mode") == "srp") {
            val p = de.bcc.fotos.e2e.Srp.proof(name.trim().lowercase(), pin, de.bcc.fotos.e2e.E2e.unb64(start.getString("salt")), start.getInt("iter"),
                de.bcc.fotos.e2e.Srp.unb64(start.getString("B")))
            val o = api {
                j.postSync("/api/auth/srp/finish", org.json.JSONObject().put("sid", start.getString("sid"))
                    .put("A", de.bcc.fotos.e2e.Srp.b64(p.A)).put("M1", de.bcc.fotos.e2e.E2e.b64(p.m1)).apply { device?.let { put("device", it) } })
            }
            // auch der Server beweist, dass er die PIN-Prüfdaten kennt (schützt vor einem falschen Server dazwischen)
            if (!java.security.MessageDigest.isEqual(de.bcc.fotos.e2e.E2e.unb64(o.getString("M2")), p.expectedM2()))
                throw ApiException(0, "Die Antwort des NAS ist ungültig.")
            token = o.getString("token")
            return o.getString("user")
        }
        val body = buildJsonObject { put("name", name); put("password", pin) }
        val reply = NasJson.decodeFromString<LoginReply>(post("login", body))
        if (reply.token.isEmpty()) throw ApiException(500, "Unerwartete Antwort vom NAS")
        token = reply.token
        val user = reply.user
        val who = when {
            user is JsonPrimitive && user.isString -> user.content
            user is kotlinx.serialization.json.JsonObject -> user["name"]?.jsonPrimitive?.contentOrNull ?: name
            else -> name
        }
        try {
            val (salt, iter, v) = de.bcc.fotos.e2e.Srp.registration(who, pin)
            de.bcc.fotos.e2e.JsonHttp(base, http, token).postSync("/api/auth/srp/register",
                org.json.JSONObject().put("salt", salt).put("iter", iter).put("v", v))
        } catch (e: Exception) { }   // nächste Anmeldung versucht es wieder
        return who
    }

    fun logout() {
        try {
            post("logout", buildJsonObject {})
        } finally {
            token = null
        }
    }

    fun info(): Usage = NasJson.decodeFromString(get("info"))

    private companion object {
        val JSON = "application/json".toMediaType()

        fun check(response: Response) {
            if (response.isSuccessful) return
            val detail = runCatching {
                NasJson.parseToJsonElement(response.peekBody(64 * 1024).string())
                    .jsonObject["detail"]?.jsonPrimitive?.contentOrNull
            }.getOrNull() ?: "Das NAS antwortet mit Fehler ${response.code}."
            throw ApiException(response.code, detail)
        }
    }
}

/** Zwischenstand der NAS-Bibliothek (wird als Datei gespeichert). */
@Serializable
data class LibraryCache(val cursor: JsonElement = JsonPrimitive(0), val items: List<NasMedia> = emptyList())
