package de.bcc.fotos

import kotlinx.coroutines.launch
import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.video.VideoFrameDecoder
import de.bcc.fotos.backup.Backup
import de.bcc.fotos.data.NasApi
import de.bcc.fotos.data.PhotoApi
import de.bcc.fotos.data.Prefs
import de.bcc.fotos.data.ServerTrust
import de.bcc.fotos.data.Store
import de.bcc.fotos.data.pinnedClient
import de.bcc.fotos.data.readCerts
import de.bcc.fotos.e2e.GalleryKeys
import de.bcc.fotos.e2e.GivenUp
import de.bcc.fotos.e2e.Previews
import de.bcc.fotos.e2e.StoreApi
import de.bcc.fotos.e2e.StoreFs
import de.bcc.fotos.e2e.StoreWeb
import de.bcc.fotos.ui.metered
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

class App : Application(), SingletonImageLoader.Factory {
    val prefs by lazy { Prefs(this) }
    val store by lazy { Store(filesDir) }
    /** Fotofarben alter Fotos, nur auf dem Gerät (ColorCache). */
    val colors by lazy { de.bcc.fotos.data.ColorCache(java.io.File(filesDir, "colors.cache")) }

    /** Was diese App auf diesem Android nicht lesen kann, bleibt gemerkt; mit einer neuen Fassung von einem der beiden wird es wieder versucht. */
    private fun unreadable(name: String) = GivenUp(java.io.File(filesDir, name), "${BuildConfig.VERSION_CODE} ${android.os.Build.FINGERPRINT}")
    private val noInfo by lazy { unreadable("no-info") }

    /** Vorschauen vom NAS, gebündelt und das Sichtbare zuerst. */
    val previews by lazy { StorePreviews { metered(this) } }

    /** Angesehene Originale, getrennt von den Vorschauen: sonst verdrängen wenige große Fotos alle Kacheln. */
    val originals: DiskCache by lazy {
        DiskCache.Builder().directory(cacheDir.resolve("originals").toOkioPath()).maxSizePercent(0.02).minimumMaxSizeBytes(50L shl 20).maximumMaxSizeBytes(300L shl 20).build()
    }

    /** The built-in BCC root and, for another BCC server, the one that was confirmed with its code at the sign-in. */
    private val trust by lazy { ServerTrust(readCerts(resources.openRawResource(R.raw.bcc_ca)), java.io.File(filesDir, "server-ca.crt")) }

    /** Vertraut nur der BCC-CA; alle Verbindungen der App gehen hierüber. */
    val pinned: OkHttpClient by lazy { pinnedClient(trust) }

    fun trustServer(root: java.security.cert.X509Certificate) {
        trust.save(root)
        pinned.connectionPool.evictAll()
    }

