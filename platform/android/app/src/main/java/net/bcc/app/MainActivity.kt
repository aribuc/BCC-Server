@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon
import androidx.compose.material3.animateFloatingActionButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.repeatOnLifecycle
import coil.Coil
import coil.ImageLoader
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.CircularProgressIndicator
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native BCC app: NAS (files, family, backups, trash, search) + sync settings; the Verwaltung opens as built-in website. */
class MainActivity : ComponentActivity() {

    companion object {
        val HOST: String get() = Server.host
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()              // draw behind the status and navigation bar, like Google's apps
        window.isNavigationBarContrastEnforced = false      // no veil behind the floating bar
        super.onCreate(savedInstanceState)
        Reports.install(applicationContext)
        val api = NasApi(applicationContext)
        // pictures (thumbnails) go through the same trusted, logged-in connection. What is kept on the phone is used again without asking:
        // new content always gets a new id. Coil's own check has to be off for that, it never accepts a copy that did not come over TLS.
        // So a picture that changes under the same address must not be kept (diskCachePolicy DISABLED).
        val app = applicationContext
        Coil.setImageLoader(ImageLoader.Builder(this).okHttpClient { api.client }.crossfade(true).respectCacheHeaders(false)
            .components { add(FreshPreviews({ StoreWeb.ofVideo(app, it) }, { Coil.imageLoader(app).diskCache })) }.build())
        // backup job + server messages / VPN; on the first start after the move this waits until the old app handed everything over
        if (!Migration.needsImport(this)) startBackgroundWork(this)
        if (savedInstanceState == null) ServerLink.opened(intent)
        if (savedInstanceState == null) Alerts.opened(this, intent)   // opened by tapping a server message -> "waiting for messages" comes back
        Migration.reportBridge(applicationContext)
        setContent { BccTheme { Surface(color = MaterialTheme.colorScheme.surface) { Root(api) } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        ServerLink.opened(intent)
        Alerts.opened(this, intent)
    }
}

enum class Tab(val label: String, val on: ImageVector, val off: ImageVector) {
    FILES("Meine Dateien", Icons.Filled.Folder, Icons.Outlined.Folder),
    FAMILY("Familie", Icons.Filled.Groups, Icons.Outlined.Groups),
    BACKUP("Handy-Backup", Icons.Filled.PhoneAndroid, Icons.Outlined.PhoneAndroid),
    TRASH("Papierkorb", Icons.Filled.Delete, Icons.Outlined.Delete),
}

@Composable
fun AppRoot(api: NasApi) {
    val c = LocalContext.current
    val prefs = remember { SyncPrefs(c) }
    var user by remember { mutableStateOf(if (prefs.token != null) prefs.user else null) }
    val loggedOut by NasApi.loggedOut.collectAsState()
    LaunchedEffect(loggedOut) { if (loggedOut > 0 && prefs.token == null) user = null }     // the count stays: signed in again since then is fine
    AnimatedContent(targetState = user, label = "root",
        transitionSpec = { (fadeIn(tween(300)) + scaleIn(spring(dampingRatio = 0.8f, stiffness = 300f), initialScale = 0.94f)) togetherWith fadeOut(tween(150)) }) { u ->
        if (u == null) LoginScreen(api) { user = it } else MainScreen(api, u) { user = null }
    }
}

// ------------------------------------------------------------------ login
/** Classic Android text field: password managers (autofill) work reliably with it. Styled like a Google filled field. */
@Composable
private fun NativeField(hint: String, password: Boolean, onChange: (String) -> Unit, onDone: () -> Unit = {}) {
    val fg = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val fill = MaterialTheme.colorScheme.surfaceContainerHighest.toArgb()
    val accent = MaterialTheme.colorScheme.primary.toArgb()
    AndroidView(modifier = Modifier.fillMaxWidth().height(58.dp), factory = { ctx ->
        EditText(ctx).apply {
            this.hint = hint
            setTextColor(fg)
            setHintTextColor(hintColor)
            isSingleLine = true
            textSize = 16f
            val d = ctx.resources.displayMetrics.density
            setPadding((20 * d).toInt(), 0, (20 * d).toInt(), 0)
            val shape = GradientDrawable().apply { setColor(fill); cornerRadius = 18 * d; setStroke((2 * d).toInt(), fill) }
            background = shape
            setOnFocusChangeListener { _, focused -> shape.setStroke((2 * d).toInt(), if (focused) accent else fill) }
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            if (password) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                typeface = Typeface.DEFAULT // Android stellt Passwortfelder sonst auf Schreibmaschinenschrift
                setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
                imeOptions = EditorInfo.IME_ACTION_DONE
                setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { onDone(); true } else false }
            } else {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setAutofillHints(View.AUTOFILL_HINT_USERNAME)
                imeOptions = EditorInfo.IME_ACTION_NEXT
            }
            doAfterTextChanged { onChange(it?.toString() ?: "") }
        }
    })
}

