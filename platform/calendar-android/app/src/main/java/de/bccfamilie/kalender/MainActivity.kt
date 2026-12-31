package de.bccfamilie.kalender

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CalendarViewDay
import androidx.compose.material.icons.filled.CalendarViewWeek
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** What a launch asks for: new event (shortcut), open an event (notification), import an .ics. */
sealed interface Ask {
    data object New : Ask
    data class Open(val id: String, val day: Long?) : Ask
    data class Import(val uri: Uri) : Ask
}

class MainActivity : ComponentActivity() {
    private val ask = MutableStateFlow<Ask?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Store.init(this)
        if (savedInstanceState == null) handle(intent)       // made anew by Android: what was asked for is done already
        ThemeMode.load(Store.prefs())
        setContent {
            val dark = ThemeMode.isDark()
            LaunchedEffect(dark) {
                // status/navigation bar icons follow the chosen design, not only the system
                val bar = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(bar, bar)
            }
            BccTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { Root(ask) } }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { if (Secure.identity(this@MainActivity) != null) Store.sync() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        i ?: return
        ask.value = when {
            i.action == "de.bccfamilie.kalender.NEW" -> Ask.New
            i.action == Intent.ACTION_VIEW && i.data != null -> Ask.Import(i.data!!)
            i.hasExtra("event") -> Ask.Open(i.getStringExtra("event")!!, if (i.hasExtra("day")) i.getLongExtra("day", 0) else null)
            else -> ask.value
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun noSpace(e: Throwable) = generateSequence(e) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }

@Composable
private fun Root(ask: MutableStateFlow<Ask?>) {
    val c = LocalContext.current
    val loaded by stateOf { it.loaded }
    var unlocked by remember { mutableStateOf(Secure.identity(c) != null) }
    LaunchedEffect(Unit) { Store.load() }
    LaunchedEffect(loaded) { if (loaded) unlocked = Secure.identity(c) != null }
    when {
        !loaded -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(64.dp)) }
        !unlocked -> SetupScreen { unlocked = true }
        else -> CalendarScreen(ask) { unlocked = false }
    }
}

/** One part of the state: only a change of this part redraws, not every step of a sync. */
@Composable
private fun <T> stateOf(part: (State) -> T): androidx.compose.runtime.State<T> =
    remember { Store.state.map(part).distinctUntilChanged() }.collectAsState(part(Store.state.value))

/** For sheets and dialogs that need the whole state: only they are redrawn with it. */
@Composable
private fun WithState(content: @Composable (State) -> Unit) {
    val s by Store.state.collectAsState()
    content(s)
}