    /**
     * Für Vorschaubilder und Videos: hängt das Token nur an Anfragen an das eigene NAS an. Verschlüsselte Fotos
     * (https://store.bcc/...) werden hier auf dem Handy entschlüsselt und nie übers Netz geholt.
     */
    val authed: OkHttpClient by lazy {
        pinned.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == StoreWeb.HOST) {
                if (chain.call().isCanceled()) throw java.io.IOException("Canceled")
                return@addInterceptor StoreWeb.serve(this, request)
            }
            val nas = prefs.base.toHttpUrlOrNull()
            val token = prefs.token
            val same = nas != null && request.url.host == nas.host && request.url.port == nas.port && request.url.scheme == nas.scheme
            chain.proceed(if (same && token != null) request.newBuilder().header("Authorization", "Bearer $token").build() else request)
        }
            // Vorschaubilder: OkHttp lässt sonst nur 5 Abrufe je Host gleichzeitig zu -> beim Scrollen bleiben Kacheln lange leer.
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 12 })
            .build()
    }

    /** KI-Modelle für den Editor: nur vom eigenen Server (Startseite wie bei den Updates), mit Prüfsumme. null = nicht angemeldet. */
    fun models(): de.bcc.fotos.editor.ModelStore? =
        runCatching { de.bcc.fotos.editor.ModelStore(this, pinned, AppUpdate.site(prefs.base), inpaint) }.getOrNull()

    /** Radierer auf dem NAS: nur der 512er-Ausschnitt geht hin. Ohne Netz IOException, Absage des NAS mit dessen Text. Danach radiert das Handy, siehe phoneModel. */
    private val inpaint = de.bcc.fotos.editor.EraseMemo(de.bcc.fotos.editor.InpaintApi { req ->
        val h = GalleryKeys.http ?: throw java.io.IOException(de.bcc.fotos.editor.NEED_NAS)
        try { h.postBytes("/api/edit/erase", req) }
        catch (e: de.bcc.fotos.e2e.E2eException) { 
            throw de.bcc.fotos.editor.EraseRefused(e.message ?: "Radierer gerade nicht da.", cannot = e.code == 404 || e.code >= 500)
        }
    })

    @Volatile private var storeApi: Pair<StoreFs, StoreApi>? = null

    /**
     * API mit gespeichertem Token, oder `null`, wenn nicht angemeldet oder der BCC-Schlüssel auf diesem Handy (noch)
     * nicht entsperrt ist. Fotos liegen nur noch verschlüsselt auf dem NAS.
     */
    fun api(): PhotoApi? {
        val token = prefs.token ?: return null
        val nas = runCatching { NasApi(prefs.base, pinned, token) }.getOrNull() ?: return null
        GalleryKeys.store(this)?.let { fs ->
            storeApi?.let { (f, a) -> if (f === fs) return a }
            return StoreApi(this, fs, GalleryKeys.km?.me ?: prefs.user, nas, { GalleryKeys.http }, { GalleryKeys.km?.own() }) { GalleryKeys.km }
                .also { it.noInfo = noInfo; storeApi = fs to it }
        }
        return null
    }

    /** Lädt den BCC-Schlüssel einmal je Anmeldung (bei einem Fehler beim nächsten Mal wieder). */
    suspend fun ensureKeys() {
        val token = prefs.token ?: return
        if (!GalleryKeys.started || GalleryKeys.offline || GalleryKeys.state.value == GalleryKeys.State.ERROR) {
            GalleryKeys.start(this, prefs.base, pinned, token, prefs.user, prefs.storeSeen)
        }
        if (GalleryKeys.serverStore) prefs.storeSeen = true
    }

    /** Abmelden: Schlüssel und verschlüsselte Bibliothek dieser Person vom Handy entfernen. */
    fun forgetKeys(forgetLocked: Boolean = false) {
        storeApi = null
        de.bcc.fotos.cloud.CloudLibrary.forget(this)
        GalleryKeys.logout(this, forgetLocked)
        prefs.storeSeen = false
        colors.clear()
        noInfo.clear()
        Previews.forget()
    }

    override fun onCreate() {
        super.onCreate()
        Previews.given = unreadable("no-preview")
        Backup.schedule(this, prefs)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            colors.load()
            while (true) { kotlinx.coroutines.delay(30_000); runCatching { colors.saveIfDirty() } }
        }
        Thread { de.bcc.fotos.editor.clearVideoTemp(this) }.apply { isDaemon = true; name = "video-temp" }.start()
        if (!prefs.thumbCacheV2Cleared) {
            Thread { ThumbCache.migrate(prefs.thumbCacheV2Cleared, { ThumbCache.clearDisk(this) }, { prefs.thumbCacheV2Cleared = true }) }
                .apply { isDaemon = true; name = "thumb-cache-v2" }.start()
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        // Hardware-Bilder liegen nicht im App-Speicher: mehr Kacheln behalten, zurückscrollen ohne neues Entpacken
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.35).build() }
        .diskCache {
            DiskCache.Builder().directory(cacheDir.resolve("image_cache").toOkioPath()).maxSizePercent(0.05)
                .minimumMaxSizeBytes(100L shl 20).maximumMaxSizeBytes(800L shl 20).build()
        }
        .components {
            add(StoreFetcher.Factory(this@App))
            add(PhoneThumbFetcher.Factory(contentResolver))
            add(PhoneThumbFetcher.Key)
            add(OkHttpNetworkFetcherFactory(callFactory = { authed }))
            add(de.bcc.fotos.avi.AviStillDecoder.Factory())
            add(VideoFrameDecoder.Factory())
            add(coil3.gif.AnimatedImageDecoder.Factory())   // GIFs (und bewegte WebP) bewegen sich in der großen Ansicht
        }
        .build()
}