@Composable
fun LoginScreen(api: NasApi, onDone: (String) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var server by remember { mutableStateOf(Server.host) }
    var editServer by remember { mutableStateOf(server.isEmpty()) }
    var code by remember { mutableStateOf("") }               // of the server, from its QR code
    val link by ServerLink.server.collectAsState()
    LaunchedEffect(link) { link?.let { server = it.first; code = it.second; error = null; ServerLink.server.value = null } }
    var newServer by remember { mutableStateOf<java.security.cert.X509Certificate?>(null) }   // not known yet: asks for its code
    val submit: () -> Unit = {
        if (!busy && name.isNotBlank() && pin.isNotBlank()) {
            busy = true; error = null
            scope.launch {
                try {
                    Server.set(c, server)   // the server's address in the home network (router may give it another one)
                    val u = api.login(name.trim().lowercase(), pin)
                    try { c.getSystemService(AutofillManager::class.java)?.commit() } catch (_: Exception) {}  // offer to save in the password manager
                    SyncJob.schedule(c)
                    onDone(u)
                } catch (e: ApiException) {
                    error = e.message
                } catch (e: IllegalArgumentException) {
                    error = if (server.isBlank()) "Scanne zuerst den QR-Code vom Server oder gib seine Adresse ein." else "Die Server-Adresse stimmt nicht (z. B. 192.168.178.20)."; editServer = true
                } catch (e: java.io.IOException) {
                    if (e is javax.net.ssl.SSLException) newServer = withContext(Dispatchers.IO) { ServerTrust.unknown(c, Server.host) }
                    if (newServer == null) error = "Server ${Server.host} nicht erreichbar. Bist du im Heim-WLAN oder ist das VPN an? " +
                        "Die Adresse zeigt der Router in seiner Geräteliste."
                    editServer = true
                } catch (e: Exception) {
                    error = "Fehler in der App: ${e.javaClass.simpleName} – ${e.message}"
                    Reports.send(c, "login", e)
                }
                busy = false
            }
        }
    }
    newServer?.let { ca ->
        NewServerDialog(ca, code, onTrusted = { newServer = null; submit() }, onDismiss = { newServer = null; error = it })
    }
    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
        // scrolls when the keyboard leaves too little room (otherwise the button gets squashed)
        Column(Modifier.widthIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Appear(from = 0.5f) {
                Box(Modifier.size(84.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Folder, null, Modifier.size(38.dp), tint = MaterialTheme.colorScheme.onPrimary)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("Willkommen", style = MaterialTheme.typography.displaySmall)
            Text("Melde dich mit deinem Namen und deiner PIN an.", style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            ScanServerButton(!busy) { address, qr -> server = address; code = qr; error = null }
            NativeField("Benutzername", false, { name = it })
            NativeField("PIN oder Passwort", true, { pin = it }) { submit() }
            AnimatedVisibility(editServer, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                OutlinedTextField(server, { server = it.trim(); code = "" }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Server-Adresse") }, supportingText = { Text("Zeigt der Router in seiner Geräteliste, z. B. 192.168.178.20") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done))
            }
            if (!editServer) TextButton({ editServer = true }) { Text("Server: $server · ändern") }
            AnimatedVisibility(error != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Text(error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(4.dp))
            Button(onClick = submit, shapes = ButtonDefaults.shapes(), enabled = !busy && name.isNotBlank() && pin.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(56.dp)) {
                AnimatedContent(busy, label = "login") { b ->
                    if (b) LoadingIndicator(Modifier.size(32.dp), color = LocalContentColor.current)
                    else Text("Anmelden", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

// ------------------------------------------------------------------ main frame
@Composable
fun MainScreen(api: NasApi, me: String, onLogout: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme
    var tab by remember { mutableStateOf(Tab.FILES) }
    val paths = remember { mutableStateMapOf(Tab.FILES to "", Tab.FAMILY to "Familie", Tab.BACKUP to "") }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var account by rememberSaveable { mutableStateOf(false) }
    var fabOpen by remember { mutableStateOf(false) }
    var mkdir by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<Item, String>?>(null) }
    val uploads by Uploads.jobs.collectAsState()

    // "Handy-Backup" only appears when this phone backs up folders or backups exist on the NAS
    var hasBackups by remember { mutableStateOf(SyncPrefs(c).folders.isNotEmpty()) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            hasBackups = SyncPrefs(c).folders.isNotEmpty() || try { api.backups("").isNotEmpty() } catch (e: Exception) { hasBackups }
        }
    }
    val tabs = Tab.entries.filter { it != Tab.BACKUP || hasBackups }
    if (tab !in tabs) tab = Tab.FILES
    val current = paths[tab] ?: ""
    fun rootOf(t: Tab) = if (t == Tab.FAMILY) "Familie" else ""
    LaunchedEffect(tab, searching) { fabOpen = false }

    // back: close the menu / search, go up one folder, then back to "Meine Dateien"
    val canGoBack = fabOpen || searching || current != rootOf(tab) || tab != Tab.FILES
    fun goBack() {
        when {
            fabOpen -> fabOpen = false
            searching -> { searching = false; query = "" }
            tab != Tab.TRASH && current != rootOf(tab) -> paths[tab] = parentPath(current)
            else -> tab = Tab.FILES
        }
    }
    // predictive back (Android 14+): while swiping back the page shrinks and rounds off, then springs back
    var backProgress by remember { mutableFloatStateOf(0f) }
    var backFromLeft by remember { mutableStateOf(true) }
    PredictiveBackHandler(enabled = canGoBack) { events ->
        try {
            events.collect { e -> backProgress = e.progress; backFromLeft = e.swipeEdge == BackEventCompat.EDGE_LEFT }
            goBack()
        } finally {
            backProgress = 0f
        }
    }
    val backSpec: AnimationSpec<Float> = if (backProgress == 0f) spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow) else snap()
    val back by animateFloatAsState(backProgress, backSpec, label = "back")

    VpnAutoSetup(api)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) Uploads.add(api, c, current, uris)
    }
    val showFab = !searching && (tab == Tab.FILES || tab == Tab.FAMILY)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = { TopBar(searching, query, me, { query = it }, { searching = true }, { searching = false; query = "" }, { account = true }) },
        bottomBar = {
            PillBar(tabs.map { PillItem(it.label, it.off, it.on) }, if (searching) -1 else tabs.indexOf(tab), { i ->
                val t = tabs[i]
                searching = false
                if (tab == t) paths[t] = rootOf(t) else tab = t
            })
        },
        floatingActionButton = {
            // Material 3 Expressive FAB menu: the + turns into an x and the choices fly out above it
            FloatingActionButtonMenu(expanded = fabOpen, button = {
                ToggleFloatingActionButton(checked = fabOpen, onCheckedChange = { fabOpen = it },
                    modifier = Modifier.animateFloatingActionButton(visible = showFab || fabOpen, alignment = Alignment.BottomEnd)) {
                    val icon by remember { derivedStateOf { if (checkedProgress > 0.5f) Icons.Filled.Close else Icons.Filled.Add } }
                    Icon(rememberVectorPainter(icon), if (fabOpen) "Schließen" else "Neu", Modifier.animateIcon({ checkedProgress }))
                }
            }) {
                FloatingActionButtonMenuItem(onClick = { fabOpen = false; mkdir = true }, text = { Text("Neuer Ordner") },
                    icon = { Icon(Icons.Filled.CreateNewFolder, null) })
                FloatingActionButtonMenuItem(onClick = { fabOpen = false; pick.launch("*/*") }, text = { Text("Dateien hochladen") },
                    icon = { Icon(Icons.Filled.UploadFile, null) })
            }
        },
    ) { pad ->
        // the lists run on below the floating bar and keep the space themselves
        CompositionLocalProvider(LocalBottomSpace provides pad.calculateBottomPadding()) {
        Box(Modifier.padding(top = pad.calculateTopPadding()).fillMaxSize().graphicsLayer {
            // the spring bounces a little past 0 when it settles: a negative corner radius crashes Compose
            val p = back.coerceIn(0f, 1f)
            scaleX = 1f - 0.08f * p
            scaleY = 1f - 0.08f * p
            translationX = (if (backFromLeft) 1f else -1f) * 28.dp.toPx() * p
            shape = RoundedCornerShape(32.dp * p)
            clip = p > 0f
        }) {
            // switching tabs: Google's "fade through"; opening folders: slide sideways on springs
            AnimatedContent(targetState = if (searching) "search" else tab.name, label = "tab",
                transitionSpec = {
                    (fadeIn(tween(220, delayMillis = 90)) + scaleIn(tween(220, delayMillis = 90), initialScale = 0.92f)) togetherWith fadeOut(tween(90))
                }) { screen ->
                when {
                    screen == "search" -> SearchScreen(api, query) { item, p ->
                        if (item.dir) {
                            val t = if (p == "Familie" || p.startsWith("Familie/")) Tab.FAMILY else Tab.FILES
                            tab = t; paths[t] = p; searching = false; query = ""
                        } else scope.launch { openItem(c, api, item, p) { preview = item to p } }
                    }
                    screen == Tab.TRASH.name -> TrashScreen(api)
                    screen == Tab.BACKUP.name -> BackupsScreen(api, paths[Tab.BACKUP] ?: "", onPreview = { i, pp -> preview = i to pp }) { paths[Tab.BACKUP] = it }
                    else -> {
                        val t = Tab.valueOf(screen)
                        val r = rootOf(t)
                        AnimatedContent(targetState = paths[t] ?: r, label = "folder", transitionSpec = {
                            val deeper = targetState.length > initialState.length
                            (slideInHorizontally(motion.defaultSpatialSpec()) { w -> if (deeper) w / 4 else -w / 4 } + fadeIn(motion.defaultEffectsSpec())) togetherWith
                                (slideOutHorizontally(motion.defaultSpatialSpec()) { w -> if (deeper) -w / 4 else w / 4 } + fadeOut(motion.fastEffectsSpec()))
                        }) { p ->
                            FilesScreen(api, me, p, r, onNavigate = { paths[t] = it }, onPreview = { i, pp -> preview = i to pp })
                        }
                    }
                }
            }
            // tap outside the open FAB menu closes it
            AnimatedVisibility(visible = fabOpen, enter = fadeIn(), exit = fadeOut()) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.25f))
                    .clickable(interactionSource = null, indication = null) { fabOpen = false })
            }
            AnimatedVisibility(visible = uploads.isNotEmpty(), modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
                // next to the + button, not below it
                UploadPanel(uploads, Modifier.padding(start = 16.dp, end = if (showFab) 96.dp else 16.dp, top = 12.dp, bottom = 16.dp + LocalBottomSpace.current))
            }
        }
        }
    }

    KeyPrompts(api, me)
    if (account) AccountSheet(api, me, { account = false }) { action(c) { api.logout(); forgetPerson(c); onLogout() } }
    if (mkdir) TextDialog("Neuer Ordner", "", "Erstellen", { mkdir = false }) { name ->
        api.mkdir(current, name); toast(c, "Ordner „$name“ erstellt."); Uploads.version.value++
    }
    UpdateDialog(api)
    preview?.let { (item, p) ->
        when (kindOf(item)) {
            Kind.VIDEO, Kind.AUDIO -> MediaViewer(api, item, p) { preview = null }
            Kind.TABLE -> TableViewer(api, item, p) { preview = null }
            else -> ImageViewer(api, item, p) { preview = null }
        }
    }
}

