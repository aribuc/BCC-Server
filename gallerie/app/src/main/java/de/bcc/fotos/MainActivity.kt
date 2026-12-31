@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package de.bcc.fotos

import android.os.Bundle
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.material.icons.outlined.ContentCopy
import de.bcc.fotos.data.canEditHere
import de.bcc.fotos.data.canEditVideoHere
import de.bcc.fotos.data.canFrameHere
import de.bcc.fotos.editor.VideoRecipe
import de.bcc.fotos.ui.PersonPickerDialog
import de.bcc.fotos.ui.VideoEditorScreen
import de.bcc.fotos.ui.EditorScreen
import de.bcc.fotos.ui.SaveEditDialog
import de.bcc.fotos.editor.Recipe
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import de.bcc.fotos.ui.AccountState
import de.bcc.fotos.ui.AccountSheet
import de.bcc.fotos.e2e.GalleryKeys
import de.bcc.fotos.e2e.KeyPrompts
import de.bcc.fotos.e2e.PairThisDeviceDialog
import de.bcc.fotos.e2e.RecoveryCodeDialog
import de.bcc.fotos.ui.AccountActions
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.outlined.PhoneAndroid
import android.os.Build
import android.content.pm.PackageManager
import android.content.Intent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import de.bcc.fotos.ui.LocalPageScope
import de.bcc.fotos.ui.LocalSharedScope
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import de.bcc.fotos.data.Photo
import de.bcc.fotos.ui.AddToAlbumSheet
import de.bcc.fotos.ui.ShareSheet
import de.bcc.fotos.ui.SharedAlbumActions
import de.bcc.fotos.data.shareName
import de.bcc.fotos.ui.Collection
import de.bcc.fotos.ui.CollectionsScreen
import de.bcc.fotos.ui.DeleteDialog
import de.bcc.fotos.ui.FolderSheet
import de.bcc.fotos.ui.LocalNas
import de.bcc.fotos.ui.ManageMediaDialog
import de.bcc.fotos.ui.PhoneOnlySheet
import de.bcc.fotos.ui.PurgeDialog
import de.bcc.fotos.ui.ServerCodeDialog
import de.bcc.fotos.ui.TrashActions
import de.bcc.fotos.ui.WallpaperSheet
import de.bcc.fotos.ui.openManageMedia
import de.bcc.fotos.ui.trashState
import de.bcc.fotos.data.TrashEntry
import de.bcc.fotos.ui.PhotoActions
import de.bcc.fotos.ui.PhotoListScreen
import de.bcc.fotos.ui.TrashScreen
import de.bcc.fotos.ui.LockedScreen
import de.bcc.fotos.ui.FreeSpaceScreen
import de.bcc.fotos.data.deviceStorageLow
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material.icons.outlined.Lock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.unit.dp
import de.bcc.fotos.ui.Flight
import de.bcc.fotos.ui.LocalBottomSpace
import de.bcc.fotos.ui.LocalFlight
import de.bcc.fotos.ui.PILL_SPACE
import de.bcc.fotos.ui.VIEWER_BAR
import de.bcc.fotos.ui.rememberPhotoAccess
import de.bcc.fotos.ui.PillBar
import de.bcc.fotos.ui.PillItem
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.work.WorkInfo
import androidx.work.WorkManager
import de.bcc.fotos.backup.Backup
import de.bcc.fotos.ui.AlbumScreen
import de.bcc.fotos.ui.BackupStatus
import de.bcc.fotos.ui.BccTheme
import de.bcc.fotos.ui.LoginScreen
import de.bcc.fotos.ui.PhotosScreen
import de.bcc.fotos.ui.SearchScreen
import de.bcc.fotos.ui.ViewerScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

open class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    /** Only here to show a picture for another app, see [ViewActivity]. */
    protected open val viewing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // sonst legt Android bei drei Knöpfen einen Schleier hinter die schwebende Leiste
        window.isNavigationBarContrastEnforced = false
        val pick = if (viewing) null else pickRequest()
        if (viewing) vm.openExtern(intent)
        setContent {
            CompositionLocalProvider(LocalPick provides pick, LocalNas provides vm.loggedIn) { BccTheme {
                if (viewing) MainApp(vm, onExit = ::finish)
                else AnimatedContent(vm.loggedIn || vm.phoneOnly, label = "login") { inside ->
                    if (inside) MainApp(vm)
                    else {
                        LoginScreen(vm.prefs.base, vm.prefs.user, vm.loading, vm.loginError, vm::login, onSkip = { vm.usePhoneOnly(true) })
                        vm.newServer?.let { ServerCodeDialog(vm.codeWrong, vm::confirmServer, vm::forgetNewServer) }
                    }
                }
            } }
        }
    }

    /** Eine andere App (WhatsApp, Dateien, …) holt Fotos aus der Gallerie: sie bekommt nur die ausgewählten, nur lesend. */
    private fun pickRequest(): PickRequest? {
        val i = intent ?: return null
        if (i.action != Intent.ACTION_GET_CONTENT && i.action != Intent.ACTION_PICK) return null
        return PickRequest(i.type ?: "*/*", i.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)) { uris ->
            val result = Intent().apply {
                data = uris.first()
                clipData = android.content.ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            setResult(RESULT_OK, result)
            finish()
        }
    }

    // Kein ProcessLifecycleOwner: der gesperrte Ordner schließt sich 60 s nach dem Wechsel in den Hintergrund.
    override fun onStart() {
        super.onStart()
        vm.onAppStart()
    }

    override fun onStop() {
        super.onStop()
        vm.onAppStop()
    }
}

