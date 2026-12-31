package de.bcc.fotos

import android.app.Application
import de.bcc.fotos.data.SPACE_PHONE
import de.bcc.fotos.data.SPACE_OWN
import de.bcc.fotos.data.SPACE_FAMILY
import de.bcc.fotos.data.uploadDir
import de.bcc.fotos.data.FilePlace
import de.bcc.fotos.data.Geo
import de.bcc.fotos.data.Place
import de.bcc.fotos.data.Usage
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.bcc.fotos.backup.Backup
import de.bcc.fotos.data.Album
import de.bcc.fotos.data.ApiException
import de.bcc.fotos.data.LibraryCache
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.MemPhoto
import de.bcc.fotos.data.memories
import de.bcc.fotos.ui.MemoryCard
import de.bcc.fotos.data.MEDIA_FILES
import de.bcc.fotos.data.PhotoApi
import de.bcc.fotos.data.TrashEntry
import de.bcc.fotos.data.codeFits
import de.bcc.fotos.data.deviceFolders
import de.bcc.fotos.data.freeable
import de.bcc.fotos.data.fullBase
import de.bcc.fotos.data.joinTrash
import de.bcc.fotos.data.newServerRoot
import de.bcc.fotos.data.queryPhoneTrash
import de.bcc.fotos.data.renewed
import de.bcc.fotos.data.targetFolders
import de.bcc.fotos.data.unhashed
import de.bcc.fotos.data.unknownServer
import de.bcc.fotos.data.NasApi
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.withEdits
import de.bcc.fotos.data.phoneTwins
import de.bcc.fotos.editor.Recipe
import de.bcc.fotos.editor.exportJpeg
import de.bcc.fotos.data.mergeTimeline
import de.bcc.fotos.data.queryLocalMedia
import de.bcc.fotos.e2e.StoreApi
import de.bcc.fotos.e2e.Vault
import de.bcc.fotos.e2e.E2eException
import de.bcc.fotos.e2e.GalleryKeys
import de.bcc.fotos.e2e.LockedApi
import de.bcc.fotos.ui.LockedOnPhone
import de.bcc.fotos.e2e.LockedCancelled
import de.bcc.fotos.e2e.LockedDevice
import de.bcc.fotos.e2e.LockedDeviceInfo
import de.bcc.fotos.e2e.LockedInfo
import de.bcc.fotos.e2e.LockedInvalidated
import de.bcc.fotos.e2e.LockedSession
import de.bcc.fotos.e2e.NewLockedDevice
import de.bcc.fotos.e2e.SpaceKey
import de.bcc.fotos.e2e.lockedRemoveBlocked
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import de.bcc.fotos.data.toPhoto
import de.bcc.fotos.data.extraCopies
import de.bcc.fotos.data.sameNameGroups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import de.bcc.fotos.data.Cleanup
import coil3.toBitmap
import coil3.request.allowHardware
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.net.ssl.SSLException

/** Anzeigbarer deutscher Text zu einem Fehler (Server-`detail` direkt, keine Fachbegriffe). */
fun errorMessage(context: Context, e: Throwable): String = when (e) {
    is ApiException -> e.detail
    is SSLException -> context.getString(R.string.error_tls)
    is IOException -> context.getString(R.string.offline)
    is IllegalArgumentException -> e.message ?: context.getString(R.string.error_generic)
    else -> context.getString(R.string.error_generic)
}

/** Verschlüsselte Einstellung der gemerkten Aufräum-Vorschläge (gemeinsam mit der Website) und der lokale Schärfe-Zwischenspeicher. */
private const val CLEANUP_KEPT = "cleanup-kept"
private const val CLEANUP_CACHE = "cleanup-sharp"

/** Der gesperrte Ordner schließt sich so lange nach dem Wechsel in den Hintergrund. */
private const val LOCK_AFTER_MS = 60_000L