/** Google-style search bar: a big pill with the account picture at the end. */
@Composable
private fun TopBar(searching: Boolean, query: String, me: String, onQuery: (String) -> Unit, onOpenSearch: () -> Unit, onClose: () -> Unit, onAccount: () -> Unit) {
    val focus = remember { FocusRequester() }
    val source = remember { MutableInteractionSource() }
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(onClick = onOpenSearch, enabled = !searching, shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            interactionSource = source, modifier = Modifier.weight(1f).height(56.dp).pressScale(source, 0.98f)) {
            AnimatedContent(searching, label = "searchbar", transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) }) { s ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp)) {
                    if (s) {
                        IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") }
                        TextField(query, onQuery, placeholder = { Text("In NAS suchen") }, singleLine = true,
                            modifier = Modifier.weight(1f).focusRequester(focus),
                            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
                        AnimatedVisibility(query.isNotEmpty(), enter = scaleIn() + fadeIn(), exit = fadeOut()) {
                            IconButton(onClick = { onQuery("") }) { Icon(Icons.Filled.Close, "Leeren") }
                        }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    } else {
                        Spacer(Modifier.width(14.dp))
                        Icon(Icons.Filled.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(14.dp))
                        Text("In NAS suchen", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                        IconButton(onClick = onAccount) { Avatar(me) }
                    }
                }
            }
        }
    }
}