/** Auswählen für eine andere App: [mime] (z. B. „image“ mit allen Unterarten) erlaubt, [multiple] = mehrere. */
class PickRequest(val mime: String, val multiple: Boolean, val done: (List<Uri>) -> Unit) {
    fun accepts(p: Photo): Boolean {
        val (type, sub) = mime.lowercase().split('/').let { it[0] to it.getOrElse(1) { "*" } }
        val m = Handoff.mime(p).lowercase()
        return type == "*" || (m.substringBefore('/') == type && (sub == "*" || m.substringAfter('/') == sub))
    }
}

val LocalPick = androidx.compose.runtime.staticCompositionLocalOf<PickRequest?> { null }

/** The activity behind a Compose context (also inside dialogs, where the context is only a wrapper). */
fun android.content.Context.findActivity(): ComponentActivity {
    var c = this
    while (c is android.content.ContextWrapper) { if (c is ComponentActivity) return c; c = c.baseContext }
    error("no activity")
}

/** Solange sichtbar: keine Bildschirmfotos/-aufnahmen, in „Zuletzt verwendet“ schwarz (FLAG_SECURE). */
@Composable
private fun SecureWindow() {
    val window = LocalContext.current.findActivity().window
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

private data class Tab(val route: String, val label: Int, val icon: ImageVector, val selectedIcon: ImageVector)

private val TABS = listOf(
    Tab("fotos", R.string.tab_photos, Icons.Outlined.PhotoLibrary, Icons.Filled.PhotoLibrary),
    Tab("sammlungen", R.string.tab_collections, Icons.Outlined.PhotoAlbum, Icons.Filled.PhotoAlbum),
    Tab("suche", R.string.tab_search, Icons.Outlined.Search, Icons.Filled.Search),
)

/** [onExit] = it was opened by another app to show one picture: starts with that and ends there. */
@Composable
private fun MainApp(vm: MainViewModel, onExit: (() -> Unit)? = null) {
    val extern = onExit != null
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val app = context.applicationContext as App
    val res = LocalResources.current
    val pick = LocalPick.current
    LaunchedEffect(pick) { if (pick != null) snackbar.showSnackbar(res.getString(R.string.pick_hint), duration = SnackbarDuration.Long) }

    // Beim Zurückkehren in die App abgleichen (Empfehlung der API: beim Öffnen + regelmäßig).
    // In den Hintergrund: Fotoliste (verschlüsselt mit dem Handy-Schlüssel) sichern, damit der nächste Start sofort zeigt.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.flushStore() }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (!extern || vm.externOwn) vm.refresh()
        // Zurück aus einer Bearbeiten-App: gespeicherte Fassung aufs NAS laden.
        vm.finishEdit()
        // Beim Öffnen gleich sichern (läuft nur einmal gleichzeitig), nicht erst nach Stunden.
        if (!extern && vm.loggedIn && vm.backupEnabled) vm.backupNow()
    }
    LaunchedEffect(Unit) { Handoff.cleanCache(context) }
    // Fortschritt der Sicherung als Benachrichtigung: einmal fragen (ab Android 13 nötig).
    val notifyAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(vm.backupEnabled) {
        if (!extern && vm.loggedIn && vm.backupEnabled && android.os.Build.VERSION.SDK_INT >= 33 && !vm.prefs.askedNotifications &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            vm.prefs.askedNotifications = true
            notifyAccess.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    if (!extern && vm.loggedIn) UpdateDialog(app.pinned, vm.prefs.base)
    // BCC-Schlüssel: Handy koppeln / Wiederherstellungs-Code; sobald er bereit ist, die verschlüsselten Fotos laden
    val keyState by GalleryKeys.state.collectAsState()
    if (!extern && vm.loggedIn) KeyPrompts()
    LaunchedEffect(keyState) { if (vm.loggedIn && keyState == GalleryKeys.State.READY && (!extern || vm.externOwn)) vm.refresh() }
    var keyDialog by remember { mutableStateOf(false) }
    if (keyDialog) {
        if (keyState == GalleryKeys.State.READY) RecoveryCodeDialog { keyDialog = false }
        else PairThisDeviceDialog { keyDialog = false }
    }

    LaunchedEffect(vm.pasteStep) {
        vm.pasteStep?.let { snackbar.showSnackbar(it, duration = SnackbarDuration.Indefinite) }
    }
    LaunchedEffect(vm.problem) {
        vm.problem?.let {
            snackbar.showSnackbar(it)
            vm.problem = null
        }
    }

    Deleting(vm, snackbar)
    var pendingAlbum by remember { mutableStateOf<Pair<List<Photo>, () -> Unit>?>(null) }
    /** „Teilen“: Familienmitglieder oder andere App. */
    var pendingShare by remember { mutableStateOf<List<Photo>?>(null) }
    var pendingRevert by remember { mutableStateOf<Photo?>(null) }
    var pendingPaste by remember { mutableStateOf<Pair<List<Photo>, () -> Unit>?>(null) }
    var pendingMove by remember { mutableStateOf<Pair<List<Photo>, () -> Unit>?>(null) }
    var pendingWallpaper by remember { mutableStateOf<Photo?>(null) }
    var pendingFolder by remember { mutableStateOf<Pair<List<Photo>, () -> Unit>?>(null) }
    var showAccount by rememberSaveable { mutableStateOf(false) }

    val actions = remember(vm) {
        /** Holt content://-Adressen (NAS-Originale werden dafür geladen) und meldet Fehler als Snackbar. */
        suspend fun uris(list: List<Photo>): List<Uri>? = try {
            list.map { Handoff.uriFor(app, it) }
        } catch (e: Exception) {
            vm.problem = errorMessage(app, e)
            null
        }
        fun editExternal(photo: Photo) {
            if (photo.nas?.space?.startsWith("locked:") == true) return     // gesperrter Ordner: nie an andere Apps
            scope.launch {
                if (photo.local == null) {
                    launch { snackbar.showSnackbar(res.getString(R.string.preparing), duration = SnackbarDuration.Short) }
                }
                val uri = try {
                    Handoff.editCopy(app, photo)
                } catch (e: Exception) {
                    vm.problem = errorMessage(app, e)
                    return@launch
                }
                snackbar.currentSnackbarData?.dismiss()
                val intent = Handoff.editIntent(context, uri, Handoff.mime(photo))
                val started = intent != null && runCatching { context.startActivity(intent) }.isSuccess
                if (!started) {
                    Handoff.pendingEdit = null
                    vm.problem = res.getString(R.string.no_editor)
                }
            }
        }
        fun systemShare(list: List<Photo>) {
                scope.launch {
                    if (list.any { it.local == null }) {
                        launch { snackbar.showSnackbar(res.getString(R.string.preparing), duration = SnackbarDuration.Short) }
                    }
                    val u = uris(list) ?: return@launch
                    snackbar.currentSnackbarData?.dismiss()
                    context.startActivity(Handoff.shareIntent(context, u, list.map(Handoff::mime)))
                }
        }
        PhotoActions(
            // nur mit dem verschlüsselten Speicher und NAS-Fotos gibt es die Familie; sonst gleich Androids Menü
            share = { list ->
                if (pick != null) scope.launch {
                    val ok = list.filter(pick::accepts).let { if (pick.multiple) it else it.take(1) }
                    if (ok.isEmpty()) { vm.problem = res.getString(R.string.pick_wrong_type); return@launch }
                    launch { snackbar.showSnackbar(res.getString(R.string.preparing), duration = SnackbarDuration.Short) }
                    uris(ok)?.let(pick.done)
                } else if (vm.shareable(list).isNotEmpty()) pendingShare = list else systemShare(list)
            },
            sendToApp = ::systemShare,
            edit = { photo ->
                if (photo.nas?.space?.startsWith("locked:") == true) {
                    // gesperrter Ordner: nur ansehen und verschieben, auch nicht in einer anderen App
                } else if (photo.video && canFrameHere(photo.nas)) {
                    vm.editing = photo
                    nav.navigate("video-bearbeiten")
                } else if (canEditHere(photo)) {
                    vm.editing = photo
                    nav.navigate("bearbeiten")
                } else editExternal(photo)
            },
            editExternal = ::editExternal,
            revert = { pendingRevert = it },
            editInfo = vm::setInfo,
            copyEdit = { p ->
                val rec = p.nas?.edit?.let { runCatching { Recipe.parse(JSONObject(it)) }.getOrNull() }
                if (rec != null) {
                    vm.copiedEdit = de.bcc.fotos.editor.copyable(rec)
                    scope.launch { snackbar.showSnackbar(res.getString(R.string.copied_edit), duration = SnackbarDuration.Short) }
                }
            },
            pasteEdit = { list, done -> pendingPaste = list to done },
            hasCopiedEdit = { vm.copiedEdit != null },
            collage = { list, done -> vm.collagePhotos = list; done(); nav.navigate("collage") },
            favorite = vm::setFavorite,
            archive = vm::setArchived,
            delete = { list, done -> vm.deleteAsk = MainViewModel.DeleteAsk(list, done) },
            addToAlbum = { list, done -> pendingAlbum = list to done },
            saveToDevice = vm::saveToDevice,
            moveToDevice = { list, done -> pendingMove = list to done },
            moveToLocked = { list, done ->
                if (app.api()?.encrypted == true) vm.moveToLocked(context as ComponentActivity, list, done)
                else vm.problem = res.getString(R.string.locked_needs_store)
            },
            wallpaper = { pendingWallpaper = it },
            moveFolder = { list, done -> pendingFolder = list to done },
        )
    }

    val openViewer: (List<Photo>, Int) -> Unit = { list, index ->
        vm.view(list)
        nav.navigate("ansicht/$index")
    }
    // never the first page: that would leave nothing but an empty window
    val back: () -> Unit = { if (nav.previousBackStackEntry != null) nav.popBackStack() }
    var partnerAsk by remember { mutableStateOf(false) }
    val tabAt = TABS.indexOfFirst { it.route == route }
    val pills = TABS.map { PillItem(stringResource(it.label), it.icon, it.selectedIcon) }
    val flight = remember { Flight() }

    Scaffold(
        snackbarHost = {
            // above the buttons of the large view: whoever deletes several photos one after the other needs them again at once
            val space = if (tabAt >= 0) PILL_SPACE else if (route?.startsWith("ansicht") == true || route == "extern") VIEWER_BAR else 0.dp
            SnackbarHost(snackbar, Modifier.navigationBarsPadding().padding(bottom = space))
        },
        // Jede Seite geht bis an den unteren Rand und hält selbst Platz frei (LocalBottomSpace)
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val motionCtx = androidx.compose.ui.platform.LocalContext.current
            val motion = remember { de.bcc.fotos.ui.motionOn(motionCtx) }
            SharedTransitionLayout {
            CompositionLocalProvider(LocalSharedScope provides this, LocalFlight provides flight) {
            NavHost(
                nav,
                startDestination = if (extern) "extern" else "fotos",
                // Seiten gleiten weich (Animationen entfernt → ohne Bewegung)
                enterTransition = { if (motion) fadeIn(tween(220)) + slideInHorizontally(tween(260)) { it / 8 } else EnterTransition.None },
                exitTransition = { if (targetState.isViewer()) ExitTransition.KeepUntilTransitionsFinished else if (motion) fadeOut(tween(180)) else ExitTransition.None },
                // zurück aus dem Vollbild: das Raster liegt schon darunter, nur das Foto fliegt (weniger zu zeichnen)
                popEnterTransition = { if (initialState.isViewer()) EnterTransition.None else if (motion) fadeIn(tween(220)) + slideInHorizontally(tween(260)) { -it / 8 } else EnterTransition.None },
                popExitTransition = { if (motion) fadeOut(tween(180)) + slideOutHorizontally(tween(260)) { it / 8 } else ExitTransition.None },
            ) {
                page("fotos") {
                    PhotosScreen(
                        vm.photos, vm.memoriesList, if (vm.loggedIn) vm.user else "", vm.loading, vm.offline, vm::thumbUrl, actions, openViewer,
                        onSettings = { showAccount = true },
                        onRefresh = vm::refresh,
                    )
                }
                page("sammlungen") {
                    CollectionsScreen(
                        vm.albums,
                        vm.photos.filter { it.nas?.favorite == true },
                        vm.photos.filter { it.video },
                        vm.folders,
                        vm.offline,
                        vm::thumbUrl,
                        onOpen = { c ->
                            nav.navigate(
                                when (c) {
                                    Collection.Favorites -> "favoriten"
                                    Collection.Videos -> "videos"
                                    Collection.Archive -> "archiv"
                                    Collection.Trash -> "papierkorb"
                                    Collection.Duplicates -> "duplikate"
                                    Collection.Import -> "holen"
                                    Collection.Locked -> "gesperrt"
                                    Collection.Cleanup -> "aufraeumen"
                                    is Collection.OfAlbum -> "album/${c.album.id}"
                                    is Collection.Folder -> "ordner/${Uri.encode(c.name)}"
                                },
                            )
                        },
                        onNewAlbum = vm::createAlbum,
                        locked = app.api()?.encrypted == true,
                        onPartner = if (app.api()?.encrypted == true) ({ partnerAsk = true }) else null,
                    )
                    if (partnerAsk) PersonPickerDialog(
                        stringResource(R.string.partner_title), stringResource(R.string.partner_start),
                        load = { vm.persons()?.map { it.first } }, single = true,
                        onDismiss = { partnerAsk = false },
                    ) { names ->
                        partnerAsk = false
                        names.firstOrNull()?.let { n -> vm.startPartner(n) { a -> if (a != null) nav.navigate("album/${a.id}") } }
                    }
                }
                page("favoriten") {
                    PhotoListScreen(
                        stringResource(R.string.favorites), vm.photos.filter { it.nas?.favorite == true }, vm::thumbUrl, actions, openViewer, back,
                        Icons.Filled.Star, stringResource(R.string.empty_favorites_title), stringResource(R.string.empty_favorites_text),
                    )
                }
                page("videos") {
                    PhotoListScreen(
                        stringResource(R.string.videos), vm.photos.filter { it.video }, vm::thumbUrl, actions, openViewer, back,
                        Icons.Outlined.VideoLibrary, stringResource(R.string.empty_videos_title), stringResource(R.string.empty_videos_text),
                    )
                }
                page("archiv") {
                    PhotoListScreen(
                        stringResource(R.string.archive_title), vm.archived, vm::thumbUrl, actions,
                        { list, i -> vm.view(list); nav.navigate("ansicht/$i?archiv=true") }, back,
                        Icons.Outlined.Archive, stringResource(R.string.empty_archive_title), stringResource(R.string.empty_archive_text),
                        archiveMode = true,
                    )
                }
                page("holen") {
                    val list = remember(vm.photos) { vm.importable() }
                    var confirm by remember { mutableStateOf(false) }
                    PhotoListScreen(
                        stringResource(R.string.import_title), list, vm::thumbUrl, actions, openViewer, back,
                        Icons.Outlined.AddPhotoAlternate, stringResource(R.string.import_none_title), stringResource(R.string.import_none_text),
                        menu = {
                            if (list.isNotEmpty()) {
                                androidx.compose.material3.TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.import_all)) }
                            }
                        },
                        onImport = vm::importToGallery,
                    )
                    if (confirm) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { confirm = false },
                            icon = { Icon(Icons.Outlined.AddPhotoAlternate, null) },
                            title = { Text(pluralStringResource(R.plurals.import_confirm, list.size, list.size)) },
                            text = { Text(stringResource(R.string.import_text)) },
                            confirmButton = {
                                androidx.compose.material3.Button(onClick = { confirm = false; vm.importToGallery(list) {} }) {
                                    Text(stringResource(R.string.import_all))
                                }
                            },
                            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
                        )
                    }
                }
                page("duplikate") {
                    var byName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                    val dups = remember(vm.photos) { vm.duplicates() }
                    val names = remember(vm.photos) { vm.sameName() }
                    var confirm by remember { mutableStateOf(false) }
                    PhotoListScreen(
                        stringResource(R.string.duplicates_title), if (byName) names else dups, vm::thumbUrl, actions, openViewer, back,
                        Icons.Outlined.ContentCopy,
                        stringResource(if (byName) R.string.samename_none_title else R.string.duplicates_none_title),
                        stringResource(if (byName) R.string.samename_none_text else R.string.duplicates_none_text),
                        tabs = {
                            androidx.compose.material3.PrimaryTabRow(selectedTabIndex = if (byName) 1 else 0) {
                                androidx.compose.material3.Tab(!byName, { byName = false }, text = { Text(stringResource(R.string.duplicates_tab_content)) })
                                androidx.compose.material3.Tab(byName, { byName = true }, text = { Text(stringResource(R.string.duplicates_tab_name)) })
                            }
                            if (byName && names.isNotEmpty()) Text(stringResource(R.string.samename_hint),
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        },
                        dates = !byName,
                        menu = {
                            if (!byName && dups.isNotEmpty()) {
                                androidx.compose.material3.TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.duplicates_delete_all)) }
                            }
                        },
                    )
                    if (confirm) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { confirm = false },
                            icon = { Icon(Icons.Outlined.ContentCopy, null) },
                            title = { Text(pluralStringResource(R.plurals.duplicates_confirm, dups.size, dups.size)) },
                            text = { Text(stringResource(R.string.duplicates_confirm_text)) },
                            confirmButton = {
                                androidx.compose.material3.Button(onClick = { confirm = false; vm.deleteDuplicates() }) {
                                    Text(stringResource(R.string.duplicates_delete_all))
                                }
                            },
                            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
                        )
                    }
                }
                page("aufraeumen") {
                    de.bcc.fotos.ui.CleanupScreen(vm, actions, openViewer, back)
                }
                page("gesperrt") {
                    SecureWindow()
                    LockedScreen(vm, onBack = back)
                }
                page("speicher-freigeben") {
                    // it may only be done when somebody has already left this page
                    FreeSpaceScreen(vm, onBack = { if (nav.currentDestination?.route == "speicher-freigeben") { vm.closeFreeable(); back() } })
                }
                page("papierkorb") {
                    TrashScreen(vm, onOpen = { nav.navigate("ansicht-papierkorb/$it") }, onBack = back)
                }
                page("ansicht-papierkorb/{index}") { e ->
                    val trash = vm.trash
                    var purge by remember { mutableStateOf<TrashEntry?>(null) }
                    if (trash == null || trash.entries.isEmpty()) LaunchedEffect(Unit) { back() }
                    else ViewerScreen(
                        trash.photos, e.arguments?.getString("index")?.toIntOrNull() ?: 0, vm::thumbUrl, vm::fileUrl, actions, onBack = back,
                        placeAt = vm::placeAt, me = vm.user,
                        trash = TrashActions(
                            state = { p -> trash.byKey[p.key]?.let { trashState(it) }.orEmpty() },
                            busy = vm.trashBusy,
                            restore = { p -> trash.byKey[p.key]?.let { vm.restoreTrash(listOf(it)) } },
                            purge = { p -> purge = trash.byKey[p.key] },
                        ),
                    )
                    purge?.let { PurgeDialog(vm, listOf(it), all = false) { purge = null } }
                }
                page("extern") { ExternPage(vm, actions) { onExit?.invoke() } }
                page("ordner/{name}") { e ->
                    val name = e.arguments?.getString("name").orEmpty()
                    PhotoListScreen(
                        name, vm.folders.firstOrNull { it.first == name }?.second.orEmpty(), vm::thumbUrl, actions,
                        { list, i -> vm.view(list, files = true); nav.navigate("ansicht/$i") }, back,
                        Icons.Outlined.Folder, stringResource(R.string.empty_album_title), stringResource(R.string.empty_folder_text),
                    )
                }
                page("album/{id}") { e ->
                    val id = e.arguments?.getString("id")?.toLongOrNull() ?: -1
                    val album = vm.albums.firstOrNull { it.id == id }
                    if (album == null) {
                        LaunchedEffect(Unit) { back() }
                    } else {
                        AlbumScreen(
                            album,
                            load = { vm.albumPhotos(album) },
                            reloadKey = vm.photos to album.count,
                            thumbUrl = vm::thumbUrl,
                            actions = actions,
                            onOpen = openViewer,
                            onBack = back,
                            onRename = { vm.renameAlbum(album, it) },
                            onShared = { vm.setAlbumShared(album, it) },
                            // no back() here: the album leaves vm.albums and the page goes back by itself (twice = Fotos tab)
                            onDelete = { vm.deleteAlbum(album) { } },
                            onRemove = { list, done -> vm.removeFromAlbum(album, list, done) },
                            people = SharedAlbumActions(
                                candidates = { vm.persons()?.map { it.first }?.filter { it != album.owner && it !in album.members } },
                                addPeople = { vm.addPeople(album, it) },
                                removePerson = { vm.removePerson(album, it) },
                                canRemove = { vm.canRemoveShared(album, it) },
                            ),
                        )
                    }
                }
                page("bearbeiten") {
                    val photo = vm.editing
                    if (photo == null) LaunchedEffect(Unit) { back() }
                    else {
                        var ask by remember { mutableStateOf<CompletableDeferred<Boolean?>?>(null) }
                        val start = remember(photo) {
                            photo.nas?.takeIf { it.canRevert }?.edit?.let { runCatching { Recipe.parse(JSONObject(it)) }.getOrNull() }
                        }
                        EditorScreen(
                            photo, start = start,
                            load = { vm.editSource(photo) },
                            save = { r, src, onAi ->
                                // only on this phone: the original stays, there is nothing to choose
                                val replace = if (photo.nas == null) false else CompletableDeferred<Boolean?>().also { ask = it }.await()
                                replace != null && vm.saveEdit(photo, r, src, replace, onAi)
                            },
                            models = app.models(),
                            // vm.editing stays set: clearing it here would make this page (still on screen while it fades out) call back() once more
                            onDone = { saved -> back(); if (saved) back() },
                            onCopy = { vm.copiedEdit = it },
                        )
                        ask?.let { d ->
                            SaveEditDialog(
                                onReplace = { ask = null; d.complete(true) },
                                onCopy = { ask = null; d.complete(false) },
                                onDismiss = { ask = null; d.complete(null) },
                            )
                        }
                    }
                }
                page("video-bearbeiten") {
                    val photo = vm.editing
                    if (photo == null) LaunchedEffect(Unit) { back() }
                    else {
                        var ask by remember { mutableStateOf<VideoRecipe?>(null) }
                        val start = remember(photo) {
                            photo.nas?.takeIf { it.canRevert }?.edit
                                ?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.optString("t") == "video" }
                                ?.let { VideoRecipe.parse(it, photo.nas.duration) } ?: VideoRecipe()
                        }
                        VideoEditorScreen(
                            photo, start = start, stillOnly = !canEditVideoHere(photo.nas),
                            load = { vm.videoSource(photo) },
                            progress = vm.videoProgress,
                            onSave = { ask = it },
                            onFrame = { r, t -> vm.saveFrame(photo, r, t) },
                            onCancelSave = vm::cancelVideoSave,
                            // like the photo editor: a saved video leaves the viewer too (it shows the new one in the list)
                            onDone = { saved -> back(); if (saved) back() },
                        )
                        ask?.let { r ->
                            val save = { replace: Boolean ->
                                ask = null
                                vm.saveVideoEdit(photo, r, replace) { ok -> if (ok) { back(); back() } }
                            }
                            SaveEditDialog(onReplace = { save(true) }, onCopy = { save(false) }, onDismiss = { ask = null }, videos = true)
                        }
                    }
                }
                page("collage") {
                    val list = vm.collagePhotos
                    if (list == null) LaunchedEffect(Unit) { back() }
                    else de.bcc.fotos.ui.CollageScreen(list, load = vm::photoBytes, save = vm::saveCollage, onDone = { back() })
                }
                page("suche") { SearchScreen(vm.photos, vm.places, vm::thumbUrl, openViewer, vm.search) }
                page("ansicht/{index}?archiv={archiv}") { e ->
                    val index = e.arguments?.getString("index")?.toIntOrNull() ?: 0
                    val archive = e.arguments?.getString("archiv") == "true"
                    ViewerScreen(
                        vm.viewerList, index, vm::thumbUrl, vm::fileUrl, actions, onBack = back, archiveMode = archive,
                        placeOf = { p -> p.nas?.id?.let(vm.places::get) }, placeAt = vm::placeAt, me = vm.user,
                        reveal = vm.reveal, onRevealed = { vm.reveal = null },
                    )
                }
            }
            }
            }
            androidx.compose.animation.AnimatedVisibility(
                tabAt >= 0, Modifier.align(androidx.compose.ui.Alignment.BottomCenter),
                enter = fadeIn(tween(200)) + androidx.compose.animation.slideInVertically(tween(260)) { it / 2 },
                exit = fadeOut(tween(150)) + androidx.compose.animation.slideOutVertically(tween(200)) { it / 2 },
            ) {
                PillBar(pills, tabAt, { i ->
                    nav.navigate(TABS[i].route) {
                        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                })
            }
        }
    }

    pendingWallpaper?.let { photo ->
        WallpaperSheet(
            onSet = { which -> pendingWallpaper = null; vm.setWallpaper(photo, which) },
            onOther = {
                pendingWallpaper = null
                scope.launch {
                    if (photo.local == null) launch { snackbar.showSnackbar(res.getString(R.string.preparing), duration = SnackbarDuration.Short) }
                    val uri = try { Handoff.uriFor(app, photo) } catch (e: Exception) { vm.problem = errorMessage(app, e); return@launch }
                    snackbar.currentSnackbarData?.dismiss()
                    context.startActivity(Handoff.attachIntent(context, uri, Handoff.mime(photo)))
                }
            },
            onDismiss = { pendingWallpaper = null },
        )
    }
    pendingFolder?.let { (list, done) ->
        FolderSheet(remember(list, vm.folders) { vm.foldersFor(list) }, onPick = { path -> pendingFolder = null; vm.moveToFolder(list, path, done) }, onDismiss = { pendingFolder = null })
    }
    pendingPaste?.let { (list, done) ->
        val clip = vm.copiedEdit
        if (clip == null) pendingPaste = null
        else de.bcc.fotos.ui.SaveEditDialog(
            onReplace = { pendingPaste = null; vm.pasteEdits(list, clip, true, done) },
            onCopy = { pendingPaste = null; vm.pasteEdits(list, clip, false, done) },
            onDismiss = { pendingPaste = null },
        )
    }
    pendingRevert?.let { photo ->
        AlertDialog(
            onDismissRequest = { pendingRevert = null },
            title = { Text(stringResource(R.string.revert_edit_q)) },
            text = { Text(stringResource(R.string.revert_edit_text)) },
            confirmButton = {
                TextButton(onClick = { pendingRevert = null; vm.revertEdit(photo) { back() } }) { Text(stringResource(R.string.revert_edit)) }
            },
            dismissButton = { TextButton(onClick = { pendingRevert = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    pendingShare?.let { list ->
        val ok = remember(list) { vm.shareable(list) }
        ShareSheet(
            count = ok.size,
            suggestedName = remember(list) { shareName(ok.map { it.day() }) },
            loadPersons = vm::persons,
            albums = vm.albums.filter { it.people },
            thumbUrl = vm::thumbUrl,
            busy = vm.shareBusy,
            onShare = { people, name ->
                vm.shareTo(people, name, ok) { a -> pendingShare = null; a?.let { nav.navigate("album/${it.id}") } }
            },
            onAddTo = { album -> pendingShare = null; vm.addToAlbum(album, "", ok) },
            onOtherApp = { pendingShare = null; actions.sendToApp(list) },
            onDismiss = { pendingShare = null },
        )
    }
    pendingAlbum?.let { (list, done) ->
        AddToAlbumSheet(
            vm.albums,
            vm::thumbUrl,
            onPick = { album -> pendingAlbum = null; done(); vm.addToAlbum(album, "", list) },
            onNew = { name -> pendingAlbum = null; done(); vm.addToAlbum(null, name, list) },
            onDismiss = { pendingAlbum = null },
        )
    }
    pendingMove?.let { (list, done) ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingMove = null },
            icon = { Icon(Icons.Outlined.PhoneAndroid, null) },
            title = { Text(stringResource(R.string.move_title)) },
            text = { Text(stringResource(R.string.move_text)) },
            confirmButton = {
                androidx.compose.material3.Button(onClick = {
                    pendingMove = null
                    vm.moveToDevice(list, done)
                }) { Text(stringResource(R.string.move_confirm)) }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { pendingMove = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    vm.lockedTwins?.let { t -> LockedTwinsDialog(t, vm.phone.keeps, onDelete = { vm.removeLockedTwins(t) }, onKeep = { vm.lockedTwins = null }) }

    // the trash follows the phone only while it is open; the page is still there while it glides away
    LaunchedEffect(route) { if (route != null && "papierkorb" !in route) { delay(1000); vm.closeTrash() } }
    if (extern) return

    // Gesicherte Fotos automatisch vom Handy löschen (jedes Foto wird höchstens einmal pro Start angefragt).
    LaunchedEffect(vm.photos, vm.autoDelete) { vm.autoRemove() }

    val allowPhotos = rememberPhotoAccess { vm.refresh() }
    val placeAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) { if (vm.askForPlaces()) placeAccess.launch(android.Manifest.permission.ACCESS_MEDIA_LOCATION) }
    // Nach einer Sicherung die NAS-Liste neu laden, damit „noch nicht gesichert“ stimmt.
    val backup = backupStatus()
    LaunchedEffect(backup) { if (backup == BackupStatus.Done && vm.loggedIn) vm.refresh() }
    // "Medienverwaltung" is allowed on a page of Android: look again when the person comes back
    var canStopAsking by remember { mutableStateOf(vm.phone.canStopAsking) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { canStopAsking = vm.phone.canStopAsking }
    if (showAccount && !vm.loggedIn) {
        PhoneOnlySheet(canStopAsking, { openManageMedia(context) }, onLogin = { showAccount = false; vm.usePhoneOnly(false) }, onDismiss = { showAccount = false })
    } else if (showAccount) {
        val lowStorage = remember(showAccount) { deviceStorageLow(context) }
        val missing by androidx.compose.runtime.produceState(0, vm.photos) { value = vm.notBackedUp() }
        AccountSheet(
            AccountState(
                user = vm.user,
                usage = vm.usage,
                backup = vm.backupEnabled,
                wifiOnly = vm.wifiOnly,
                status = backup,
                notBackedUp = missing,
                partialAccess = partialAccess(context),
                noAccess = !Backup.hasPermission(context),
                lowStorage = lowStorage,
                autoDelete = vm.autoDelete,
                showFamily = vm.showFamily,
                keys = keyState,
                showMemories = vm.showMemories,
                canStopAsking = canStopAsking,
            ),
            AccountActions(
                onBackup = vm::updateBackup,
                onWifiOnly = vm::updateWifiOnly,
                onBackupNow = vm::backupNowManual,
                onFreeUp = { showAccount = false; nav.navigate("speicher-freigeben") },
                onAutoDelete = { on ->
                    vm.updateAutoDelete(on)
                    // Mit „Medienverwaltung“ fragt Android nicht bei jedem Löschen nach.
                    if (on && vm.phone.canStopAsking) openManageMedia(context)
                },
                onShowFamily = vm::updateShowFamily,
                onAllowAll = allowPhotos,
                onLogout = { forget -> vm.logout(forget) },
                onKeys = { keyDialog = true },
                lockedOnPhone = vm::lockedOnPhone,
                onShowMemories = vm::updateShowMemories,
                onStopAsking = { openManageMedia(context) },
            ),
            onDismiss = { showAccount = false },
        )
    }
}

/** Deleting on every page: our own question, the one of Android, the message with "Rückgängig". */
@Composable
private fun Deleting(vm: MainViewModel, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    // The answer goes to the ViewModel: turning the phone while Android asks must not lose it.
    val asking = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { vm.phone.answered(it.resultCode == android.app.Activity.RESULT_OK) }
    LaunchedEffect(vm.phone.ask) {
        val ask = vm.phone.ask ?: return@LaunchedEffect
        if (ask.shown) return@LaunchedEffect
        ask.shown = true
        runCatching { asking.launch(IntentSenderRequest.Builder(ask.sender).build()) }.onFailure { vm.phone.answered(false) }
    }

    val undoText = stringResource(R.string.undo)
    LaunchedEffect(vm.undo) {
        val undo = vm.undo ?: return@LaunchedEffect
        if (snackbar.showSnackbar(undo.text, undoText, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) vm.takeBack(undo)
        else if (vm.undo === undo) vm.undo = null
    }

    val ask = vm.deleteAsk ?: return
    val go = { vm.deleteAsk = null; vm.delete(ask.list, ask.done) }
    /** Android's page for "Medienverwaltung" is opening: nothing else may open now. */
    var allowing by remember(ask) { mutableStateOf(false) }
    val offer = vm.offerManage && vm.phone.canStopAsking && ask.list.any { it.onPhone != null }
    when {
        offer -> ManageMediaDialog(onAllow = { allowing = true; vm.manageOffered(); openManageMedia(context) }, onNo = vm::manageOffered)
        // only on the phone, and Android asks anyway: one question is enough
        !allowing && vm.phone.keeps && vm.phone.asks && ask.list.all { it.nas == null && !it.saved } -> LaunchedEffect(ask) { go() }
        else -> DeleteDialog(ask.list, vm.phone.keeps, onDismiss = { vm.deleteAsk = null }, onConfirm = go)
    }
}

/** Photos have moved into the locked folder, but their files still lie open on the phone. */
@Composable
private fun LockedTwinsDialog(t: MainViewModel.LockedTwins, keeps: Boolean, onDelete: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        icon = { Icon(Icons.Outlined.Lock, null) },
        title = { Text(stringResource(R.string.locked_delete_phone_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.locked_delete_phone_text))
                if (t.sure.isNotEmpty()) Text(stringResource(R.string.locked_delete_phone_sure))
                val n = t.unsure.size
                if (n > 0) Text(pluralStringResource(if (keeps) R.plurals.locked_delete_phone_unsure else R.plurals.locked_delete_phone_stays, n, n))
            }
        },
        confirmButton = {
            if (keeps || t.sure.isNotEmpty()) androidx.compose.material3.Button(onClick = onDelete) { Text(stringResource(R.string.locked_delete_phone)) }
        },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(if (keeps || t.sure.isNotEmpty()) R.string.locked_keep_phone else R.string.ok)) } },
    )
}

/** The picture another app wants to have shown; if it is one of the phone's own, the others of its folder are next to it. */
@Composable
private fun ExternPage(vm: MainViewModel, actions: PhotoActions, onExit: () -> Unit) {
    LaunchedEffect(vm.photos, vm.folders) { vm.followExtern() }
    // whoever goes back right after "Löschen" must not stop it halfway
    var leaving by remember { mutableStateOf(false) }
    BackHandler(vm.moving > 0) { leaving = true }
    LaunchedEffect(leaving, vm.moving) { if (leaving && vm.moving == 0) onExit() }
    val leave = { leaving = true }
    val list = vm.externList
    val first = vm.extern
    when {
        vm.externBroken -> ExternMessage(stringResource(R.string.picture_broken), leave)
        first == null -> ExternMessage(null, leave)
        list.isNotEmpty() -> ViewerScreen(
            list, remember { list.indexOfFirst { it.onPhone?.id == first.local?.id }.coerceAtLeast(0) }, vm::thumbUrl, vm::fileUrl, actions, onBack = leave,
            placeOf = { p -> p.nas?.id?.let(vm.places::get) }, placeAt = vm::placeAt, me = vm.user,
            reveal = vm.reveal, onRevealed = { vm.reveal = null },
        )
        else -> {
            // The last one is deleted: back to the other app, but only when "Rückgängig" is over.
            ExternMessage(null, leave)
            LaunchedEffect(vm.undo, vm.problem, vm.moving, vm.loading) {
                delay(800)
                if (vm.undo == null && vm.problem == null && vm.moving == 0 && !vm.loading) onExit()
            }
        }
    }
}

@Composable
private fun ExternMessage(text: String?, onExit: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        IconButton(onClick = onExit, modifier = Modifier.padding(4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = Color.White) }
        if (text != null) Text(text, Modifier.align(Alignment.Center).padding(32.dp), color = Color.White, textAlign = TextAlign.Center)
    }
}

/** Android 14+: nur „ausgewählte Fotos“ erlaubt → der Rest wird nicht gesichert. */
private fun partialAccess(context: android.content.Context): Boolean =
    Build.VERSION.SDK_INT >= 34 &&
        context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED

private fun NavBackStackEntry.isViewer() = destination.route?.startsWith("ansicht") == true

/** Route mit Seiten-Scope für das fliegende Foto; das Vollbild blendet nur ein (kein Skalieren). */
private fun NavGraphBuilder.page(route: String, content: @Composable (NavBackStackEntry) -> Unit) {
    val viewer = route.startsWith("ansicht")
    composable(
        route,
        enterTransition = if (viewer) ({ fadeIn(tween(250)) }) else null,
        exitTransition = if (viewer) ({ fadeOut(tween(200)) }) else null,
        popExitTransition = if (viewer) ({ fadeOut(tween(250)) }) else null,
    ) { entry ->
        val space = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + if (TABS.any { it.route == route }) PILL_SPACE else 0.dp
        CompositionLocalProvider(LocalPageScope provides this, LocalBottomSpace provides space) { content(entry) }
    }
}

/** Status aus WorkManager: laufende Sicherung (einmalig oder regelmäßig) mit Fortschritt. */
@Composable
private fun backupStatus(): BackupStatus {
    val context = LocalContext.current
    val flow = remember {
        val wm = WorkManager.getInstance(context)
        combine(wm.getWorkInfosForUniqueWorkFlow(Backup.NOW), wm.getWorkInfosForUniqueWorkFlow(Backup.PERIODIC)) { a, b -> a + b }
    }
    val infos by flow.collectAsState(emptyList())
    val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
    return when {
        running != null -> BackupStatus.Running(running.progress.getInt(Backup.DONE, 0), running.progress.getInt(Backup.TOTAL, 0))
        infos.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 && it.periodicityInfo == null } -> BackupStatus.Waiting
        infos.any { it.state == WorkInfo.State.FAILED } -> BackupStatus.Failed
        infos.any { it.state == WorkInfo.State.SUCCEEDED } -> BackupStatus.Done
        else -> BackupStatus.Idle
    }
}
