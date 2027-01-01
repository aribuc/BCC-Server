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
    /** Photo colours of old photos, only on the device (ColorCache). */
    val colors by lazy { de.bcc.fotos.data.ColorCache(java.io.File(filesDir, "colors.cache")) }

    /** What this app cannot read on this Android stays remembered; with a new version of either of the two it is tried again. */
    private fun unreadable(name: String) = GivenUp(java.io.File(filesDir, name), "${BuildConfig.VERSION_CODE} ${android.os.Build.FINGERPRINT}")
    private val noInfo by lazy { unreadable("no-info") }

    /** Previews from the NAS, bundled and the visible ones first. */
    val previews by lazy { StorePreviews { metered(this) } }

    /** Originals that were viewed, separate from the previews: otherwise a few large photos push out all tiles. */
    val originals: DiskCache by lazy {
        DiskCache.Builder().directory(cacheDir.resolve("originals").toOkioPath()).maxSizePercent(0.02).minimumMaxSizeBytes(50L shl 20).maximumMaxSizeBytes(300L shl 20).build()
    }

    /** The built-in BCC root and, for another BCC server, the one that was confirmed with its code at the sign-in. */
    private val trust by lazy { ServerTrust(readCerts(resources.openRawResource(R.raw.bcc_ca)), java.io.File(filesDir, "server-ca.crt")) }

    /** Trusts only the BCC CA; all connections of the app go through this. */
    val pinned: OkHttpClient by lazy { pinnedClient(trust) }

    fun trustServer(root: java.security.cert.X509Certificate) {
        trust.save(root)
        pinned.connectionPool.evictAll()
    }

    /**
     * For previews and videos: attaches the token only to requests to the own NAS. Encrypted photos
     * (https://store.bcc/...) are decrypted here on the phone and never fetched over the network.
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
            // Previews: otherwise OkHttp only allows 5 requests per host at a time -> tiles stay empty for long while scrolling.
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 12 })
            .build()
    }

    /** AI models for the editor: only from the own server (start page as for the updates), with a checksum. null = not signed in. */
    fun models(): de.bcc.fotos.editor.ModelStore? =
        runCatching { de.bcc.fotos.editor.ModelStore(this, pinned, AppUpdate.site(prefs.base), inpaint) }.getOrNull()

    /** Eraser on the NAS: only the crop of 512 goes there. IOException without a network; if the NAS refuses, with its text. The phone erases after that, see phoneModel. */
    private val inpaint = de.bcc.fotos.editor.EraseMemo(de.bcc.fotos.editor.InpaintApi { req ->
        val h = GalleryKeys.http ?: throw java.io.IOException(de.bcc.fotos.editor.NEED_NAS)
        try { h.postBytes("/api/edit/erase", req) }
        catch (e: de.bcc.fotos.e2e.E2eException) { 
            throw de.bcc.fotos.editor.EraseRefused(e.message ?: "The eraser is not there right now.", cannot = e.code == 404 || e.code >= 500)
        }
    })

    @Volatile private var storeApi: Pair<StoreFs, StoreApi>? = null

    /**
     * API with the stored token, or `null` if not signed in or the BCC key is not unlocked on this phone
     * (yet). Photos only lie encrypted on the NAS now.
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

    /** Loads the BCC key once per sign-in (after an error again the next time). */
    suspend fun ensureKeys() {
        val token = prefs.token ?: return
        if (!GalleryKeys.started || GalleryKeys.offline || GalleryKeys.state.value == GalleryKeys.State.ERROR) {
            GalleryKeys.start(this, prefs.base, pinned, token, prefs.user, prefs.storeSeen)
        }
        if (GalleryKeys.serverStore) prefs.storeSeen = true
    }

    /** Signing out: remove the key and the encrypted library of this person from the phone. */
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
        // Hardware bitmaps are not in the app's memory: keep more tiles, scroll back without unpacking again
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
            add(coil3.gif.AnimatedImageDecoder.Factory())   // GIFs (and animated WebP) move in the large view
        }
        .build()
}