@Composable
private fun UploadPanel(jobs: List<Uploads.Job>, modifier: Modifier) {
    val active = jobs.count { it.state == "läuft" || it.state == "wartet" }
    val failed = jobs.count { it.state == "fehler" }
    val total = jobs.sumOf { it.size }.coerceAtLeast(1)
    val done = jobs.sumOf { if (it.state == "fertig") it.size else it.done }
    val progress by animateFloatAsState(done.toFloat() / total, spring(dampingRatio = 1f, stiffness = Spring.StiffnessLow), label = "upload")
    Surface(shape = RoundedCornerShape(24.dp), shadowElevation = 8.dp, color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable(enabled = active == 0) { Uploads.clear() }) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Text(when {
                active > 0 -> "$active Upload${if (active > 1) "s" else ""} · ${done * 100 / total} %"
                failed > 0 -> "$failed fehlgeschlagen: ${jobs.first { it.state == "fehler" }.error} (tippen zum Schließen)"
                else -> "Uploads fertig (tippen zum Schließen)"
            }, style = MaterialTheme.typography.titleSmall)
            if (active > 0) LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
        }
    }
}

// ------------------------------------------------------------------ search, trash, backups
@Composable
private fun SearchScreen(api: NasApi, query: String, onOpen: (Item, String) -> Unit) {
    var results by remember { mutableStateOf<List<Item>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(query) {
        results = null; error = null
        if (query.trim().length < 2) return@LaunchedEffect
        delay(300)
        results = try { api.search(query.trim()) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; error = errorText(e); emptyList() }
    }
    val list = results          // read once: the list builds its rows later, the state may change meanwhile
    val screen = when {
        query.trim().length < 2 -> "hint"
        list == null -> "loading"
        error != null -> "error"
        list.isEmpty() -> "empty"
        else -> "list"
    }
    AnimatedContent(targetState = screen, label = "search", transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }) { st ->
        when (st) {
            "hint" -> EmptyState(Icons.Filled.Search, "Wonach suchst du?", "Durchsucht deine Dateien und den Familienordner nach Namen.")
            "loading" -> Loading()
            "error" -> ErrorState(error)
            "empty" -> EmptyState(Icons.Filled.Search, "Nichts gefunden", "Keine Datei enthält „$query“.")
            else -> {
                val xs = list.orEmpty()
                LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 16.dp + LocalBottomSpace.current), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    itemsIndexed(xs, key = { _, it -> it.path ?: it.name }) { i, it ->
                        val p = it.path ?: it.name
                        Segment(i, xs.size, Modifier.animateItem(), onClick = { onOpen(it, p) }) {
                            FileThumb(api, it, p)
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                Text(parentPath(p).ifEmpty { "Meine Dateien" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Big page title with a short line below (Trash, Handy-Backup). */
@Composable
private fun PageTitle(title: String, sub: String, modifier: Modifier = Modifier, action: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        action?.invoke()
    }
}

/** Emptying a big trash takes a while and goes on when the page is left: coming back shows that it is still running. */
private val trashBusy = MutableStateFlow(false)

@Composable
private fun TrashScreen(api: NasApi) {
    val c = LocalContext.current
    val busy by trashBusy.collectAsState()
    val keyState by BccKeys.state.collectAsState()
    var error by remember { mutableStateOf<String?>(null) }
    var data by remember { mutableStateOf<Pair<List<TrashItem>, Int>?>(null) }
    var confirm by remember { mutableStateOf<TrashItem?>(null) }
    var emptyAll by remember { mutableStateOf(false) }
    LaunchedEffect(busy, keyState) {
        if (busy) return@LaunchedEffect
        try { data = api.trash(); error = null } catch (e: CancellationException) { throw e } catch (e: Exception) {
            // key still loading (app just started): keep "loading", like the file list
            val keyPending = e is ApiException && e.code == 423 && (keyState == BccKeys.State.OFF || keyState == BccKeys.State.LOADING)
            if (data == null && !keyPending) error = errorText(e)
        }
    }
    fun act(ok: String, block: suspend () -> Unit) {
        if (!trashBusy.compareAndSet(false, true)) return          // one at a time (double tap)
        action(c) { try { block(); toast(c, ok) } finally { trashBusy.value = false } }
    }
    val d = data
    Column {
        PageTitle("Papierkorb", "Gelöschtes bleibt ${d?.second ?: 30} Tage hier.") {
            AnimatedVisibility(!d?.first.isNullOrEmpty(), enter = scaleIn() + fadeIn(), exit = fadeOut()) {
                TextButton(onClick = { emptyAll = true }, enabled = !busy) { Text("Leeren", color = if (busy) Color.Unspecified else MaterialTheme.colorScheme.error) }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 8.dp))
        when {
            d == null && error != null -> ErrorState(error)
            d == null -> Loading()
            d.first.isEmpty() -> EmptyState(Icons.Filled.Delete, "Der Papierkorb ist leer")
            else -> LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp + LocalBottomSpace.current), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                itemsIndexed(d.first, key = { _, it -> it.id }) { i, t ->
                    Segment(i, d.first.size, Modifier.animateItem(), padding = PaddingValues(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
                        KindIcon(Item(t.name, t.dir, t.size, 0, null, null, null))
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            Text("aus „${t.from.ifEmpty { "Meine Dateien" }}“ · ${relTime(t.deletedAt)}" + if (!t.dir) " · ${bytes(t.size)}" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                        }
                        IconButton(onClick = { act("„${t.name}“ wiederhergestellt.") { api.restore(t.id) } }, enabled = !busy) { Icon(Icons.Filled.Restore, "Wiederherstellen") }
                        IconButton(onClick = { confirm = t }, enabled = !busy) { Icon(Icons.Filled.DeleteForever, "Endgültig löschen") }
                    }
                }
            }
        }
    }
    confirm?.let { t -> ConfirmDialog("Endgültig löschen?", "„${t.name}“ wird endgültig gelöscht. Das kann nicht rückgängig gemacht werden.", "Endgültig löschen",
        { confirm = null }) { act("Endgültig gelöscht.") { api.purge(t.id) } } }
    if (emptyAll) ConfirmDialog("Papierkorb leeren?", "Alle ${d?.first?.size ?: 0} Elemente werden endgültig gelöscht.", "Endgültig löschen",
        { emptyAll = false }) { act("Papierkorb geleert.") { api.emptyTrash() } }
}

@Composable
private fun BackupsScreen(api: NasApi, path: String, onPreview: (Item, String) -> Unit, onNavigate: (String) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember(path) { mutableStateOf<List<Item>?>(null) }
    var error by remember(path) { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var deleting by remember { mutableStateOf<Item?>(null) }
    val keys by BccKeys.state.collectAsState()             // unlocked meanwhile: load again
    LaunchedEffect(path, reload, keys) {
        try { items = api.backups(path); error = null } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; error = errorText(e) }
    }
    Column {
        PageTitle("Handy-Backup", if (path.isEmpty()) "Fotos und Ordner, die die App von deinen Handys sichert." else path)
        val list = items
        when {
            list == null && error != null -> ErrorState(error)
            list == null -> Loading()
            list.isEmpty() -> EmptyState(Icons.Filled.PhoneAndroid, if (path.isEmpty()) "Noch kein Handy-Backup" else "Dieser Ordner ist leer",
                if (path.isEmpty()) "Oben rechts auf dein Bild tippen › Backup & Foto-Sync." else null)
            else -> LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp + LocalBottomSpace.current), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                itemsIndexed(list, key = { _, it -> it.name }) { i, it ->
                    val p = joinPath(path, it.name)
                    val open: () -> Unit = {
                        if (it.dir) onNavigate(p) else scope.launch { openItem(c, api, it, "Handy-Backup/$p", api.backupFileUrl(p)) { onPreview(it, "Handy-Backup/$p") } }
                    }
                    Segment(i, list.size, Modifier.animateItem(), padding = PaddingValues(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        onClick = open, onLongClick = { deleting = it }) {
                        FileThumb(api, it, "Handy-Backup/$p")
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            Text(relTime(it.mtime) + if (!it.dir) " · ${bytes(it.size)}" else "", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        BackupMenu(it, onOpen = open, onDownload = {
                            action(c, "Download fehlgeschlagen: ") { api.download(api.backupFileUrl(p), it.name, it.mime); toast(c, "In „Downloads“ gespeichert") }
                        }, onDelete = { deleting = it })
                    }
                }
            }
        }
    }
    deleting?.let { d ->
        val whole = path.isEmpty() && d.dir
        ConfirmDialog("In den Papierkorb?",
            (if (whole) "Das ganze Backup von „${d.name}“ wird" else "„${d.name}“ wird") + " in den Papierkorb verschoben und nach 30 Tagen endgültig gelöscht." +
                (if (d.dir) " Schon gesicherte Fotos lädt das Handy nicht noch einmal hoch." else ""),
            "Löschen", { deleting = null }) {
            deleting = null
            action(c) { api.delete(listOf("Handy-Backup/" + joinPath(path, d.name))); toast(c, "In den Papierkorb verschoben."); reload++ }
        }
    }
}

/** ⋮ menu of a Handy-Backup row: open, download (files), move to the trash. */
@Composable
private fun BackupMenu(item: Item, onOpen: () -> Unit, onDownload: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "Aktionen") }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(16.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
            DropdownMenuItem(text = { Text(if (item.dir) "Öffnen" else "Öffnen / Vorschau") }, leadingIcon = { Icon(Icons.Filled.ChevronRight, null) },
                onClick = { open = false; onOpen() })
            if (!item.dir) DropdownMenuItem(text = { Text("Herunterladen") }, leadingIcon = { Icon(Icons.Filled.Download, null) },
                onClick = { open = false; onDownload() })
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            DropdownMenuItem(text = { Text("In den Papierkorb", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error) }, onClick = { open = false; onDelete() })
        }
    }
}

// ------------------------------------------------------------------ picture viewer
/** Full-screen picture: pinch to zoom, double tap zooms in/out on a spring, single tap hides the bar. */
@Composable
private fun ImageViewer(api: NasApi, item: Item, path: String, onClose: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val scale = remember { Animatable(1f) }
    val off = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    var bars by remember { mutableStateOf(true) }
    var state by remember { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }
    var attempt by remember { mutableIntStateOf(0) }
    FullScreen(onClose) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            Appear(Modifier.fillMaxSize(), from = 0.9f) {
                key(attempt) { AsyncImage(onState = { state = it }, model = coil.request.ImageRequest.Builder(c).data(api.thumbUrl(path, 2048)).crossfade(300)
                    .diskCachePolicy(coil.request.CachePolicy.DISABLED).build(),      // the original: so large that it would push out the previews
                    contentDescription = item.name, contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = { bars = !bars }, onDoubleTap = { at ->
                                scope.launch {
                                    val zoomIn = scale.value < 1.05f
                                    val target = if (zoomIn) (Offset(size.width / 2f, size.height / 2f) - at) * 1.5f else Offset.Zero
                                    launch { off.animateTo(target, spring(dampingRatio = 0.8f, stiffness = 300f)) }
                                    scale.animateTo(if (zoomIn) 2.5f else 1f, spring(dampingRatio = 0.8f, stiffness = 300f))
                                }
                            })
                        }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scope.launch {
                                    val s = (scale.value * zoom).coerceIn(1f, 6f)
                                    scale.snapTo(s)
                                    off.snapTo(if (s <= 1f) Offset.Zero else off.value + pan)
                                }
                            }
                        }
                        .graphicsLayer { scaleX = scale.value; scaleY = scale.value; translationX = off.value.x; translationY = off.value.y }) }
            }
            when (val s = state) {
                is AsyncImagePainter.State.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                is AsyncImagePainter.State.Error -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val why = s.result.throwable
                    Text(if (why is java.io.IOException) errorText(why) else "Dieses Bild kann das Handy hier nicht zeigen.", color = Color.White, textAlign = TextAlign.Center)
                    TextButton(onClick = { attempt++ }, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) { Text("Erneut versuchen") }
                }
                else -> {}
            }
            AnimatedVisibility(bars, enter = fadeIn() + slideInVertically { -it }, exit = fadeOut() + slideOutVertically { -it }) {
                Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xAA000000), Color.Transparent))).statusBarsPadding().padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Schließen", tint = Color.White) }
                    Text(item.name, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = {
                        action(c, "Download fehlgeschlagen: ") { api.download(api.fileUrl(path), item.name, item.mime); toast(c, "Original in „Downloads“ gespeichert") }
                    }) { Icon(Icons.Filled.Download, "Original herunterladen", tint = Color.White) }
                }
            }
        }
    }
}