/** So much is read back at most over a metered connection to check locked copies. */
private const val CHECK_METERED = 100L * 1024 * 1024

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App
    val prefs get() = app.prefs

    var loggedIn by mutableStateOf(app.prefs.token != null)
        private set
    /** "Ohne Anmeldung weiter": only the photos of this phone, no NAS. */
    var phoneOnly by mutableStateOf(app.prefs.token == null && app.prefs.phoneOnly)
        private set
    var user by mutableStateOf(app.prefs.user)
        private set
    var photos by mutableStateOf<List<Photo>>(emptyList())
        private set
    var albums by mutableStateOf<List<Album>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var offline by mutableStateOf(false)
        private set
    var backupEnabled by mutableStateOf(app.prefs.backupEnabled)
        private set
    var wifiOnly by mutableStateOf(app.prefs.wifiOnly)
        private set

    /** Letzter Fehler, der kein Netzproblem ist (wird als Snackbar gezeigt). */
    var problem by mutableStateOf<String?>(null)

    /** Archivierte NAS-Fotos (nicht in der Zeitleiste). */
    var archived by mutableStateOf<List<Photo>>(emptyList())
        private set

    /** Ordner auf dem Handy (Kamera, WhatsApp …). */
    var folders by mutableStateOf<List<Pair<String, List<Photo>>>>(emptyList())
        private set

    /** Rückblicke (vor N Jahren, Reisen, dein Jahr) oben in der Zeitleiste. */
    var memoriesList by mutableStateOf<List<MemoryCard>>(emptyList())
        private set

    var showMemories by mutableStateOf(app.prefs.showMemories)
        private set

    /** Teilen mit Familienmitgliedern läuft. */
    var shareBusy by mutableStateOf(false)
        private set

    /** Liste, durch die die Vollbild-Ansicht blättert. */
    var viewerList by mutableStateOf<List<Photo>>(emptyList())
        private set
    /** It is a folder of the phone: there the file itself is the entry, also when it is on the NAS. */
    private var viewerFiles = false

    /** Counts the lists shown one after the other: "Rückgängig" only touches the one it belongs to. */
    private var viewerRun = 0
    /** The large view goes to this photo as soon as it has it: it was just brought back. */
    var reveal by mutableStateOf<Photo?>(null)

    fun view(list: List<Photo>, files: Boolean = false) {
        viewerRun++
        reveal = null
        viewerFiles = files
        viewerList = list
    }

    /** Foto im eigenen Editor (Route „bearbeiten“). */
    var editing by mutableStateOf<Photo?>(null)
    /** "Bearbeitung kopieren": tone, colour and filter to paste onto other photos (only while the app runs, like on the website). */
    var copiedEdit by mutableStateOf<Recipe?>(null)
    /** Etwas Längeres läuft ("Bearbeitung einfügen", Prüfen gesperrter Kopien): Text für die Snackbar, sonst null. */
    var pasteStep by mutableStateOf<String?>(null)
    /** Fotos für die Collage (Route „collage“). */
    var collagePhotos by mutableStateOf<List<Photo>?>(null)

    /** Ort je NAS-Foto (offline aus GPS berechnet). */
    var places by mutableStateOf<Map<Long, Place>>(emptyMap())
        private set
    /** Verzeichnis und letzte Antwort der Suche. */
    val search = de.bcc.fotos.ui.SearchMemo()

    var usage by mutableStateOf<Usage?>(null)
        private set

    var autoDelete by mutableStateOf(app.prefs.autoDelete)
        private set

    var showFamily by mutableStateOf(app.prefs.showFamily)
        private set

    private val geo by lazy { runCatching { Geo.load(app) }.getOrNull() }

    private var library = LibraryCache()
    private var local = emptyList<LocalMedia>()

    /** NAS-Fotos, die die Gallerie zeigt (Familienordner nur, wenn eingeschaltet). */
    private fun visible() = if (showFamily) library.items else library.items.filter { it.space != SPACE_FAMILY }

    /**
     * Baut Zeitleiste, Archiv, Ordner und Rückblicke neu – im Hintergrund (mit 100 000 Fotos dauert das auf dem Handy
     * spürbar; auf dem Bildschirm-Thread würde es das Scrollen anhalten). Ein neuer Aufruf ersetzt einen laufenden.
     */
    private var mergeJob: Job? = null
    private fun remerge() {
        val items = visible()
        val loc = local
        val mem = showMemories
        mergeJob?.cancel()
        mergeJob = viewModelScope.launch(Dispatchers.Default) {
            val sha = app.store.loadHashes().sha
            val merged = mergeTimeline(items, loc, sha)
            val twins = phoneTwins(loc, sha)
            val arch = withEdits(items).filter { it.archived }.map { it.toPhoto(twins) }.sortedByDescending { it.time }
            val onNas = items.mapNotNullTo(HashSet()) { it.sha256 }
            val dirs = deviceFolders(loc).map { (name, list) -> name to list.map { it.toPhoto().copy(saved = sha[it.hashKey] in onNas) } }
            val cards = if (mem) memoryCards(merged) else emptyList()
            // Nichts Neues (der Normalfall beim Öffnen): dieselbe Liste behalten, sonst baut sich das ganze Raster neu auf
            val old = withContext(Dispatchers.Main) { listOf(photos, archived, viewerList) }
            val (oldDirs, oldCards) = withContext(Dispatchers.Main) { folders to memoriesList }
            val now = if (withContext(Dispatchers.Main) { viewerFiles }) dirs.flatMap { it.second } else merged + arch
            val view = renewed(old[2], now)
            val same = listOf(merged == old[0], arch == old[1], view == old[2], dirs == oldDirs, cards == oldCards)
            withContext(Dispatchers.Main) {
                if (!same[0] || photos !== old[0]) photos = merged
                if (!same[1] || archived !== old[1]) archived = arch
                if (!same[3] || folders !== oldDirs) folders = dirs
                if (!same[4] || memoriesList !== oldCards) memoriesList = cards
                // Offene Vollbild-Liste mit frischen Daten (Favorit/Archiv) aktualisieren.
                if (viewerList === old[2]) { if (!same[2]) viewerList = view }
                else viewerList = renewed(viewerList, if (viewerFiles) dirs.flatMap { it.second } else merged + arch)
            }
        }
    }

    /** Momentaufnahme der Fotoliste schreiben (App geht in den Hintergrund): der nächste Start ist dann sofort da. */
    fun flushStore() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { (app.api() as? StoreApi)?.flush() } }
    }

    /** Files are being deleted or brought back: the lists stay as they are until it is over, otherwise photos would go and come back. */
    var moving by mutableIntStateOf(0)
        private set
    private var again = false

    /** Something has changed: reload for sure, if need be right after the run that is still going on. */
    private fun refreshAfter() {
        again = true
        runAgain()
    }

    private fun runAgain() {
        if (!again || loading || moving > 0) return
        again = false
        refresh()
    }

    fun refresh() {
        if (loading || moving > 0) return
        loading = true
        viewModelScope.launch {
            try {
                val api = withContext(Dispatchers.IO) {
                    // verschlüsselte Bibliothek: nie im Klartext auf dem Handy speichern (nur im Speicher)
                    if (!prefs.storeSeen) library = app.store.loadLibrary()
                    local = queryLocalMedia(app)
                    app.ensureKeys()
                    val api = app.api()
                    // erst zeigen, was das Handy schon kennt (verschlüsselte Momentaufnahme), dann übers Netz abgleichen
                    if (api is StoreApi && library.items.isEmpty()) runCatching { library = api.localLibrary() }
                    remerge()
                    if (api == null) return@withContext null
                    library = api.syncLibrary(library)
                    de.bcc.fotos.cloud.CloudLibrary.changed(app)
                    saveLibrary()
                    remerge()
                    albums = api.albums()
                    usage = runCatching { api.info() }.getOrNull()
                    api
                }
                offline = false
                indexPlaces()
                if (api is StoreApi) enrich(api)
            } catch (e: Exception) {
                fail(e)
            } finally {
                loading = false
                runAgain()
            }
        }
    }

    private fun saveLibrary() = app.store.saveLibrary(if (prefs.storeSeen) LibraryCache() else library)

    /** Fotos ohne Fotodaten (Ort, Kamera, Größe) bekommen sie nachträglich – hier gelesen, der Server sieht sie nicht. */
    private var enriching = false
    private fun enrich(api: StoreApi) {
        if (enriching) return
        enriching = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Liste nur alle paar Sekunden neu bauen, nicht nach jeder Handvoll Fotos (ruckelt sonst)
                var shown = System.nanoTime()
                var pending = false
                while (api.enrich(50) > 0) {
                    pending = true
                    if (System.nanoTime() - shown > 8_000_000_000L) {
                        library = api.syncLibrary(library)
                        withContext(Dispatchers.Main) { remerge() }
                        shown = System.nanoTime(); pending = false
                    }
                }
                if (pending) {
                    library = api.syncLibrary(library)
                    withContext(Dispatchers.Main) { remerge() }
                }
                indexPlaces()
            } catch (e: Exception) {
            } finally { enriching = false }
        }
    }

    /** Town of a photo that is only on the phone. Not on the main thread: the first time the list of towns is read. */
    fun placeAt(lat: Double, lon: Double): Place? = geo?.lookup(lat, lon)

    /** Orte nur für neue Fotos nachschlagen (im Hintergrund). */
    private fun indexPlaces() = viewModelScope.launch(Dispatchers.Default) {
        val g = geo ?: return@launch
        val known = places
        val items = library.items
        if (items.all { it.id in known || it.lat == null || it.lon == null }) return@launch
        val out = HashMap(known)
        for (m in items) {
            val lat = m.lat ?: continue
            val lon = m.lon ?: continue
            if (m.id !in out) g.lookup(lat, lon)?.let { out[m.id] = it }
        }
        places = out
    }

    private fun fail(e: Exception) {
        when {
            e is ApiException && e.status == 401 -> signOutLocally()
            e is IOException && e !is SSLException -> offline = true
            else -> problem = errorMessage(app, e)
        }
    }

    /** Why the last sign-in failed (survives turning the phone). */
    var loginError by mutableStateOf<String?>(null)
        private set

    /**
     * The person signs in at a BCC server this app does not know yet and has to type its code. Name and password wait only
     * here in memory; [root] proves nothing until the code fits.
     */
    class NewServer(val base: String, val name: String, val pin: String, val root: java.security.cert.X509Certificate) {
        internal var tries = 0
    }

    var newServer by mutableStateOf<NewServer?>(null)
        private set
    /** The code typed last did not fit. */
    var codeWrong by mutableStateOf(false)
        private set

    /** [code] = server code from a scanned QR code: a new server is then confirmed without typing. */
    fun login(typed: String, name: String, pin: String, code: String = "") {
        if (loading) return
        val base = fullBase(typed)
        loading = true
        loginError = null
        viewModelScope.launch {
            var unknown: NewServer? = null
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    val api = NasApi(base, app.pinned)
                    val who = api.login(name.trim(), pin, Vault.deviceId(app))
                    prefs.base = api.base
                    prefs.signedIn(who)
                    prefs.token = api.token
                    prefs.phoneOnly = false
                    app.ensureKeys()
                }.exceptionOrNull()?.also { e ->
                    if (e.unknownServer()) unknown = newServerRoot(base)?.let { NewServer(base, name, pin, it) }
                }
            }
            loading = false
            if (error != null) {
                codeWrong = false
                newServer = unknown
                if (unknown == null) loginError = errorMessage(app, error)
                else if (code.isNotEmpty()) confirmServer(code)      // does not fit: the dialog says so and asks for it
                return@launch
            }
            user = prefs.user
            backupEnabled = prefs.backupEnabled
            autoDelete = prefs.autoDelete
            offline = false
            loggedIn = true
            phoneOnly = false
            Backup.schedule(app, prefs)
            refresh()
        }
    }

    /** Fits: the app trusts this server from now on and the sign-in goes on by itself. After five wrong codes it is over. */
    fun confirmServer(code: String) {
        val n = newServer ?: return
        if (codeFits(code, n.root)) {
            newServer = null
            viewModelScope.launch {
                withContext(Dispatchers.IO) { app.trustServer(n.root) }
                login(n.base, n.name, n.pin)
            }
        } else if (++n.tries >= 5) {
            newServer = null
            loginError = app.getString(R.string.server_code_wrong)
        } else codeWrong = true
    }

    fun forgetNewServer() { newServer = null }

    /** Only the photos of this phone, without a server. "Anmelden" in the account sheet leads back to the sign-in screen. */
    fun usePhoneOnly(on: Boolean) {
        prefs.phoneOnly = on
        phoneOnly = on
        loginError = null
        if (on) refresh() else { photos = emptyList(); folders = emptyList(); memoriesList = emptyList() }
    }

    /**
     * Abmelden. [forgetLocked] = „Dieses Gerät vergessen“: der Platz beim Server wird zuerst entfernt (so gut es geht),
     * dann der Geräteschlüssel des gesperrten Ordners auf dem Handy. Sonst bleibt er (siehe [LockedDevice]).
     */
    fun logout(forgetLocked: Boolean = false) {
        val api = app.api()
        viewModelScope.launch {
            // erst jede laufende Sicherung beenden: sie arbeitet sonst mit Schlüsseln und Anmeldung weiter, die gleich weg sind
            withContext(Dispatchers.IO) { runCatching { Backup.stopAndWait(app) } }
            if (forgetLocked) withContext(Dispatchers.IO) { runCatching { forgetLockedSlot() } }
            signOutLocally(forgetLocked)
            withContext(Dispatchers.IO) { runCatching { api?.logout() } }
        }
    }

    /** Entfernt den Platz dieses Handys beim Server – nie den des letzten freigegebenen Geräts ohne Notfallkopie. */
    private suspend fun forgetLockedSlot() {
        val api = storeApi().lockedApi()
        val id = LockedDevice.local(app, api.me)?.first ?: return
        val info = api.info()
        if (info.devices.none { it.id == id } || lockedRemoveBlocked(info.devices, id, info.rcWrap != null)) return
        api.remove(id)
    }

    /** Was beim Abmelden mit dem Schlüssel des gesperrten Ordners auf diesem Handy wäre (für den Abmelden-Dialog). */
    suspend fun lockedOnPhone(): LockedOnPhone {
        if (!LockedDevice.hasKey(app)) return LockedOnPhone.NONE
        return try {
            val api = storeApi().lockedApi()
            val id = LockedDevice.local(app, api.me)?.first ?: return LockedOnPhone.NONE
            val info = withContext(Dispatchers.IO) { api.info() }
            if (lockedRemoveBlocked(info.devices, id, info.rcWrap != null)) LockedOnPhone.ONLY else LockedOnPhone.OK
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LockedOnPhone.UNKNOWN
        }
    }

    /** Abgelaufene Sitzung (401) und Abmelden: der Geräteschlüssel des gesperrten Ordners bleibt, außer [forgetLocked]. */
    private fun signOutLocally(forgetLocked: Boolean = false) {
        lock()
        prefs.token = null
        app.store.clear()
        app.forgetKeys(forgetLocked)
        // entschlüsselte Bilder dieser Person nicht auf dem Handy liegen lassen
        coil3.SingletonImageLoader.get(app).memoryCache?.clear()
        viewModelScope.launch(Dispatchers.IO) { runCatching { ThumbCache.clearDisk(app) } }
        Backup.schedule(app, prefs)
        library = LibraryCache()
        photos = emptyList()
        albums = emptyList()
        undo = null
        trash = null
        lockedShas = null
        lockedTwins = null
        deleteAsk = null
        // auch Orte, Suche und Raster gehören dieser Person
        places = emptyMap()
        search.clear()
        de.bcc.fotos.ui.GridMemo.clear()
        loggedIn = false
    }


    private fun ids(list: List<Photo>) = list.mapNotNull { it.nas?.id }

    /** Ändert NAS-Einträge lokal (nach erfolgreicher Server-Antwort) und speichert den Zwischenstand. */
    private fun updateItems(ids: Collection<Long>, change: (NasMedia) -> NasMedia?) {
        val set = ids.toHashSet()
        library = library.copy(items = library.items.mapNotNull { if (it.id in set) change(it) else it })
        saveLibrary()
    }

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun setFavorite(list: List<Photo>, favorite: Boolean) = action {
        val ids = ids(list).ifEmpty { return@action }
        withContext(Dispatchers.IO) {
            app.api()?.setFavorite(ids, favorite)
            updateItems(ids) { it.copy(favorite = favorite) }
        }
        remerge()
    }

    fun toggleFavorite(photo: Photo) = setFavorite(listOf(photo), photo.nas?.favorite != true)

    fun setInfo(photo: Photo, taken: Long?, place: String, desc: String) = action {
        val id = photo.nas?.id ?: return@action
        withContext(Dispatchers.IO) {
            app.api()?.setInfo(id, taken, place, desc)
            updateItems(listOf(id)) {
                it.copy(taken = taken ?: it.taken, place = place.trim().take(200).ifEmpty { null }, desc = desc.trim().take(2000).ifEmpty { null })
            }
        }
        remerge()
    }

    fun setArchived(list: List<Photo>, archive: Boolean) = action {
        val ids = ids(list).ifEmpty { return@action }
        withContext(Dispatchers.IO) {
            app.api()?.setArchived(ids, archive)
            updateItems(ids) { it.copy(archived = archive) }
        }
        remerge()
        problem = app.resources.getQuantityString(if (archive) R.plurals.archived_n else R.plurals.unarchived_n, ids.size, ids.size)
    }

    /** Rückblicke aus der Zeitleiste (ohne Archiv, Gesperrtes, geteilte Alben), Tag in der Zeitzone des Handys. */
    private fun memoryCards(list: List<Photo>): List<MemoryCard> {
        val sorted = list.sortedBy { it.time }          // gleicher Tag: früheste zuerst (wie die Website)
        val byKey = sorted.associateBy { it.key }
        val input = sorted.map { p ->
            val n = p.nas
            val at = n?.lat != null && n.lon != null
            MemPhoto(p.key, p.day(), if (at) n.lat else null, if (at) n.lon else null, n?.favorite == true)
        }
        return memories(input, java.time.LocalDate.now()).mapNotNull { m ->
            val ps = m.ids.mapNotNull(byKey::get)
            byKey[m.cover]?.let { MemoryCard(m, ps, it) }
        }
    }

    fun updateShowMemories(on: Boolean) {
        prefs.showMemories = on
        showMemories = on
        remerge()
    }

    fun updateShowFamily(on: Boolean) {
        prefs.showFamily = on
        showFamily = on
        remerge()
    }

    /** NAS-Fotos aus „Meine Dateien“ und Handy-Backup: in der BCC-App/NAS-Website sichtbar, noch nicht in der Galerie. */
    fun importable(): List<Photo> =
        withEdits(library.items).filter { it.space == SPACE_OWN || it.space == SPACE_PHONE }.map { it.toPhoto() }.sortedByDescending { it.time }

    /**
     * Holt Fotos in die Galerie: verschiebt sie nach `Galerie/JJJJ/MM` (Aufnahmedatum). Danach sind sie nur noch in
     * der Gallerie zu sehen, nicht mehr auf der NAS-Website und in der BCC-App. ids, Favoriten und Alben bleiben.
     */
    fun importToGallery(list: List<Photo>, done: () -> Unit) = action {
        val items = list.mapNotNull { it.nas }.filter { it.space == SPACE_OWN || it.space == SPACE_PHONE }
        if (items.isEmpty()) return@action
        val zone = java.time.ZoneId.systemDefault()
        val moved = withContext(Dispatchers.IO) {
            val api = app.api() ?: return@withContext 0L
            items.groupBy { java.time.Instant.ofEpochSecond(it.taken ?: it.mtime).atZone(zone).let { d -> d.year to d.monthValue } }
                .entries.sumOf { (ym, group) -> api.move(group, uploadDir(ym.first, ym.second)) }
        }
        problem = app.resources.getQuantityString(R.plurals.imported_n, moved.toInt(), moved.toInt())
        done()
        refreshAfter()
    }

    /** Überzählige exakte Kopien auf dem NAS (je Gruppe bleibt eine). */
    fun duplicates(): List<Photo> = extraCopies(withEdits(library.items).filter { it.space != SPACE_FAMILY }).map { it.toPhoto() }.sortedByDescending { it.time }

    /** Gleicher Dateiname im selben Bereich, anderer Inhalt – nur zum Ansehen. */
    fun sameName(): List<Photo> = sameNameGroups(withEdits(library.items)).flatten().map { it.toPhoto() }

    /** Alle überzähligen Kopien in den Papierkorb (wiederherstellbar). */
    fun deleteDuplicates() = delete(duplicates()) { app.resources.getQuantityString(R.plurals.duplicates_deleted, it, it) }

    // ---------------------------------------------------------------- Löschen (Handy und NAS)

    /** Photos on this phone; also holds the question Android asks before they change. */
    val phone = PhoneFiles(application)

    private val nasBin = object : NasBin {
        private suspend fun nas(block: (PhotoApi) -> Unit) = withContext(Dispatchers.IO) { block(app.api() ?: throw IOException("no NAS")) }
        override suspend fun remove(items: List<NasMedia>) = nas { it.delete(items) }
        override suspend fun bringBack(items: List<NasMedia>) = nas { it.restore(items) }
        override suspend fun restore(ids: List<String>) = nas { it.restoreTrash(ids) }
        override suspend fun purge(ids: List<String>) = nas { it.purgeTrash(ids) }
    }

    /** What the person wants to delete; the page asks before anything happens. [done] clears the selection. */
    class DeleteAsk(val list: List<Photo>, val done: () -> Unit)
    var deleteAsk by mutableStateOf<DeleteAsk?>(null)

    /** The last deletion, as long as its message offers "Rückgängig". [list]: what the large view number [run] showed before. */
    class Undo(val text: String, internal val items: List<Doomed>, internal val list: List<Photo> = emptyList(), internal val run: Int = -1)
    var undo by mutableStateOf<Undo?>(null)

    /** Ask once for "Medienverwaltung" (otherwise Android asks at every deletion); any answer is final. */
    var offerManage by mutableStateOf(!app.prefs.manageOffered)
        private set

    /** Phones that allowed the photos before this version asked for their place too ([FilePlace.missing]): ask Android once. */
    fun askForPlaces(): Boolean {
        if (prefs.askedPlace || !FilePlace.missing(app)) return false
        prefs.askedPlace = true
        return true
    }

    fun manageOffered() {
        prefs.manageOffered = true
        offerManage = false
    }

    private fun filesAction(block: suspend () -> Unit) {
        viewModelScope.launch {
            moving++
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            } finally {
                moving--
                refreshAfter()
            }
        }
    }

    /**
     * Checksums of phone files. Missing ones are computed where the size says that the file could be one of [sizes]; what is on
     * the NAS ([nas]) without its place counts as the same photo ([FilePlace]).
     */
    private suspend fun checksums(files: List<LocalMedia>, sizes: Set<Long>, nas: Set<String>): Map<String, String> {
        val known = app.store.loadHashes().sha
        val fresh = HashMap<String, String>()
        try {
            for (m in unhashed(files, known, sizes)) {
                currentCoroutineContext().ensureActive()
                val sha = Backup.sha256(app, m) ?: continue
                fresh[m.hashKey] = if (sha in nas) sha else FilePlace.oldSha(app, m)?.takeIf { it in nas } ?: sha
            }
        } finally {
            app.store.addHashes(fresh)
        }
        return if (fresh.isEmpty()) known else known + fresh
    }

    /** The copies of these NAS photos on this phone (same content), by checksum. */
    private suspend fun phoneCopies(nas: List<NasMedia>): Map<String, List<LocalMedia>> {
        val want = nas.mapNotNullTo(HashSet()) { it.sha256?.lowercase() }
        if (want.isEmpty()) return emptyMap()
        val sha = checksums(local, nas.mapTo(HashSet()) { it.size }, want)
        return local.groupBy { sha[it.hashKey]?.lowercase().orEmpty() }.filterKeys { it in want }
    }

    private fun originalsOf(nas: List<NasMedia>) = (app.api() as? StoreApi)?.originalsOf(nas).orEmpty()

    /**
     * What has to go together with each photo. Its copies on the phone stay if the same content is still to be seen
     * somewhere else (e.g. only a duplicate is deleted), otherwise they would turn up as "nur auf dem Handy".
     */
    private suspend fun doomed(list: List<Photo>): List<Doomed> {
        val nas = list.mapNotNull { it.nas }
        // the original hidden behind an edited photo goes along, so does its copy on the phone
        val originals = originalsOf(nas).associateBy { it.id }
        // visible() still contains these originals (only the time line leaves them out): they do not stay either
        val gone = nas.mapTo(HashSet()) { it.id } + originals.keys
        val stays = visible().mapNotNullTo(HashSet()) { m -> m.sha256?.lowercase()?.takeIf { m.id !in gone } }
        val copies = phoneCopies(nas + originals.values)
        val used = HashSet<Long>()
        fun copiesOf(m: NasMedia) = m.sha256?.lowercase()?.takeIf { it !in stays }?.let { copies[it] }.orEmpty()
        return list.map { p ->
            val files = if (p.nas == null) listOfNotNull(p.local)
                        else copiesOf(p.nas) + p.nas.orig?.let { originals[it] }?.let(::copiesOf).orEmpty()
            Doomed(p, p.nas, files.filter { used.add(it.id) })
        }
    }

    /** Takes what was deleted out of all lists. */
    private suspend fun dropGone(done: List<Doomed>) {
        if (done.isEmpty()) return
        val ids = done.mapNotNullTo(HashSet()) { it.nas?.id }
        val files = done.flatMapTo(HashSet()) { d -> d.phone.map { it.id } }
        // their hidden originals are gone, too: they must not turn up in the time line until the next sync
        withContext(Dispatchers.IO) { if (ids.isNotEmpty()) updateItems(ids + originalsOf(done.mapNotNull { it.nas }).map { it.id }) { null } }
        dropFiles(files)
        val stays = { p: Photo -> if (p.nas != null) p.nas.id !in ids else p.local?.id !in files }
        viewerList = viewerList.filter(stays)
        externList = externList.filter(stays)
        remerge()
    }

    private fun dropFiles(ids: Set<Long>) { if (ids.isNotEmpty()) local = local.filter { it.id !in ids } }

    /** Into the trash on both sides (before Android 11 the phone has none: gone for good there), with "Rückgängig". */
    fun delete(list: List<Photo>, done: () -> Unit = {}, text: ((Int) -> String)? = null) = filesAction {
        // Familienordner: in der Gallerie nur ansehen, nicht löschen
        val own = list.filter { it.nas?.space != SPACE_FAMILY }
        val family = own.size < list.size
        if (own.isEmpty()) {
            if (family) problem = app.getString(R.string.family_readonly)
            return@filesAction
        }
        val r = removePhotos(withContext(Dispatchers.IO) { doomed(own) }, phone, nasBin)
        val before = viewerList
        dropGone(r.done)
        val n = r.done.size
        if (n > 0) done()
        val back = if (phone.keeps) r.done else r.done.filter { it.nas != null }.map { it.copy(phone = emptyList()) }
        val said = buildList {
            when {
                r.error != null -> add(app.getString(R.string.delete_nothing_nas, errorMessage(app, r.error)))
                n == 0 -> add(app.getString(R.string.delete_nothing))
                back.isEmpty() -> add(app.resources.getQuantityString(R.plurals.deleted_forever_n, n, n))
                text != null -> add(text(n))
                r.done.all { it.photo.nas == null && it.photo.saved } -> add(app.resources.getQuantityString(R.plurals.deleted_copy_n, n, n))
                else -> add(app.resources.getQuantityString(R.plurals.deleted_n, n, n))
            }
            if (n > 0 && r.refused.isNotEmpty()) add(app.resources.getQuantityString(R.plurals.delete_refused_n, r.refused.size, r.refused.size))
            if (r.stuck > 0) add(app.resources.getQuantityString(R.plurals.delete_stuck_n, r.stuck, r.stuck))
            if (family) add(app.getString(R.string.family_readonly))
        }.joinToString(" ")
        if (back.isEmpty()) problem = said else undo = Undo(said, back, before, viewerRun)
    }

    fun takeBack(u: Undo) = filesAction {
        undo = null
        val r = undoRemoval(u.items, phone, nasBin)
        stayOnPhone(u.items.flatMap { d -> d.phone.map { it.id } })
        if (r.done > 0) {
            if (u.run == viewerRun) viewerList = u.list
            reveal = u.items.first().photo
        }
        problem = outcomeText(r, R.plurals.restored_n, R.string.restore_nothing, R.string.restore_half)
    }

    /** What the person brought back to the phone is not removed by itself again ([autoRemove]). */
    private fun stayOnPhone(ids: Collection<Long>) {
        if (ids.isNotEmpty()) prefs.stayOnPhone = prefs.stayOnPhone + ids.map { it.toString() }
    }

    /** What became of it in plain words; [nothing] = the person said no, [half] = done on the phone, but not on the NAS. */
    private fun outcomeText(r: Outcome, done: Int, nothing: Int, half: Int): String {
        val res = app.resources
        return buildList {
            if (r.done > 0) add(res.getQuantityString(done, r.done, r.done))
            if (r.half > 0) add(app.getString(half))
            else if (r.failed > 0) add(res.getQuantityString(R.plurals.trash_failed_n, r.failed, r.failed))
            // no plain "not reachable": say what the NAS answered
            r.error?.takeIf { it is ApiException }?.let { add(errorMessage(app, it)) }
            if (isEmpty()) add(app.getString(nothing))
            else if (r.refused > 0) add(res.getQuantityString(R.plurals.trash_left_n, r.refused, r.refused))
        }.joinToString(" ")
    }

    /** Fotos, für die „Nach dem Sichern vom Handy löschen“ in diesem Lauf schon dran war: nicht noch einmal fragen. */
    private val autoAsked = HashSet<Long>()

    fun autoRemove() {
        // without a trash on the phone (Android 10) nothing may go by itself: it would be gone at once
        if (!autoDelete || !loggedIn || moving > 0 || !phone.keeps) return
        viewModelScope.launch {
            val known = withContext(Dispatchers.IO) { backedUpLocal() }.filter { it.id !in autoAsked }
            if (known.isEmpty()) return@launch
            // the list may be from yesterday: ask the NAS whether it still has them, complete
            val todo = provenSaved(known).filter { autoAsked.add(it.id) }
            if (todo.isEmpty() || moving > 0) { autoAsked.removeAll(todo.mapTo(HashSet()) { it.id }); return@launch }
            filesAction {
                dropFiles(phone.remove(todo))
                remerge()
            }
        }
    }

    // ---------------------------------------------------------------- Alben

    private suspend fun reloadAlbums() {
        albums = withContext(Dispatchers.IO) { app.api()?.albums().orEmpty() }
    }

    /** Fügt Fotos einem Album hinzu; `album == null` → neues Album mit [newName]. */
    fun addToAlbum(album: Album?, newName: String, list: List<Photo>) = action {
        val ids = ids(list)
        val target = withContext(Dispatchers.IO) {
            val api = app.api() ?: return@withContext null
            val a = album ?: api.createAlbum(newName.trim())
            if (ids.isNotEmpty()) api.addToAlbum(a.id, ids, copyToFamily = a.shared)
            a
        } ?: return@action
        reloadAlbums()
        val skipped = list.size - ids.size
        problem = if (skipped > 0) {
            app.resources.getQuantityString(R.plurals.album_added_skipped, skipped, target.name, skipped)
        } else {
            app.resources.getQuantityString(R.plurals.album_added, ids.size, ids.size, target.name)
        }
    }

    fun createAlbum(name: String) = addToAlbum(null, name, emptyList())

    fun removeFromAlbum(album: Album, list: List<Photo>, done: () -> Unit) = action {
        withContext(Dispatchers.IO) { app.api()?.removeFromAlbum(album.id, ids(list)) }
        reloadAlbums()
        done()
    }

    fun renameAlbum(album: Album, name: String) = action {
        withContext(Dispatchers.IO) { app.api()?.updateAlbum(album.id, name = name.trim()) }
        reloadAlbums()
    }

    fun setAlbumShared(album: Album, shared: Boolean) = action {
        withContext(Dispatchers.IO) { app.api()?.updateAlbum(album.id, shared = shared) }
        reloadAlbums()
    }

    // ---------------------------------------------------------------- Teilen (nur Familie)

    /** Familienmitglieder mit BCC-Schlüssel; `null` = ließ sich nicht laden (oder kein verschlüsselter Speicher). */
    suspend fun persons(): List<Pair<String, String>>? = try {
        withContext(Dispatchers.IO) { storeApi().persons() }
    } catch (e: Exception) {
        null
    }

    /** Was davon in ein geteiltes Album darf (NAS-Fotos, nichts Gesperrtes, nur mit verschlüsseltem Speicher). */
    fun shareable(list: List<Photo>): List<Photo> {
        val api = app.api() as? StoreApi ?: return emptyList()
        return list.filter { p -> p.nas?.let(api::shareable) == true }
    }

    /** Partnerfreigabe mit einer Person starten (alle eigenen Fotos, auch alle neuen). */
    fun startPartner(name: String, done: (Album?) -> Unit) = action {
        val pub = persons()?.firstOrNull { it.first == name }?.second ?: return@action
        val aid = withContext(Dispatchers.IO) { storeApi().createPartner(name, pub, 0) }
        reloadAlbums()
        problem = app.getString(R.string.partner_started, name)
        done(albums.firstOrNull { it.id == aid })
        refreshAfter()
    }

    /** Neues geteiltes Album mit diesen Personen und Fotos; `done` bekommt das Album (zum Öffnen). */
    fun shareTo(people: List<Pair<String, String>>, name: String, list: List<Photo>, done: (Album?) -> Unit) = action {
        shareBusy = true
        try {
            val ids = ids(shareable(list))
            val aid = withContext(Dispatchers.IO) { storeApi().createShared(name, people, ids) }
            reloadAlbums()
            problem = app.getString(R.string.shared_done, people.joinToString(", ") { it.first })
            done(albums.firstOrNull { it.id == aid })
        } finally {
            shareBusy = false
        }
    }

    /** Personen ins geteilte Album holen (Namen aus [persons]). */
    fun addPeople(album: Album, names: List<String>) = action {
        withContext(Dispatchers.IO) {
            val api = storeApi()
            api.addPeople(album.id, api.persons().filter { it.first in names })
        }
        reloadAlbums()
    }

    /** Der Besitzer nimmt eine Person heraus. */
    fun removePerson(album: Album, name: String) = action {
        withContext(Dispatchers.IO) { storeApi().removePerson(album.id, name) }
        reloadAlbums()
        problem = app.getString(R.string.person_removed, name)
    }

    /** Darf ich diese Einträge eines geteilten Albums herausnehmen? (eigene, als Besitzer alle) */
    fun canRemoveShared(album: Album, list: List<Photo>): Boolean =
        album.mine || list.all { it.nas?.by == user }

    fun deleteAlbum(album: Album, done: () -> Unit) = action {
        withContext(Dispatchers.IO) { app.api()?.deleteAlbum(album.id) }
        reloadAlbums()
        done()
    }

    // ---------------------------------------------------------------- Aufräumen

    /** Schärfe (Laplace-Varianz) je NAS-Id; Unendlich = Messung fehlgeschlagen (zählt als „nicht unscharf“, wird nie vorgeschlagen). */
    var cleanupScores by mutableStateOf<Map<Long, Double>>(emptyMap())
        private set

    /** So viele Fotos sind noch nicht auf Unschärfe geprüft. */
    var cleanupOpen by mutableStateOf(0)
        private set

    private var cleanupJob: Job? = null

    /** NAS-Fotos, die Aufräumen betrachtet: eigene, nicht archiviert (die Zeitleiste), ohne Familienordner (dort gibt es kein Löschen). */
    fun cleanupCandidates(): List<NasMedia> =
        photos.mapNotNull { it.nas }.filter { it.space != SPACE_FAMILY && !it.archived && !Cleanup.isLocked(it) }

    /** Hinweis (kein Fehler) als Snackbar – derselbe Weg wie „3 Fotos archiviert“. */
    fun notice(text: String) { problem = text }

    /** Entfernt Schärfe-Werte dieser Fotos (Speicher und verschlüsselter Zwischenspeicher), z. B. nach dem Sperren. */
    private suspend fun dropScores(items: List<NasMedia>) {
        cleanupJob?.cancelAndJoin()   // sonst schriebe die laufende Messung die Einträge wieder zurück
        val ids = items.map { it.id }.toSet()
        val keys = items.map { Cleanup.scoreKey(it) }.toSet()
        cleanupScores = cleanupScores.filterKeys { it !in ids }
        withContext(Dispatchers.IO) {
            val cache = Cleanup.decodeScores(Vault.get(app, CLEANUP_CACHE))
            if (cache.keys.removeAll(keys)) Vault.put(app, CLEANUP_CACHE, Cleanup.encodeScores(cache))
        }
    }

    /** Gemerkte Vorschläge als NAS-Ids; WIRFT, wenn das Lesen fehlschlägt (das ist nie „nichts gemerkt“). */
    suspend fun cleanupKept(): Set<Long> {
        val api = storeApi()
        val raw = withContext(Dispatchers.IO) { Cleanup.loadKept { api.prefGet(CLEANUP_KEPT) } }
        return raw.map(StoreApi::lid).toSet()
    }

    /** „Behalten“: liest die Liste frisch, ergänzt sie und schreibt sie zurück. Bei jedem Fehler wird nichts gespeichert (null). */
    suspend fun cleanupKeep(list: List<Photo>): Set<Long>? = try {
        val api = storeApi()
        withContext(Dispatchers.IO) {
            val add = ids(list).mapNotNull { api.storeId(it) }
            // mit Versionsprüfung: ein anderes Gerät hat vielleicht gerade auch etwas behalten (wird zusammengeführt)
            var next: Set<String> = emptySet()
            api.prefUpdate(CLEANUP_KEPT) { cur ->
                val now = Cleanup.parseKept(cur)
                next = now + add
                if (next == now) null else Cleanup.keptJson(next)
            }
            next.map(StoreApi::lid).toSet()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fail(e)
        null
    }

    /** Prüft die Unschärfe der Zeitleisten-Fotos im Hintergrund (4 gleichzeitig); Ergebnisse bleiben verschlüsselt auf dem Handy. */
    fun startCleanupScoring() {
        if (cleanupJob?.isActive == true) return
        cleanupJob = viewModelScope.launch {
            val cache = withContext(Dispatchers.IO) { Cleanup.decodeScores(Vault.get(app, CLEANUP_CACHE)) }
            val scores = HashMap(cleanupScores)
            val todo = ArrayList<NasMedia>()
            for (p in cleanupCandidates()) {
                if (Cleanup.isVideo(p) || Cleanup.isScreenshot(p) || p.id in scores) continue
                val known = cache[Cleanup.scoreKey(p)]
                if (known != null) scores[p.id] = known else todo.add(p)
            }
            cleanupScores = HashMap(scores)
            cleanupOpen = todo.size
            var sinceSave = 0
            try {
                for (batch in todo.chunked(4)) {
                    val got = batch.map { p -> async { p to measureSharpness(p) } }.awaitAll()
                    for ((p, s) in got) {
                        scores[p.id] = s ?: Double.POSITIVE_INFINITY
                        if (s != null) cache[Cleanup.scoreKey(p)] = s
                    }
                    sinceSave += batch.size
                    cleanupOpen = (cleanupOpen - batch.size).coerceAtLeast(0)
                    if (sinceSave >= 24) {
                        cleanupScores = HashMap(scores)
                        if (sinceSave >= 250) { saveScores(cache); sinceSave = 0 }
                    }
                }
            } finally {
                cleanupScores = HashMap(scores)
                cleanupOpen = if (todo.all { it.id in scores }) 0 else cleanupOpen
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { saveScores(cache) }
            }
        }
    }

    private suspend fun saveScores(cache: Map<String, Double>) = withContext(Dispatchers.IO) {
        runCatching { Vault.put(app, CLEANUP_CACHE, Cleanup.encodeScores(cache)) }
    }

    /** Laplace-Varianz des 256-px-Vorschaubilds (Rechnen in Dispatchers.Default); `null` bei jedem Fehler oder nach 15 s. */
    private suspend fun measureSharpness(p: NasMedia): Double? = try {
        withTimeoutOrNull(15_000) {
            val key = ThumbKeys.key(p.id, p.mtime, 256)
            val req = coil3.request.ImageRequest.Builder(app).data(thumbUrl(p.id, ThumbKeys.size(256))).diskCacheKey(key).memoryCacheKey(key)
                .allowHardware(false).build()
            val image = (coil3.SingletonImageLoader.get(app).execute(req) as? coil3.request.SuccessResult)?.image ?: return@withTimeoutOrNull null
            withContext(Dispatchers.Default) {
                val bmp = image.toBitmap()
                val w = bmp.width
                val h = bmp.height
                val px = IntArray(w * h)
                bmp.getPixels(px, 0, w, 0, 0, w, h)
                val gray = ByteArray(w * h) { i ->
                    val c = px[i]
                    ((((c shr 16) and 0xff) * 77 + ((c shr 8) and 0xff) * 150 + (c and 0xff) * 29) shr 8).toByte()
                }
                Cleanup.sharpness(gray, w, h)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------- Papierkorb

    /** What the trash page knows about the NAS side. */
    enum class NasTrashState {
        LOADING, HERE,
        /** out of reach: only the phone's part is shown */
        AWAY,
        /** the BCC key is missing on this phone */
        LOCKED,
        /** no account */
        NONE,
    }

    class Trash(val entries: List<TrashEntry>) {
        val photos = entries.map { it.photo }
        val byKey = entries.associateBy { it.key }
    }

    /** Phone and NAS trash together; null = not open or still loading. */
    var trash by mutableStateOf<Trash?>(null)
        private set
    var trashNas by mutableStateOf(NasTrashState.LOADING)
        private set
    /** Something is being restored or deleted for good right now. */
    var trashBusy by mutableStateOf(false)
        private set
    /** "Auswählen" is on: keys of the chosen entries. null = tapping opens the picture. */
    var trashPicked by mutableStateOf<Set<String>?>(null)

    private var trashJob: Job? = null
    private var trashSync: Job? = null

    /** Contents of the locked folder (checksums), only in memory: their phone copies stay out of the trash page. null = unknown. */
    private var lockedShas: Set<String>? = null

    /** Another app has changed the phone's photos: wait until it is quiet, then look again. */
    private val phoneWatch = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { if (moving == 0) buildTrash(400) }
    }
    private var watching = false

    /** Shows at once what phone and app already know and asks the NAS for news. */
    fun openTrash() {
        if (!watching) {
            app.contentResolver.registerContentObserver(MEDIA_FILES, true, phoneWatch)
            watching = true
        }
        if (trashNas != NasTrashState.HERE) trashNas = when {
            !loggedIn -> NasTrashState.NONE
            offline -> NasTrashState.AWAY
            else -> NasTrashState.LOADING
        }
        buildTrash()
        if (!loggedIn || trashSync?.isActive == true) return
        trashSync = viewModelScope.launch {
            val now = try {
                withContext(Dispatchers.IO) {
                    app.ensureKeys()
                    val api = app.api() as? StoreApi
                    if (api == null) {
                        if (GalleryKeys.state.value == GalleryKeys.State.LOCKED) NasTrashState.LOCKED else NasTrashState.AWAY
                    } else {
                        api.trash(sync = true)
                        lockedShas = api.backupSkip()
                        NasTrashState.HERE
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ApiException && e.status == 401) { fail(e); return@launch }
                NasTrashState.AWAY
            }
            if (!watching) return@launch
            trashNas = now
            buildTrash()
        }
    }

    fun closeTrash() {
        if (!watching) return
        app.contentResolver.unregisterContentObserver(phoneWatch)
        watching = false
        trashJob?.cancel()
        trash = null
        trashPicked = null
        trashNas = NasTrashState.LOADING
    }

    private fun buildTrash(wait: Long = 0) {
        trashJob?.cancel()
        trashJob = viewModelScope.launch {
            delay(wait)
            readTrash()
        }
    }

    private suspend fun readTrash() = withContext(Dispatchers.IO) {
        val files = queryPhoneTrash(app)
        val known = app.api()?.trash(sync = false).orEmpty()
        val nas = if (trashNas == NasTrashState.HERE || trashNas == NasTrashState.LOADING) known else emptyList()
        val alive = library.items.mapNotNullTo(HashSet()) { it.sha256?.lowercase() }
        val gone = known.mapNotNullTo(HashSet()) { it.media.sha256?.lowercase() }.apply { known.forEach { addAll(it.behind) } }
        val locked = lockedShas
        // Without the list of the locked folder: leave out what was hashed once but is nowhere on the NAS (it could be locked).
        val hide: (String) -> Boolean = when {
            !loggedIn -> { _ -> false }
            locked != null -> { s -> s in locked }
            else -> { s -> s !in alive && s !in gone }
        }
        suspend fun show(sha: Map<String, String>) {
            val list = joinTrash(files, nas, sha, alive, hide)
            if (trash?.entries == list) return
            val t = Trash(list)
            withContext(Dispatchers.Main) {
                if (!watching) return@withContext
                trash = t
                trashPicked = trashPicked?.filterTo(HashSet()) { it in t.byKey }
            }
        }
        val sha = app.store.loadHashes().sha
        show(sha)
        // Photos deleted before a backup saw them have no checksum yet: only then the same photo on the NAS is recognised.
        val sizes = known.mapTo(HashSet()) { it.media.size }.apply { library.items.forEach { add(it.size) } }
        val more = checksums(files.map { it.media }, sizes, alive + gone)
        if (more.size != sha.size) show(more)
    }

    fun restoreTrash(list: List<TrashEntry>) = trashAction {
        val r = restoreEntries(list, phone, nasBin)
        stayOnPhone(list.flatMap { e -> e.phone.map { it.media.id } })
        problem = outcomeText(r, R.plurals.restored_n, R.string.restore_nothing, R.string.restore_half)
        r
    }

    /** Deletes the chosen entries for good, on the phone and in the trash of the NAS; originals on the NAS stay. */
    fun purgeTrash(list: List<TrashEntry>) = trashAction {
        val r = purgeEntries(list, phone, nasBin)
        val e = r.error
        problem = if (e is ApiException && e.status == 405) app.getString(R.string.trash_purge_needs_update)
                  else outcomeText(r, R.plurals.purged_n, R.string.delete_nothing, R.string.purge_half)
        r
    }

    private fun trashAction(block: suspend () -> Outcome) {
        if (trashBusy) return
        trashBusy = true
        filesAction {
            try {
                if (block().done > 0) trashPicked = null
                trashJob?.cancel()
                readTrash()
            } finally {
                trashBusy = false
            }
        }
    }

    // ---------------------------------------------------------------- Handy

    /**
     * Handy-Fotos, die schon auf dem NAS sind (gleiche Prüfsumme) → dürfen vom Handy weg.
     * Bewusst aufs Handy geholte Fotos („BCC Gallerie“-Ordner) bleiben.
     */
    private fun backedUpLocal(): List<LocalMedia> {
        val nasShas = library.items.mapNotNullTo(HashSet()) { it.sha256 }
        val sha = app.store.loadHashes().sha
        val stay = prefs.stayOnPhone
        return local.filter { it.folder != Handoff.DEVICE_ALBUM && sha[it.hashKey] in nasShas && it.id.toString() !in stay }
    }

    /** Those of [files] whose content is complete on the NAS right now; empty if that cannot be found out. */
    private suspend fun provenSaved(files: List<LocalMedia>): List<LocalMedia> = try {
        withContext(Dispatchers.IO) {
            val api = app.api() as? StoreApi ?: return@withContext emptyList()
            val sha = app.store.loadHashes().sha
            val proof = api.freeProof(files.mapNotNull { sha[it.hashKey] })
            freeable(files, { it in proof.known }, { it in proof.complete }, emptySet(), null, System.currentTimeMillis()) { sha[it.hashKey] }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    // ---------------------------------------------------------------- Speicher freigeben

    /** Zustand des Bildschirms „Speicher freigeben“ (`null` = nicht geöffnet). */
    var freeState by mutableStateOf<FreeState?>(null)
        private set

    sealed interface FreeState {
        data object Loading : FreeState
        /** Alle Kandidaten ohne Altersgrenze (die Grenze setzt der Bildschirm), neueste zuerst. */
        class Ready(val items: List<LocalMedia>) : FreeState
        class Failed(val message: String) : FreeState
    }

    /**
     * Sucht Handy-Fotos, die nachweislich vollständig auf dem NAS liegen ([StoreApi.freeProof]). Nur Fotos mit schon
     * berechneter Prüfsumme (die Sicherung rechnet sie); „BCC Gallerie“-Ordner (bewusst aufs Handy geholt) bleibt außen vor.
     */
    fun loadFreeable() {
        freeState = FreeState.Loading
        freeJob?.cancel()
        freeJob = viewModelScope.launch {
            freeState = try {
                val list = withContext(Dispatchers.IO) {
                    val api = app.api() as? StoreApi ?: throw IllegalArgumentException(app.getString(R.string.free_up_needs_store))
                    val media = queryLocalMedia(app).filter { it.folder != Handoff.DEVICE_ALBUM }
                    val sha = app.store.loadHashes().sha
                    val proof = api.freeProof(media.mapNotNull { sha[it.hashKey] })
                    freeable(media, { it in proof.known }, { it in proof.complete }, proof.favorites, null, System.currentTimeMillis()) { sha[it.hashKey] }
                }
                FreeState.Ready(list.sortedByDescending { de.bcc.fotos.data.ageReference(it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FreeState.Failed(errorMessage(app, e))
            }
        }
    }

    private var freeJob: Job? = null

    fun closeFreeable() { freeJob?.cancel(); freeState = null }

    /** "Speicher freigeben" is deleting right now. */
    var freeing by mutableStateOf(false)
        private set

    /**
     * Takes [chosen] off the phone, with "Rückgängig". The proof is computed afresh right before: only what still passes goes.
     * [done] is called if something was deleted.
     */
    fun freeUp(chosen: List<LocalMedia>, done: () -> Unit) {
        if (freeing || chosen.isEmpty()) return
        freeing = true
        filesAction {
            var gone = emptySet<Long>()
            try {
                val ok = recheckFreeable(chosen) ?: return@filesAction
                if (ok.isNotEmpty()) gone = phone.remove(ok)
                val n = gone.size
                dropFiles(gone)
                remerge()
                val res = app.resources
                val changed = chosen.size - ok.size
                val text = buildList {
                    if (n > 0) add(res.getQuantityString(R.plurals.free_up_done_n, n, n))
                    else if (ok.isNotEmpty()) add(app.getString(R.string.delete_nothing))
                    if (changed > 0) add(res.getQuantityString(R.plurals.free_up_changed, changed, changed))
                }.joinToString(" ")
                if (n > 0 && phone.keeps) undo = Undo(text, ok.filter { it.id in gone }.map { Doomed(it.toPhoto().copy(saved = true), null, listOf(it)) })
                else problem = text
            } finally {
                freeing = false
                val shown = freeState
                if (gone.isNotEmpty() && shown is FreeState.Ready) freeState = FreeState.Ready(shown.items.filter { it.id !in gone })
                else if (shown != null) loadFreeable()
                if (gone.isNotEmpty()) done()
            }
        }
    }

    /**
     * Unmittelbar vor dem Löschen: der Beweis wird für [chosen] neu berechnet (inzwischen gelöscht, als Favorit markiert,
     * in den gesperrten Ordner verschoben …). Gibt nur die zurück, die ihn noch bestehen; null = ließ sich nicht prüfen.
     */
    private suspend fun recheckFreeable(chosen: List<LocalMedia>): List<LocalMedia>? = try {
        withContext(Dispatchers.IO) {
            val api = app.api() as? StoreApi ?: throw IllegalArgumentException(app.getString(R.string.free_up_needs_store))
            val sha = app.store.loadHashes().sha
            val proof = api.freeProof(chosen.mapNotNull { sha[it.hashKey] })
            freeable(chosen, { it in proof.known }, { it in proof.complete }, proof.favorites, null, System.currentTimeMillis()) { sha[it.hashKey] }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        problem = errorMessage(app, e)
        null
    }

    /** Handy-Fotos, die (noch) nicht auf dem NAS sind – ohne die bewusst vom NAS verschobenen. */
    suspend fun notBackedUp(): Int = withContext(Dispatchers.IO) {
        val nasShas = library.items.mapNotNullTo(HashSet()) { it.sha256 }
        val sha = app.store.loadHashes().sha
        val skip = prefs.noBackup
        local.count { m -> sha[m.hashKey].let { it == null || (it !in nasShas && it !in skip) } }
    }

    fun updateAutoDelete(enabled: Boolean) {
        prefs.autoDelete = enabled
        autoDelete = enabled
    }

    /**
     * Holt NAS-Fotos aufs Handy und legt sie danach auf dem NAS in den Papierkorb.
     * Gelöscht wird nur, was vorher sicher auf dem Handy angekommen ist (oder dort schon lag).
     */
    fun moveToDevice(list: List<Photo>, done: () -> Unit) = action {
        val nas = list.filter { it.nas != null && it.nas.space != SPACE_FAMILY }
        if (nas.size < list.count { it.nas != null }) problem = app.getString(R.string.family_readonly)
        val onPhone = withContext(Dispatchers.IO) { phoneCopies(nas.mapNotNull { it.nas }) }
        val moved = ArrayList<NasMedia>()
        var error: Exception? = null
        for (p in nas) {
            val n = p.nas ?: continue
            try {
                if (n.sha256 == null || n.sha256.lowercase() !in onPhone) Handoff.saveToDevice(app, p)
                moved += n
            } catch (e: Exception) {
                error = e
                break
            }
        }
        if (moved.isNotEmpty()) {
            prefs.noBackup = prefs.noBackup + moved.mapNotNull { it.sha256 }
            withContext(Dispatchers.IO) {
                app.api()?.delete(moved)
                updateItems(moved.map { it.id }) { null }
            }
            viewerList = viewerList.filter { v -> moved.none { it.id == v.nas?.id } }
            problem = app.resources.getQuantityString(R.plurals.moved_n, moved.size, moved.size)
        }
        done()
        error?.let { throw it }
        refreshAfter()
    }

    /** Bytes, auf die das Rezept wirkt: bei einer bearbeiteten Fassung das Original, sonst das Foto selbst. */
    suspend fun editSource(photo: Photo): ByteArray = withContext(Dispatchers.IO) {
        val nas = photo.nas
        // liegt dasselbe Foto auch auf dem Handy (gleiche Prüfsumme), kommt es von dort: schneller und auch ohne Netz
        photo.local?.takeIf { nas == null || !nas.canRevert }?.let { l ->
            runCatching { app.contentResolver.openInputStream(l.uri)?.use { it.readBytes() } }.getOrNull()?.let { return@withContext it }
        }
        val id = if (nas != null && nas.canRevert) nas.orig!! else nas?.id
        if (id == null) return@withContext app.contentResolver.openInputStream(Handoff.uriFor(app, photo))!!.use { it.readBytes() }
        val api = app.api() ?: throw java.io.IOException("nicht angemeldet")
        java.io.ByteArrayOutputStream().also { api.download(id, it) }.toByteArray()
    }

    /** Eigener Editor: Fassung speichern (Ersetzen oder Kopie, wie auf der Website). true = gespeichert. */
    suspend fun saveEdit(photo: Photo, recipe: Recipe, src: ByteArray, replace: Boolean, onAi: (de.bcc.fotos.editor.AiState) -> Unit = {}): Boolean = try {
        val jpeg = exportJpeg(app, src, recipe, app.models(), onAi)
        val nas = photo.nas
        // aufs NAS; ohne Netz (oder bei einem reinen Handy-Foto) als Kopie aufs Handy – die Sicherung lädt sie später hoch
        val onNas = nas != null && try {
            val api = storeApi()
            withContext(Dispatchers.IO) { api.saveEdit(nas, jpeg, recipe.toJson(), replace) }
            true
        } catch (e: java.io.IOException) {
            if (e is E2eException && e.code != 0) throw e
            if (e is E2eException && GalleryKeys.state.value != GalleryKeys.State.READY) throw e
            false
        }
        if (onNas) problem = app.getString(R.string.edit_saved)
        else {
            Handoff.saveJpeg(app, photo.name, jpeg, photo.nas?.taken ?: photo.time)
            problem = if (nas == null) app.getString(R.string.edit_saved_phone) else "Ohne Netz: als Kopie auf dem Handy gespeichert. Die Sicherung bringt sie später aufs NAS."
        }
        refreshAfter()
        true
    } catch (e: Exception) {
        fail(e)
        false
    } catch (e: OutOfMemoryError) {
        problem = "Zu wenig Speicher für dieses große Foto. Andere Apps schließen und nochmal versuchen."
        false
    }

    /** Video speichern: Fortschritt 0..1 (null = läuft nicht). */
    var videoProgress by mutableStateOf<Float?>(null)
        private set
    private var videoJob: Job? = null

    /** Video-Editor: bearbeitetes Video rechnen und speichern (Ersetzen oder Kopie). `done(true)` = gespeichert. */
    fun saveVideoEdit(photo: Photo, r: de.bcc.fotos.editor.VideoRecipe, replace: Boolean, done: (Boolean) -> Unit) {
        if (videoJob?.isActive == true) return
        videoJob = viewModelScope.launch {
            videoProgress = 0f
            var file: java.io.File? = null
            val ok = try {
                val nas = photo.nas ?: throw IllegalArgumentException("Nur Videos auf dem NAS.")
                val api = storeApi()
                val src = withContext(Dispatchers.IO) { api.videoSource(nas) }
                val f = de.bcc.fotos.editor.exportVideo(app, app.authed, src.url, src.w, src.h, r) { videoProgress = it * 0.9f }
                file = f
                val (w, h) = de.bcc.fotos.editor.videoOut(r, src.w, src.h)
                val job = coroutineContext[Job]
                // NonCancellable: "Abbrechen" stops the upload between chunks (stop); once it is up, the rest runs to the end
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    val dur = de.bcc.fotos.editor.videoDuration(r, src.dur)
                    val frame = de.bcc.fotos.e2e.Still.picture(1024) { it.setDataSource(f.path) }
                    val thumbs = frame?.let { de.bcc.fotos.e2e.AndroidThumbs.jpegs(it) } ?: emptyMap()
                    videoProgress = 0.9f
                    api.saveVideoEdit(nas, f, r.toJson(), replace, w, h, dur, thumbs,
                        progress = { videoProgress = 0.9f + it * 0.1f }, stop = { job?.isActive == false })
                }
                problem = app.getString(R.string.edit_saved)
                refreshAfter()
                true
            } catch (e: CancellationException) {
                problem = "Abgebrochen."
                false
            } catch (e: de.bcc.fotos.editor.VideoEditException) {
                problem = e.message
                false
            } catch (e: Exception) {
                fail(e)
                false
            } finally {
                file?.delete()
                videoProgress = null
            }
            done(ok)
        }
    }

    fun cancelVideoSave() { videoJob?.cancel() }

    suspend fun videoSource(photo: Photo): StoreApi.VideoSource {
        val nas = photo.nas ?: throw IllegalArgumentException("Nur Videos auf dem NAS.")
        val api = storeApi()
        return withContext(Dispatchers.IO) { api.videoSource(nas) }
    }

    /** Standbild: Bild bei `tSec` (Quellzeit) nach Rezept gedreht/zugeschnitten als neues Foto. true = gespeichert. */
    suspend fun saveFrame(photo: Photo, r: de.bcc.fotos.editor.VideoRecipe, tSec: Double): Boolean = try {
        val nas = photo.nas ?: throw IllegalArgumentException("Nur Videos auf dem NAS.")
        val api = storeApi()
        withContext(Dispatchers.IO) {
            val b = api.videoFrame(nas, tSec) ?: throw de.bcc.fotos.editor.VideoEditException(de.bcc.fotos.editor.VIDEO_NOPE)
            val jpeg = de.bcc.fotos.editor.jpegOf(de.bcc.fotos.editor.applyToFrame(b, r))
            api.saveFrame(nas, jpeg, nas.taken?.let { it + tSec.toLong() })
        }
        problem = "Standbild gespeichert."
        refreshAfter()
        true
    } catch (e: de.bcc.fotos.editor.VideoEditException) {
        problem = e.message
        false
    } catch (e: Exception) {
        fail(e)
        false
    }

    /** Gemerkte Bearbeitung auf mehrere Fotos legen: eigenes Zuschneiden und Markieren bleiben, nacheinander gespeichert. */
    fun pasteEdits(list: List<Photo>, clip: Recipe, replace: Boolean, done: () -> Unit) {
        viewModelScope.launch {
            val api = try { storeApi() } catch (e: Exception) { fail(e); return@launch }
            var ok = 0
            val bad = ArrayList<String>()
            for ((i, p) in list.withIndex()) {
                pasteStep = "Bearbeitung einfügen … ${i + 1} von ${list.size}"
                try {
                    val nas = p.nas ?: throw IllegalArgumentException("Nur Fotos auf dem NAS.")
                    val start = nas.takeIf { it.canRevert }?.edit
                        ?.let { runCatching { Recipe.parse(org.json.JSONObject(it)) }.getOrNull() } ?: Recipe()
                    val r = de.bcc.fotos.editor.pasteRecipe(start, clip)
                    val jpeg = exportJpeg(app, editSource(p), r, app.models())
                    withContext(Dispatchers.IO) { api.saveEdit(nas, jpeg, r.toJson(), replace) }
                    ok++
                } catch (e: Exception) {
                    bad += p.name
                } catch (e: OutOfMemoryError) {
                    bad += p.name
                }
            }
            pasteStep = null
            problem = "$ok von ${list.size} gespeichert" +
                (if (bad.isEmpty()) "" else ". Nicht: " + bad.take(3).joinToString(", ") + (if (bad.size > 3) " …" else ""))
            done()
            refreshAfter()
        }
    }

    /** Bytes des Fotos, wie es zu sehen ist (bei einer Fassung die Fassung selbst). */
    suspend fun photoBytes(photo: Photo): ByteArray = withContext(Dispatchers.IO) {
        val id = photo.nas?.id ?: return@withContext app.contentResolver.openInputStream(Handoff.uriFor(app, photo))!!.use { it.readBytes() }
        val api = app.api() ?: throw java.io.IOException("nicht angemeldet")
        java.io.ByteArrayOutputStream().also { api.download(id, it) }.toByteArray()
    }

    /** Collage als neues Foto (jetzt aufgenommen) in den eigenen Raum. true = gespeichert. */
    suspend fun saveCollage(jpeg: ByteArray): Boolean = try {
        val now = java.util.Date()
        withContext(Dispatchers.IO) { storeApi().uploadNew(de.bcc.fotos.editor.collageName(now), jpeg, now.time / 1000) }
        problem = app.getString(R.string.collage_saved)
        refreshAfter()
        true
    } catch (e: Exception) {
        fail(e)
        false
    }

    /** Original wieder zeigen, die Fassung in den Papierkorb. */
    fun revertEdit(photo: Photo, done: () -> Unit) = action {
        val nas = photo.nas ?: return@action
        withContext(Dispatchers.IO) { storeApi().revertEdit(nas) }
        done()
        refreshAfter()
    }

    /** Hat die Bearbeiten-App die Kopie geändert, kommt sie als neues Foto (Aufnahmemonat) in die Gallerie. */
    fun finishEdit() {
        val edit = Handoff.pendingEdit ?: return
        if (!edit.file.isFile || (edit.file.lastModified() == edit.modified && edit.file.length() == edit.size)) return
        Handoff.pendingEdit = null
        action {
            val onNas = withContext(Dispatchers.IO) {
                val f = edit.file
                val api = app.api()
                if (api == null) {
                    Handoff.saveEdited(app, edit)
                    f.parentFile?.deleteRecursively()
                    return@withContext false
                }
                val md = java.security.MessageDigest.getInstance("SHA-256")
                f.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                    }
                }
                val sha = md.digest().joinToString("") { "%02x".format(it) }
                val t = java.time.Instant.ofEpochSecond(edit.photo.time).atZone(java.time.ZoneId.systemDefault())
                val up = try {
                    api.upload(
                        dir = de.bcc.fotos.data.uploadDir(t.year, t.monthValue),
                        name = Handoff.editedName(edit.photo.name),
                        mtime = edit.photo.time,
                        sha256 = sha,
                        size = f.length(),
                        conflict = "rename",
                    ) { f.inputStream() }
                    true
                } catch (e: IOException) {
                    Handoff.saveEdited(app, edit)
                    false
                }
                f.parentFile?.deleteRecursively()
                up
            }
            problem = app.getString(if (onNas) R.string.edit_saved else R.string.edit_saved_phone)
            refreshAfter()
        }
    }

    /** Folders of the phone these photos can be moved to. */
    fun foldersFor(list: List<Photo>) = targetFolders(local, list.mapNotNull { it.onPhone })

    /** Moves the files of these photos into another folder of the phone ([path] = "Pictures/Urlaub/"). */
    fun moveToFolder(list: List<Photo>, path: String, done: () -> Unit) = filesAction {
        val gone = phone.move(list.mapNotNull { it.onPhone }.distinctBy { it.id }, path)
        val name = path.trimEnd('/').substringAfterLast('/')
        problem = if (gone.isEmpty()) app.getString(R.string.folder_moved_none) else {
            done()
            app.resources.getQuantityString(R.plurals.folder_moved_n, gone.size, gone.size, name)
        }
    }

    /** [which] = flags of the WallpaperManager. */
    fun setWallpaper(photo: Photo, which: Int) = action {
        pasteStep = app.getString(R.string.preparing)
        problem = try {
            Handoff.wallpaper(app, photo, which)
            app.getString(R.string.wallpaper_done)
        } catch (e: IOException) {
            app.getString(if (photo.nas != null && offline) R.string.offline else R.string.wallpaper_failed)
        } finally {
            pasteStep = null
        }
    }

    // ---------------------------------------------------------------- Ansehen für andere Apps

    /** The picture another app wants to show (page "extern"). */
    var extern by mutableStateOf<Photo?>(null)
        private set
    /** It cannot be opened. */
    var externBroken by mutableStateOf(false)
        private set
    /** What can be swiped through: first only the picture, soon all others of its folder on the phone. */
    var externList by mutableStateOf<List<Photo>>(emptyList())
        private set
    private var externJob: Job? = null
    private var externFrom: (() -> List<Photo>)? = null

    /** The picture lies in the phone's own library: the other photos and the NAS belong to it. */
    val externOwn: Boolean get() = extern?.local?.let { it.link == null } == true

    fun openExtern(intent: Intent) {
        if (externJob != null) return
        externJob = viewModelScope.launch {
            val media = withContext(Dispatchers.IO) { Extern.read(app, intent.data, intent.type) }
            if (media == null) { externBroken = true; return@launch }
            extern = media.toPhoto()
            externList = listOf(media.toPhoto())
            if (externOwn) refresh()
        }
    }

    /** The timeline is there or has changed: take the photos of the same folder from it, so that both copies of a photo are known. */
    fun followExtern() {
        if (!externOwn) return
        val file = extern?.local ?: return
        val from = externFrom ?: listOf(
            { photos.filter { it.onPhone?.path == file.path } },
            // archived, or the same picture lies in two folders: then the folder as it is on the phone
            { folders.firstOrNull { it.first == file.folder }?.second.orEmpty() },
        ).firstOrNull { list -> list().any { it.onPhone?.id == file.id } }?.also { externFrom = it } ?: return
        externList = from()
    }

    fun saveToDevice(photo: Photo) = action {
        Handoff.saveToDevice(app, photo)
        problem = app.getString(R.string.saved_to_device)
        refreshAfter()
    }

    /** Fotos eines Albums; `null` = Favoriten. */
    suspend fun albumPhotos(album: Album?): List<Photo> {
        if (album == null) return photos.filter { it.nas?.favorite == true }
        return try {
            if (album.people) return withContext(Dispatchers.IO) { storeApi().sharedMedia(album.id).map { it.toPhoto() } }
            val ids = withContext(Dispatchers.IO) { app.api()?.albumItems(album.id).orEmpty().toHashSet() }
            withEdits(library.items).filter { it.id in ids }.map { it.toPhoto() }.sortedByDescending { it.time }
        } catch (e: Exception) {
            fail(e)
            emptyList()
        }
    }

    fun updateBackup(enabled: Boolean) {
        prefs.backupEnabled = enabled
        backupEnabled = enabled
        Backup.schedule(app, prefs)
        if (enabled) Backup.runNow(app, prefs)
    }

    fun updateWifiOnly(enabled: Boolean) {
        prefs.wifiOnly = enabled
        wifiOnly = enabled
        Backup.schedule(app, prefs)
    }

    fun backupNow() = Backup.runNow(app, prefs)

    /** Knopf „Jetzt sichern“: startet sofort neu (außer es läuft gerade eine). */
    fun backupNowManual() {
        viewModelScope.launch(Dispatchers.IO) { Backup.runNow(app, prefs, manual = true) }
    }

    // ---------------------------------------------------------------- gesperrter Ordner
    /**
     * Der offene gesperrte Ordner – der EINZIGE Ort seines Schlüssels (nur im Speicher, nie gespeichert). [lock]
     * überschreibt ihn; 60 s, nachdem die App in den Hintergrund ging, passiert das von selbst ([onAppStop]).
     */
    private var lockedSession: LockedSession? = null
    private var forgetJob: Job? = null
    private var stoppedAt = 0L

    /** Vorschaubilder des gesperrten Ordners: nur hier im Speicher (nie im Coil- oder Platten-Cache), beim Sperren weg. */
    private val lockedThumbs = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** null = noch nicht nachgesehen. */
    var lockedState by mutableStateOf<LockedApi.State?>(null)
        private set
    var lockedOpen by mutableStateOf(false)
        private set
    var lockedPhotos by mutableStateOf<List<Photo>>(emptyList())
        private set
    var lockedDevices by mutableStateOf<List<LockedDeviceInfo>>(emptyList())
        private set
    var lockedHasRecovery by mutableStateOf(false)
        private set
    /** Die Notfallkopie gehört noch zu dem Code, der vor dem neuen galt. */
    var lockedOldCode by mutableStateOf(false)
        private set
    /** Es liegt nichts im Ordner: Er darf neu eingerichtet werden. */
    var lockedEmpty by mutableStateOf(false)
        private set
    var lockedBusy by mutableStateOf(false)
        private set
    /** Prüfzeichen des Geräteschlüssels dieses Handys (zum Vergleichen beim Freigeben); null = keiner. */
    var lockedFingerprint by mutableStateOf<String?>(null)
        private set

    val lockedDeviceId: String get() = Vault.deviceId(app)

    private fun storeApi(): StoreApi = app.api() as? StoreApi ?: throw E2eException(0, app.getString(R.string.locked_needs_store))

    /** [failed] zeigt eine Meldung dort, wo die Person gerade hinschaut: Ein offenes Fenster verdeckt die Leiste unten. */
    private fun lockedAction(failed: ((String) -> Unit)? = null, block: suspend () -> Unit) {
        val say = failed ?: { problem = it }
        viewModelScope.launch {
            lockedBusy = true
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: LockedCancelled) {
                // Abfrage abgebrochen: nichts zu melden
            } catch (e: LockedInvalidated) {
                LockedDevice.reset(app)        // die Gerätedaten taugen nicht mehr: neu anmelden
                lock()
                say(e.message ?: app.getString(R.string.error_generic))
                runCatching { loadLockedInfo() }
            } catch (e: E2eException) {
                if (e.code == 401) signOutLocally() else say(e.message ?: app.getString(R.string.error_generic))
            } catch (e: Exception) {
                val before = problem
                fail(e)
                if (failed != null) { problem = before; failed(errorMessage(app, e)) }
            } finally {
                lockedBusy = false
            }
        }
    }

    /** Stand beim Server; vorgemerkte Gerätedaten, die er schon kennt, werden übernommen (App mitten drin beendet). */
    private suspend fun loadLockedInfo(): LockedInfo {
        val api = storeApi().lockedApi()
        val info = withContext(Dispatchers.IO) { api.info() }
        if (!LockedDevice.hasKey(app)) {
            LockedDevice.staged(app)?.let { (id, pub) -> if (info.devices.any { it.id == id && it.pub == pub }) LockedDevice.commit(app, api.me) }
        }
        lockedState = api.state(info, LockedDevice.local(app, api.me))
        lockedFingerprint = (LockedDevice.local(app, api.me) ?: LockedDevice.staged(app))?.second?.let(LockedApi::fingerprint)
        lockedDevices = info.devices
        lockedHasRecovery = info.rcWrap != null
        lockedOldCode = info.rcKdf != null
        lockedEmpty = info.empty
        return info
    }

    /** [asked] = auf Knopfdruck: Dann gibt es auch eine Antwort, wenn sich nichts geändert hat. */
    fun lockedCheck(asked: Boolean = false) = lockedAction {
        loadLockedInfo()
        if (asked && lockedState == LockedApi.State.PENDING) problem = app.getString(R.string.locked_still_pending)
    }

    /** Öffnet mit dem Raumschlüssel: liest den Ordner (locked=1) nur in den Speicher. */
    private suspend fun open(sk: SpaceKey) {
        lock()
        val s = LockedSession(sk)
        lockedSession = s
        try {
            withContext(Dispatchers.IO) { storeApi().syncLocked(s) }
        } catch (e: Exception) {
            lock()
            throw e
        }
        if (lockedSession === s) {
            lockedPhotos = storeApi().lockedPhotos(s)
            lockedOpen = true
        }
    }

    /** Erstes Gerät: Geräteschlüssel (Fingerabdruck/PIN), Ordner anlegen, gleich öffnen. [anew] = den leeren alten ersetzen. */
    fun lockedSetup(activity: ComponentActivity, anew: Boolean = false) = lockedAction {
        val api = storeApi().lockedApi()
        val pub = LockedDevice.create(activity, api.me)
        val sk = try {
            withContext(Dispatchers.IO) { api.setup(NewLockedDevice(lockedDeviceId, pub), Vault.deviceName(), anew) }
        } catch (e: E2eException) {
            LockedDevice.dropStaged(app)       // der Server hat abgelehnt (ohne Antwort bleibt es vorgemerkt)
            runCatching { loadLockedInfo() }
            throw e
        }
        LockedDevice.commit(app, api.me)
        open(sk)
        loadLockedInfo()
    }

    /** Weiteres Gerät: anmelden und auf die Freigabe warten. */
    fun lockedRegister(activity: ComponentActivity) = lockedAction {
        val api = storeApi().lockedApi()
        val pub = LockedDevice.create(activity, api.me)
        try {
            withContext(Dispatchers.IO) { api.register(NewLockedDevice(lockedDeviceId, pub), Vault.deviceName()) }
        } catch (e: E2eException) {
            LockedDevice.dropStaged(app)
            runCatching { loadLockedInfo() }
            throw e
        }
        LockedDevice.commit(app, api.me)
        loadLockedInfo()
    }

    /** Fingerabdruck/PIN -> Geräteschlüssel -> Raumschlüssel. */
    fun lockedUnlock(activity: ComponentActivity) = lockedAction { unlockNow(activity) }

    private suspend fun unlockNow(activity: ComponentActivity) {
        val info = loadLockedInfo()
        if (lockedState != LockedApi.State.READY) throw E2eException(0, app.getString(R.string.locked_not_setup))
        val id = LockedDevice.local(app, storeApi().lockedApi().me)?.first ?: throw E2eException(0, app.getString(R.string.locked_not_setup))
        val priv = LockedDevice.unlock(activity)
        open(storeApi().lockedApi().open(info, id, priv))
    }

    /** Mit dem Wiederherstellungs-Code öffnen; dieses Handy wird dabei angemeldet und gleich freigegeben. */
    fun lockedRecover(activity: ComponentActivity, code: String, failed: (String) -> Unit, done: () -> Unit) = lockedAction(failed) {
        val api = storeApi().lockedApi()
        val info = loadLockedInfo()
        val sk = try {
            withContext(Dispatchers.IO) {
                api.unlockWithRecovery(info, code, { NewLockedDevice(lockedDeviceId, LockedDevice.create(activity, api.me)) }, Vault.deviceName())
            }
        } catch (e: E2eException) {
            LockedDevice.dropStaged(app)
            throw e
        }
        LockedDevice.commit(app, api.me)
        open(sk)
        loadLockedInfo()
        done()
    }

    fun lockedSaveRecovery(code: String, failed: (String) -> Unit, done: () -> Unit) = lockedAction(failed) {
        val s = lockedSession ?: throw E2eException(0, app.getString(R.string.locked_not_setup))
        withContext(Dispatchers.IO) { storeApi().lockedApi().saveRecovery(s.key, code) }
        done()
        loadLockedInfo()
    }

    /** [pub] = der Schlüssel, dessen Prüfzeichen die Person gerade verglichen hat. */
    fun lockedApprove(id: String, pub: String) = lockedAction {
        val s = lockedSession ?: return@lockedAction
        withContext(Dispatchers.IO) { storeApi().lockedApi().approve(s.key, id, pub) }
        loadLockedInfo()
    }

    fun lockedRemove(id: String) = lockedAction {
        // frischer Stand: nie das letzte freigegebene Gerät ohne Notfallkopie entfernen (Fotos wären verloren)
        val info = loadLockedInfo()
        if (lockedRemoveBlocked(info.devices, id, info.rcWrap != null)) {
            problem = app.getString(R.string.locked_remove_last, info.devices.firstOrNull { it.id == id }?.name.orEmpty())
            return@lockedAction
        }
        withContext(Dispatchers.IO) { storeApi().lockedApi().remove(id) }
        if (id == lockedDeviceId) {
            LockedDevice.reset(app)
            lock()
        }
        loadLockedInfo()
    }

    /** Sperrt sofort: Schlüssel, Einträge und Vorschaubilder werden vergessen. */
    fun lock() {
        forgetJob?.cancel()
        forgetJob = null
        lockedSession?.close()
        lockedSession = null
        lockedThumbs.evictAll()
        lockedOpen = false
        lockedPhotos = emptyList()
    }

    /** MainActivity.onStop: nach 60 s im Hintergrund sperren. */
    fun onAppStop() {
        if (lockedSession == null) return
        stoppedAt = SystemClock.elapsedRealtime()
        forgetJob?.cancel()
        forgetJob = viewModelScope.launch {
            delay(LOCK_AFTER_MS)
            lock()
        }
    }

    /** MainActivity.onStart: Timer aus – war die App länger weg (Timer eingefroren), jetzt sperren. */
    fun onAppStart() {
        forgetJob?.cancel()
        forgetJob = null
        if (lockedSession != null && stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt >= LOCK_AFTER_MS) lock()
        stoppedAt = 0
    }

    override fun onCleared() {
        lock()
        closeTrash()
        super.onCleared()
    }

    /**
     * Copies on this phone of photos that were just locked. [sure]: their locked copy on the NAS was read back and is
     * complete, so the file may go for good and lies in no trash. [unsure]: that could not be checked.
     */
    class LockedTwins(val sure: List<LocalMedia>, val unsure: List<LocalMedia>)
    /** The page asks whether they should go from the phone. */
    var lockedTwins by mutableStateOf<LockedTwins?>(null)

    /** Eigene NAS-Fotos in den gesperrten Ordner (ist er zu, wird erst entsperrt und danach wieder gesperrt). */
    fun moveToLocked(activity: ComponentActivity, list: List<Photo>, done: () -> Unit) = lockedAction {
        val own = list.filter { it.nas != null && it.nas.space != SPACE_FAMILY }
        if (own.size < list.size) problem = app.getString(R.string.locked_own_only)
        if (own.isEmpty()) return@lockedAction
        val opened = lockedSession == null
        if (opened) unlockNow(activity)
        val s = lockedSession ?: return@lockedAction
        try {
            val nas = own.mapNotNull { it.nas }
            // an edited photo with its hidden original and older versions, also those in the trash
            val all = withContext(Dispatchers.IO) { storeApi().wholePhotos(nas) }
            val copies = withContext(Dispatchers.IO) { phoneCopies(all) }
            val ids = nas.map { it.id }
            dropScores(all)
            withContext(Dispatchers.IO) {
                storeApi().moveToLocked(s, ids)
                updateItems(all.map { it.id }) { null }
                // Entschlüsselte Vorschaubilder/Kopien dieser Fotos dürfen nicht im Coil-Cache oder als Datei bleiben
                ThumbCache.forget(app, all.map { it.id to it.mtime })
            }
            lockedShas = lockedShas?.plus(all.mapNotNull { it.sha256?.lowercase() })
            remerge()
            viewerList = viewerList.filter { v -> own.none { it.key == v.key } }
            lockedPhotos = storeApi().lockedPhotos(s)
            done()
            problem = app.resources.getQuantityString(R.plurals.locked_moved_n, ids.size, ids.size)
            if (copies.isNotEmpty()) lockedTwins = checkLocked(s, all, copies)
        } finally {
            if (opened) lock()
        }
        refreshAfter()
    }

    /** Reads the locked copies back from the NAS and compares them with the files as they are on the phone right now. */
    private suspend fun checkLocked(s: LockedSession, nas: List<NasMedia>, copies: Map<String, List<LocalMedia>>): LockedTwins {
        pasteStep = app.getString(R.string.locked_checking)
        try {
            val sure = withContext(Dispatchers.IO) {
                val api = storeApi()
                var left = if (de.bcc.fotos.ui.metered(app)) CHECK_METERED else Long.MAX_VALUE
                val out = ArrayList<LocalMedia>()
                for (m in nas.distinctBy { it.sha256?.lowercase() }) {
                    val files = m.sha256?.lowercase()?.let { copies[it] } ?: continue
                    left -= m.size
                    if (left < 0) continue
                    val same = { sha: String? -> sha.equals(m.sha256, ignoreCase = true) }
                    val fresh = files.filter { same(Backup.sha256(app, it)) || same(FilePlace.oldSha(app, it)) }
                    val id = api.storeId(m.id)
                    if (fresh.isNotEmpty() && id != null && !s.closed && runCatching { api.lockedIntact(s, id, m.sha256, m.size) }.getOrDefault(false)) out += fresh
                }
                out
            }
            val ids = sure.mapTo(HashSet()) { it.id }
            return LockedTwins(sure, copies.values.flatten().filter { it.id !in ids })
        } finally {
            pasteStep = null
        }
    }

    /** Takes the open copies of locked photos off the phone: checked ones for good, the others into the phone's trash. */
    fun removeLockedTwins(t: LockedTwins) = filesAction {
        lockedTwins = null
        val gone = if (t.sure.isEmpty()) emptySet() else phone.erase(t.sure)
        // without a trash on the phone an unchecked copy would be lost: it stays
        val away = if (t.unsure.isEmpty() || !phone.keeps) emptySet() else phone.remove(t.unsure)
        withContext(Dispatchers.IO) { app.store.dropHashes(t.sure.filter { it.id in gone }.mapTo(HashSet()) { it.hashKey }) }
        dropFiles(gone + away)
        remerge()
        val left = t.sure.size + t.unsure.size - gone.size - away.size
        problem = if (left == 0) app.getString(R.string.locked_phone_gone) else app.resources.getQuantityString(R.plurals.locked_phone_left_n, left, left)
    }

    /** Zurück in die Zeitleiste (Galerie/JJJJ/MM). */
    fun moveFromLocked(list: List<Photo>, done: () -> Unit) = lockedAction {
        val s = lockedSession ?: return@lockedAction
        withContext(Dispatchers.IO) { storeApi().moveFromLocked(s, list.map { it.key }) }
        list.forEach { p -> listOf(256, 1024).forEach { lockedThumbs.remove("${p.key}:$it") } }
        lockedPhotos = storeApi().lockedPhotos(s)
        done()
        problem = app.resources.getQuantityString(R.plurals.locked_out_n, list.size, list.size)
        refreshAfter()
    }

    /** Entschlüsseltes Vorschaubild eines gesperrten Fotos (nur im Speicher). */
    suspend fun lockedThumb(p: Photo, size: Int): Bitmap? {
        val key = "${p.key}:$size"
        lockedThumbs.get(key)?.let { return it }
        val s = lockedSession ?: return null
        val bmp = withContext(Dispatchers.IO) {
            val n = storeApi().lockedNode(s, p.key) ?: return@withContext null
            val bytes = runCatching { storeApi().lockedThumb(n, size) }.getOrNull() ?: return@withContext null
            try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } finally { bytes.fill(0) }
        } ?: return null
        if (lockedSession === s && !s.closed) lockedThumbs.put(key, bmp)
        return bmp
    }

    /** Das ganze Foto (verkleinert auf höchstens [max] Pixel), nur im Speicher; Videos: null. */
    suspend fun lockedImage(p: Photo, max: Int = 2560): Bitmap? {
        if (p.video) return null
        val s = lockedSession ?: return null
        return withContext(Dispatchers.IO) {
            val n = storeApi().lockedNode(s, p.key) ?: return@withContext null
            val bytes = runCatching { storeApi().lockedStream(n).use { it.readBytes() } }.getOrNull() ?: return@withContext null
            try {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var sample = 1
                while (o.outWidth / (sample * 2) >= max || o.outHeight / (sample * 2) >= max) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            } finally { bytes.fill(0) }
        }
    }

    private val base get() = prefs.base.trimEnd('/')

    fun thumbUrl(id: Long, size: Int) = app.api()?.thumbUrl(id, size) ?: "$base/api/photos/media/$id/thumb?size=$size"

    fun fileUrl(id: Long) = app.api()?.fileUrl(id) ?: "$base/api/photos/media/$id/file"
}