private val VIEWS = listOf("agenda" to "Terminübersicht", "day" to "Tag", "week" to "Woche", "month" to "Monat")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CalendarScreen(askFlow: MutableStateFlow<Ask?>, onLoggedOut: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val p = Store.prefs()
    val me = Secure.user(c) ?: ""
    val d by stateOf { it.shown }
    var view by remember { mutableStateOf(p.getString("view", "month") ?: "month") }
    var anchor by remember { mutableStateOf(LocalDate.now()) }
    var reset by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf(LocalDate.now()) }
    var settingsVer by remember { mutableIntStateOf(0) }
    val weekNumbers = remember(settingsVer) { p.getBoolean("weekNumbers", false) }
    val hideWeekend = remember(settingsVer) { p.getBoolean("hideWeekend", false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<Inst?>(null) }
    var editing by remember { mutableStateOf<Pair<Ev, Inst?>?>(null) }      // (draft, edited instance or null = new)
    var isNew by remember { mutableStateOf(false) }
    var scopeAsk by remember { mutableStateOf<Pair<String, (Scope) -> Unit>?>(null) }
    var scopeAllowThis by remember { mutableStateOf(true) }
    var calSheet by remember { mutableStateOf<String?>(null) }
    var account by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var trash by remember { mutableStateOf(false) }
    var newCal by remember { mutableStateOf(false) }
    var importInto by remember { mutableStateOf<Pair<String, String>?>(null) }   // (ics text, suggested name) waiting for a calendar
    var importTarget by remember { mutableStateOf<Cal?>(null) }
    var exportCal by remember { mutableStateOf<Cal?>(null) }
    var keyChange by remember { mutableStateOf<KeyChange?>(null) }
    val snack = remember { SnackbarHostState() }
    val drawer = rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
    val timeScroll = rememberScrollState()
    val density = LocalDensity.current
    val texts = rememberTexts()

    // today's date and the red line of the week and day view move on by themselves
    val life = LocalLifecycleOwner.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(life) {
        life.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                today = LocalDate.now()
                if (Store.state.value.shown.zone != ZoneId.systemDefault()) Store.load()       // the phone is in another time zone now
                delay(60_000 - now % 60_000)
            }
        }
    }

    LaunchedEffect(Unit) {
        // reminders need this permission on Android 13+
        if (Build.VERSION.SDK_INT >= 33 && !Notify.allowed(c) && !p.getBoolean("askedNotify", false)) {
            p.edit().putBoolean("askedNotify", true).apply()
            (c as? ComponentActivity)?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        timeScroll.scrollTo(with(density) { (52.dp * 7).roundToPx() })
    }
    LaunchedEffect(Unit) { Store.messages.collect { snack.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long) } }

    // views opened from another view (month -> day): the back button returns there
    val backStack = remember { mutableStateListOf<Pair<String, LocalDate>>() }
    fun go(d: LocalDate, v: String = view, push: Boolean = false) {
        if (push && v != view) backStack += view to selected
        view = v; p.edit().putString("view", v).apply()
        anchor = d; selected = d; reset++
    }

    fun newEvent(day: LocalDate, hour: Int? = null) {
        val s = Store.state.value
        val cal = s.writable.firstOrNull { it.owner == me && !it.family } ?: s.writable.firstOrNull()
        if (cal == null) { scope.launch { snack.showSnackbar("Kein Kalender zum Eintragen da.") }; return }
        val lastCal = p.getString("lastCal", null)?.takeIf { id -> s.writable.any { it.id == id } } ?: cal.id
        val now = LocalTime.now()
        val h = hour ?: if (day == LocalDate.now()) (now.hour + 1).coerceAtMost(23) else 9
        val start = day.atTime(h, 0).atZone(Fmt.zone).toInstant().toEpochMilli()
        isNew = true
        editing = Ev(id = Ev.newId(), calendar = lastCal, start = start, end = start + 3_600_000, reminders = Reminder.defaults(false)) to null
    }

    fun afterChange(text: String) {
        scope.launch {
            if (snack.showSnackbar(text, actionLabel = "Rückgängig", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) Store.undo()
        }
    }

    fun save(draft: Ev, inst: Inst?) {
        val s = Store.state.value
        p.edit().putString("lastCal", draft.calendar).apply()
        if (inst == null || Series.seriesOf(inst, s.events) == null) {
            scope.launch { Store.put(draft) }
            editing = null
            afterChange(if (isNew) "Termin gespeichert" else "Termin geändert")
            return
        }
        val series = Series.seriesOf(inst, s.events)!!
        val calChanged = draft.calendar != series.calendar
        scopeAllowThis = !calChanged
        scopeAsk = "Serientermin speichern" to { sc ->
            scope.launch { Store.apply(Series.save(inst, draft, if (calChanged) Scope.ALL else sc, s.events)) }
            editing = null; scopeAsk = null
            afterChange("Termin geändert")
        }
    }

    fun delete(i: Inst) {
        val s = Store.state.value
        detail = null
        if (Series.seriesOf(i, s.events) == null) {
            scope.launch { Store.delete(i.ev) }
            afterChange("Termin gelöscht")
            return
        }
        scopeAllowThis = true
        scopeAsk = "Serientermin löschen" to { sc ->
            scope.launch { Store.apply(Series.delete(i, sc, s.events)) }
            scopeAsk = null
            afterChange("Gelöscht")
        }
    }

    // --- import / export
    suspend fun readText(uri: Uri): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val bytes = c.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val name = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Import"
        if (bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
            val out = mutableListOf<Pair<String, String>>()
            ZipInputStream(bytes.inputStream()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (!e.isDirectory && e.name.endsWith(".ics", true)) out += String(z.readBytes()) to e.name.substringAfterLast('/').removeSuffix(".ics")
                }
            }
            out
        } else listOf(String(bytes) to name)
    }

    suspend fun importFiles(files: List<Pair<String, String>>, target: Cal?) {
        var n = 0
        if (files.size == 1 && target != null) n = Store.importIcs(files[0].first, target.id)
        else for ((text, fname) in files) {
            val name = Ics.parse(text).name?.takeIf { it.isNotBlank() } ?: fname.substringBefore('_').ifBlank { "Import" }
            val existing = Store.state.value.cals.firstOrNull { it.owner == me && it.name == name && !it.local }
            val id = existing?.id ?: Store.createCalendar(name, PALETTE[(n / 7 + files.indexOf(text to fname)) % PALETTE.size].second)
            n += Store.importIcs(text, id)
        }
        snack.showSnackbar("$n Termine importiert – sie werden jetzt verschlüsselt hochgeladen.")
    }

    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val target = importTarget
        importTarget = null
        scope.launch {
            try {
                val files = readText(uri)
                if (files.isEmpty()) { snack.showSnackbar("Keine .ics-Datei gefunden."); return@launch }
                if (files.size == 1 && target == null) importInto = files[0] else importFiles(files, target)
            } catch (e: Exception) { snack.showSnackbar("Import fehlgeschlagen: ${e.message}") }
        }
    }
    /** Writes the file the person has chosen a place for. If that fails (no space left, drive gone) it says so and leaves no half file. */
    fun save(uri: Uri, done: String, data: () -> ByteArray) {
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    val bytes = data()
                    (c.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Der Ordner nimmt keine Datei an.")).use { it.write(bytes) }
                    done
                } catch (e: Exception) {
                    runCatching { DocumentsContract.deleteDocument(c.contentResolver, uri) }
                    if (noSpace(e)) "Nicht exportiert: Der Speicher ist voll." else "Nicht exportiert: ${e.message ?: "Die Datei ließ sich nicht schreiben."}"
                }
            }
            snack.showSnackbar(text)
        }
    }
    val saveIcs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/calendar")) { uri ->
        val cal = exportCal; exportCal = null
        if (uri == null || cal == null) return@rememberLauncherForActivityResult
        save(uri, "„${cal.name}“ exportiert") { Store.exportIcs(cal).toByteArray() }
    }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        save(uri, "Alle Kalender exportiert") {
            val buf = ByteArrayOutputStream()
            ZipOutputStream(buf).use { z ->
                val used = HashSet<String>()
                for (cal in Store.state.value.cals.filter { !it.local }) {
                    var n = cal.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "Kalender" }
                    while (!used.add(n)) n += "_"
                    z.putNextEntry(ZipEntry("$n.ics")); z.write(Store.exportIcs(cal).toByteArray()); z.closeEntry()
                }
            }
            buf.toByteArray()
        }
    }

    // --- launches from outside
    val ask by askFlow.collectAsState()
    LaunchedEffect(ask, d) {
        when (val a = ask) {
            Ask.New -> { askFlow.value = null; newEvent(selected) }
            is Ask.Import -> {
                askFlow.value = null       // restarts this effect, so the reading must not run inside it
                scope.launch {
                    try { val files = readText(a.uri); if (files.size == 1) importInto = files[0] else importFiles(files, null) }
                    catch (e: Exception) { snack.showSnackbar("Import fehlgeschlagen: ${e.message}") }
                }
            }
            is Ask.Open -> {
                val ev = Store.state.value.event(a.id) ?: return@LaunchedEffect
                askFlow.value = null
                val day = a.day?.let { Fmt.day(it) } ?: LocalDate.now()
                go(day, if (view == "agenda") "day" else view)
                detail = d.occurrence(ev.id, a.day ?: System.currentTimeMillis())
            }
            null -> {}
        }
    }
    val keyChanges by stateOf { it.keyChanges }
    LaunchedEffect(keyChanges) { if (keyChange == null) keyChange = keyChanges.firstOrNull() }

    BackHandler(backStack.isNotEmpty()) { val (v, was) = backStack.removeAt(backStack.lastIndex); go(if (v == "month") monthDay(selected, was, LocalDate.now()) else selected, v) }
    BackHandler(searching) { searching = false; query = "" }
    BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }

    // the same objects all the time, so that pages which didn't change are not built again
    val onDay = remember { { day: LocalDate -> go(day, "day", push = true) } }
    val onNew = remember { { day: LocalDate -> newEvent(day) } }
    val onSlot = remember { { day: LocalDate, hour: Int -> newEvent(day, hour) } }
    val onInst = remember { { i: Inst -> detail = i } }

    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                Text("BCC Kalender", Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
                for ((k, label) in VIEWS) NavigationDrawerItem(
                    icon = { Icon(when (k) { "agenda" -> Icons.Filled.ViewAgenda; "day" -> Icons.Filled.CalendarViewDay
                        "week" -> Icons.Filled.CalendarViewWeek; else -> Icons.Filled.CalendarMonth }, null) },
                    label = { Text(label) }, selected = view == k, onClick = { go(selected, k); scope.launch { drawer.close() } })
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Kalender", Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (cal in d.cals) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).clickable {
                    scope.launch { Store.setHidden(cal.id, cal.id !in d.hidden) }
                }.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(cal.id !in d.hidden, { v -> scope.launch { Store.setHidden(cal.id, !v) } },
                        colors = CheckboxDefaults.colors(checkedColor = Color(d.colorOf(cal.id)), uncheckedColor = Color(d.colorOf(cal.id)),
                            checkmarkColor = onColor(Color(d.colorOf(cal.id)))))
                    Text(cal.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { calSheet = cal.id }) { Icon(Icons.Filled.MoreVert, "Einstellungen von ${cal.name}") }
                }
                NavigationDrawerItem(icon = { Icon(Icons.Filled.Add, null) }, label = { Text("Neuer Kalender") }, selected = false, onClick = { newCal = true })
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                NavigationDrawerItem(icon = { Icon(Icons.Filled.Delete, null) }, label = { Text("Papierkorb") }, selected = false,
                    onClick = { trash = true; scope.launch { drawer.close() } })
                NavigationDrawerItem(icon = { Icon(Icons.Filled.Settings, null) }, label = { Text("Einstellungen") }, selected = false,
                    onClick = { settings = true; scope.launch { drawer.close() } })
                Spacer(Modifier.height(24.dp))
            }
        }
    }) {
        Scaffold(
            snackbarHost = { SnackbarHost(snack) },
            floatingActionButton = {
                if (!searching) FloatingActionButton(onClick = { newEvent(selected) }, shape = RoundedCornerShape(20.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer) { Icon(Icons.Filled.Add, "Neuer Termin") }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        ) { pad ->
            Column(Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
                TopBar(searching, { query }, me, { Fmt.title(view, selected) }, { selected }, today,
                    onMenu = { scope.launch { drawer.open() } }, onQuery = { query = it }, onSearch = { searching = true },
                    onClose = { searching = false; query = "" }, onToday = { go(LocalDate.now()) }, onAccount = { account = true },
                    onPickDate = { d -> go(d) })
                StatusLine { keyChange = it }
                Box(Modifier.weight(1f)) {
                    if (searching) SearchResults(d, { query }, today, texts) { detail = it }
                    else AnimatedContent(view to reset, label = "view", transitionSpec = { fadeIn() togetherWith fadeOut() }) { (v, _) ->
                        val start = remember { anchor }     // a view that is fading out stays where it was
                        if (v == "agenda") AgendaView(d, start, today, texts, onInst)
                        else Pages(v, start, d, today, { now }, { selected }, { if (transition.targetState == EnterExitState.Visible) selected = it },
                            weekNumbers, hideWeekend, timeScroll, { transition.currentState == EnterExitState.Visible && transition.targetState == EnterExitState.Visible },
                            texts, onDay, onNew, onSlot, onInst)
                    }
                }
            }
        }
    }

    // --- overlays
    AnimatedVisibility(editing != null, enter = slideInVertically { it / 3 } + fadeIn(), exit = slideOutVertically { it / 3 } + fadeOut()) {
        editing?.let { (draft, inst) ->
            WithState { s -> EditorScreen(s, draft, isNew, onCancel = { editing = null }) { ev -> save(ev, inst) } }
        }
    }
    detail?.let { i -> WithState { s ->
        DetailSheet(s, i, onDismiss = { detail = null },
            onEdit = { detail = null; isNew = false; editing = Series.draftOf(i, s.events) to i },
            onDuplicate = {
                detail = null; isNew = true
                val d = Series.draftOf(i, s.events)
                val cal = if (s.cal(d.calendar)?.writable == true) d.calendar else s.writable.firstOrNull()?.id ?: d.calendar
                editing = d.copy(id = Ev.newId(), calendar = cal, parent = null, orig = null, created = 0, exdates = emptyList(),
                    title = d.title + " (Kopie)") to null
            },
            onDelete = { delete(i) })
    } }
    scopeAsk?.let { (title, f) -> ScopeDialog(title, scopeAllowThis, { scopeAsk = null }, f) }
    calSheet?.let { id -> WithState { s -> CalendarSheet(s, id, { calSheet = null },
        onExport = { cal -> exportCal = cal; saveIcs.launch(cal.name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".ics") },
        onImport = { cal -> importTarget = cal; calSheet = null; openFile.launch(arrayOf("text/calendar", "application/zip", "application/octet-stream", "*/*")) }) } }
    if (account) AccountSheet(me, Store.state.value.pending, { account = false }, onSettings = { settings = true }) {
        scope.launch { Store.logout(); onLoggedOut() }
    }
    if (settings) SettingsSheet({ settings = false }, { settingsVer++ },
        onImport = { settings = false; importTarget = null; openFile.launch(arrayOf("text/calendar", "application/zip", "application/octet-stream", "*/*")) },
        onExportAll = { settings = false; saveZip.launch("BCC-Kalender-${LocalDate.now()}.zip") })
    if (trash) WithState { s -> TrashSheet(s) { trash = false } }
    if (newCal) TextDialog("Neuer Kalender", "", "Erstellen", { newCal = false }, label = "Name") { name ->
        Store.createCalendar(name, PALETTE[(d.cals.size * 3) % PALETTE.size].second)
    }
    importInto?.let { (text, name) ->
        val opts = Store.state.value.writable.map { it.id to it.name } + ("new" to "Neuer Kalender „${Ics.parse(text).name ?: name}“")
        ListDialog("In welchen Kalender importieren?", opts, null, { importInto = null }) { id ->
            importInto = null
            scope.launch {
                try {
                    if (id == "new") importFiles(listOf(text to name), null) else importFiles(listOf(text to name), Store.state.value.cal(id))
                } catch (e: Exception) { snack.showSnackbar("Import fehlgeschlagen: ${e.message}") }
            }
        }
    }
    keyChange?.let { k -> KeyChangeDialog(k) { keyChange = null } }
}

/** Below the bar: offline, or someone has a new key. */
@Composable
private fun StatusLine(onKey: (KeyChange?) -> Unit) {
    val offline by stateOf { it.offline != null }
    val keys by stateOf { it.keyChanges }
    val pending by stateOf { it.pending }
    val signedOut by stateOf { it.signedOut }
    var signIn by remember { mutableStateOf(false) }
    AnimatedVisibility(offline || signedOut || keys.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp).clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable { if (signedOut) signIn = true else onKey(keys.firstOrNull()) }
            .padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (signedOut || keys.isNotEmpty()) Icons.Filled.Warning else Icons.Filled.CloudOff, null, Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(if (signedOut) "Deine Anmeldung ist abgelaufen – tippe hier und melde dich wieder an"
                else if (keys.isNotEmpty()) "Neuer Schlüssel von ${cap(keys.first().user)} – bitte prüfen"
                else "Offline – ${if (pending > 0) "$pending Änderung(en) werden später gesendet" else "zeigt den letzten Stand"}",
                style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (signIn) TextDialog("Wieder anmelden", "", "Anmelden", { signIn = false }, password = true, label = "PIN",
        note = "Bis dahin wird nichts abgeglichen. Deine Termine auf diesem Handy bleiben da.") { Store.signInAgain(it) }
}

/** Google-style bar: menu, month (tap = jump to a date), today, search, account. */
@Composable
private fun TopBar(searching: Boolean, query: () -> String, me: String, title: () -> String, selected: () -> LocalDate, today: LocalDate,
                   onMenu: () -> Unit, onQuery: (String) -> Unit, onSearch: () -> Unit, onClose: () -> Unit, onToday: () -> Unit,
                   onAccount: () -> Unit, onPickDate: (LocalDate) -> Unit) {
    val focus = remember { FocusRequester() }
    var pick by remember { mutableStateOf(false) }
    val source = remember { MutableInteractionSource() }
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.weight(1f).height(56.dp).pressScale(source, 0.99f)) {
            AnimatedContent(searching, label = "bar", transitionSpec = { fadeIn() togetherWith fadeOut() }) { sMode ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp)) {
                    if (sMode) {
                        IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") }
                        TextField(query(), onQuery, placeholder = { Text("Termine suchen") }, singleLine = true, modifier = Modifier.weight(1f).focusRequester(focus),
                            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
                        if (query().isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Filled.Close, "Leeren") }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    } else {
                        IconButton(onClick = onMenu) { Icon(Icons.Filled.Menu, "Menü") }
                        Text(title(), Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(interactionSource = source, indication = null) { pick = true }
                            .padding(horizontal = 4.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // today: a little calendar with today's date
                        Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onToday), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(24.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.onSurfaceVariant), contentAlignment = Alignment.Center) {
                                Text("${today.dayOfMonth}", color = MaterialTheme.colorScheme.surfaceContainerHigh, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        IconButton(onClick = onSearch) { Icon(Icons.Filled.Search, "Suchen") }
                        Box(Modifier.padding(end = 6.dp).clip(CircleShape).clickable { onAccount() }) { Avatar(me.ifBlank { "?" }, 36) }
                    }
                }
            }
        }
    }
    if (pick) DateDialog(selected(), { pick = false }) { pick = false; onPickDate(it) }
}

@Suppress("unused") private val keepImports = listOf<Any>(Arrangement.Top, ChronoUnit.DAYS, Icons.AutoMirrored.Filled.Undo)