/** Travel VPN (FRITZ!Box WireGuard) inside the BCC app: set up by QR code, automatic, repairs itself after IP changes. */
@Composable
fun VpnDialog(onClose: () -> Unit) {
    val c = LocalContext.current
    var configured by remember { mutableStateOf(HomeVpn.configured(c)) }
    var auto by remember { mutableStateOf(HomeVpn.auto(c)) }
    var note by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf(HomeVpn.status) }
    var confirmRemove by remember { mutableStateOf(false) }
    LaunchedEffect(configured) { while (true) { status = HomeVpn.status; kotlinx.coroutines.delay(1500) } }
    val consent = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        if (HomeVpn.consentIntent(c) == null) Alerts.start(c) else note = "Ohne diese Erlaubnis kann die App kein VPN aufbauen."
    }
    fun afterSetup() {
        configured = true; auto = true
        val i = HomeVpn.consentIntent(c)
        if (i != null) consent.launch(i) else Alerts.start(c)
        val pm = c.getSystemService(android.os.PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(c.packageName)) try {
            c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + c.packageName)))
        } catch (e: Exception) { }
    }
    val scanner = rememberLauncherForActivityResult(ScanQr()) { text ->
        if (text == null) return@rememberLauncherForActivityResult
        val warn = HomeVpn.import(c, text)
        if (HomeVpn.configured(c)) { note = warn ?: "Eingerichtet. Unterwegs verbindet sich die App jetzt von selbst."; afterSetup() }
        else note = warn
    }
    fun scan() = scanner.launch(Unit)
    AlertDialog(onDismissRequest = onClose, title = { Text("Unterwegs-Zugang (VPN)") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!configured) {
                    Text("Damit erreichst du NAS, Verwaltung und Smart Home auch unterwegs – über das VPN deiner FRITZ!Box. " +
                        "Eine eigene VPN-App ist nicht nötig; das VPN läuft nur mit mobilen Daten, im WLAN bleibt es aus.")
                    Text("So geht's: FRITZ!Box › Internet › Freigaben › VPN (WireGuard) › „WireGuard-Verbindung hinzufügen“ › „Einzelgerät verbinden“. " +
                        "Den angezeigten QR-Code hier scannen. Oder der Admin hinterlegt den Zugang in der Verwaltung (Verbundene Geräte) – dann richtet sich die App zu Hause von selbst ein.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text("Status: $status", fontWeight = FontWeight.SemiBold)
                    HomeVpn.endpoint(c)?.let { Text("FRITZ!Box: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Automatisch (mobile Daten an, WLAN aus)", Modifier.weight(1f))
                        Switch(checked = auto, onCheckedChange = { auto = it; HomeVpn.setAuto(c, it); Alerts.start(c) },
                            thumbContent = if (auto) ({ Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null)
                    }
                    Text("Nur der Zugriff aufs Heimnetz läuft über das VPN, das übrige Internet direkt. Nach dem nächtlichen IP-Wechsel verbindet die App von selbst neu. " +
                        "Von Hand: Kachel „BCC VPN“ in den Schnelleinstellungen (oben herunterwischen, Stift-Symbol zum Hinzufügen) – an oder aus bis zum nächsten Netzwechsel, auch im fremden WLAN.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                note?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            val ask = if (configured) HomeVpn.consentIntent(c) else null
            if (ask != null) TextButton(onClick = { consent.launch(ask) }) { Text("VPN erlauben") }
            else TextButton(onClick = { scan() }) { Text(if (configured) "Neu einrichten (QR)" else "QR-Code scannen") }
        },
        dismissButton = {
            Row {
                if (configured) TextButton(onClick = { confirmRemove = true }) { Text("Entfernen") }
                TextButton(onClick = onClose) { Text("Schließen") }
            }
        })
    if (confirmRemove) ConfirmDialog("Unterwegs-Zugang entfernen?", "Das VPN wird getrennt und die Einrichtung gelöscht. In der FRITZ!Box kannst du das Gerät danach auch entfernen.",
        "Entfernen", { confirmRemove = false }) { HomeVpn.remove(c); configured = false; Alerts.start(c) }
}


/** Picks up a VPN profile the admin left in the Verwaltung (no QR code needed) and asks for the VPN permission. */
@Composable
private fun VpnAutoSetup(api: NasApi) {
    val c = LocalContext.current
    var ask by remember { mutableStateOf<String?>(null) }   // text of the dialog, null = no dialog
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            if (HomeVpn.configured(c)) return@repeatOnLifecycle
            val conf = try { api.vpnClaim() } catch (e: Exception) { null } ?: return@repeatOnLifecycle
            val warn = HomeVpn.import(c, conf)
            if (HomeVpn.configured(c)) ask = "Der Unterwegs-Zugang (VPN) wurde vom Server eingerichtet. Unterwegs erreichst du NAS und Smart Home " +
                "jetzt automatisch über mobile Daten, im WLAN bleibt das VPN aus.\n\nAndroid fragt gleich, ob die BCC-App ein VPN aufbauen darf – bitte erlauben." +
                (warn?.let { "\n\n$it" } ?: "")
        }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { Alerts.start(c) }
    ask?.let { text ->
        AlertDialog(onDismissRequest = {}, title = { Text("Unterwegs-Zugang eingerichtet") }, text = { Text(text) },
            confirmButton = {
                TextButton(onClick = {
                    ask = null
                    val i = HomeVpn.consentIntent(c)
                    if (i != null) consent.launch(i) else Alerts.start(c)
                    val pm = c.getSystemService(android.os.PowerManager::class.java)
                    if (!pm.isIgnoringBatteryOptimizations(c.packageName)) try {
                        c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + c.packageName)))
                    } catch (e: Exception) { }
                }) { Text("Weiter") }
            })
    }
}
