@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package de.bccfamilie.store

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.LocalMall
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun StoreScreen() {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { Prefs(c) }
    var apps by remember { mutableStateOf<List<StoreApp>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var loadedAt by remember { mutableStateOf(0L) }
    var detail by remember { mutableStateOf<String?>(null) }
    var settings by remember { mutableStateOf(false) }
    var newServer by remember { mutableStateOf<java.security.cert.X509Certificate?>(null) }   // not known yet: asks for its code
    var scanned by remember { mutableStateOf("") }            // code of the server, from its QR code
    val jobs by Installer.jobs.collectAsStateWithLifecycle()
    val changed by Installer.changed.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    /** ask = the person entered the address just now: only then a server the store does not know may be a new one. */
    suspend fun load(ask: Boolean = false) {
        try {
            apps = Catalog.load(); error = null; loadedAt = System.currentTimeMillis()
        } catch (e: Exception) {
            error = Installer.errorText(e)
            if (ask && e is javax.net.ssl.SSLException) newServer = withContext(Dispatchers.IO) { ServerTrust.unknown(c, Server.host) }
        }
    }
    LaunchedEffect(Unit) { load() }
    // opened again after a while: the old list offers files that may be replaced by now
    LaunchedEffect(changed) { if (loadedAt != 0L && System.currentTimeMillis() - loadedAt > 5 * 60_000L) load() }
    LaunchedEffect(Unit) { Installer.events.collect { snackbar.showSnackbar(it) } }

    // ask once for notifications (update hints)
    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 && !prefs.askedNotifications) {
            prefs.askedNotifications = true
            notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val list = apps.orEmpty()
    val installed = remember(list, changed, jobs) { list.associate { it.id to Catalog.installed(c, it) } }
    val canInstall = remember(changed) { Installer.canInstall(c) }
    val updates = list.filter { Catalog.hasUpdate(it, installed[it.id]) }

    fun act(app: StoreApp) {
        val inst = installed[app.id]
        val job = jobs[app.id]
        when {
            job is Job.Confirm -> runCatching { c.startActivity(job.confirm) }
            job != null -> Unit
            !canInstall -> c.startActivity(Installer.allowInstallsIntent(c))
            inst == null || Catalog.hasUpdate(app, inst) -> Installer.scope.launch { Installer.install(c.applicationContext, app) }
            else -> if (!Installer.open(c, inst.pkg)) scope.launch { snackbar.showSnackbar("Diese App lässt sich nicht öffnen.") }
        }
    }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("BCC Store") },
                actions = {
                    IconButton(onClick = { scope.launch { refreshing = true; load(); refreshing = false } }) {
                        Icon(Icons.Filled.Refresh, "Aktualisieren")
                    }
                    IconButton(onClick = { settings = true }) { Icon(Icons.Filled.Settings, "Einstellungen") }
                },
                scrollBehavior = scroll,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launch { refreshing = true; load(); refreshing = false } },
            modifier = Modifier.padding(pad).fillMaxSize(),
        ) {
            when {
                apps == null && error == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                apps == null -> Offline(error!!) { code -> scanned = code; scope.launch { error = null; load(ask = true) } }
                list.isEmpty() -> EmptyState(Icons.Filled.Apps, "Noch keine Apps", "Sobald Apps auf dem BCC-Server liegen, erscheinen sie hier.")
                else -> LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (error != null) item(key = "offline") {
                        Banner(Icons.Filled.CloudOff, "Gerade keine Verbindung", error!!, null, null, Modifier.animateItem())
                    }
                    if (!canInstall) item(key = "allow") {
                        Banner(Icons.Filled.InstallMobile, "Installieren erlauben",
                            "Android fragt einmal, ob der BCC Store Apps installieren darf.", "Erlauben",
                            { c.startActivity(Installer.allowInstallsIntent(c)) }, Modifier.animateItem())
                    }
                    if (updates.isNotEmpty()) item(key = "updates") {
                        UpdatesCard(updates, Modifier.animateItem()) {
                            if (!canInstall) c.startActivity(Installer.allowInstallsIntent(c))
                            else Installer.scope.launch { for (a in updates.sortedBy { it.self }) Installer.install(c.applicationContext, a) }
                        }
                    }
                    item(key = "title") { GroupTitle("Apps der Familie") }
                    itemsIndexed(list, key = { _, a -> a.id }) { i, a ->
                        AppRow(a, installed[a.id], jobs[a.id], i, list.size, Modifier.animateItem(), onClick = { detail = a.id }) { act(a) }
                    }
                    item(key = "hint") {
                        Text(
                            "Die Apps kommen direkt vom BCC-Server und werden vor dem Installieren geprüft. " +
                                "Unterwegs nur mit eingeschaltetem VPN in der BCC-App.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp),
                        )
                    }
                }
            }
        }
    }

    list.firstOrNull { it.id == detail }?.let { a ->
        DetailSheet(a, installed[a.id], jobs[a.id], snackbar, onDismiss = { detail = null }, onAction = { act(a) },
            onOpen = { installed[a.id]?.let { Installer.open(c, it.pkg) } },
            onUninstall = { installed[a.id]?.let { Installer.uninstall(c, it.pkg) }; detail = null })
    }
    if (settings) SettingsSheet(prefs) { settings = false }
    newServer?.let { ca ->
        NewServerDialog(ca, scanned, onTrusted = { newServer = null; scope.launch { error = null; load() } }, onDismiss = { newServer = null; if (it != null) error = it })
    }
}

// ------------------------------------------------------------------ parts

@Composable
private fun GroupTitle(text: String) {
    Text(text, Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary)
}

/** Grouped list look: outer corners round, inner corners small (like the BCC app). */
private fun segmentShape(index: Int, count: Int): RoundedCornerShape {
    val big = 24.dp
    val small = 4.dp
    return RoundedCornerShape(
        topStart = if (index == 0) big else small, topEnd = if (index == 0) big else small,
        bottomStart = if (index == count - 1) big else small, bottomEnd = if (index == count - 1) big else small,
    )
}

private fun symbolFor(id: String): ImageVector = when (id) {
    "bcc" -> Icons.Filled.CloudSync
    SELF -> Icons.Filled.LocalMall
    "kalender" -> Icons.Filled.CalendarMonth
    else -> Icons.Filled.Apps
}

/** The real app icon when installed, otherwise the logo (Gallerie) or a symbol in a tonal circle. */
@Composable
private fun AppIcon(app: StoreApp, inst: Installed?, size: Dp) {
    val c = LocalContext.current
    val bmp: ImageBitmap? = remember(inst?.pkg, inst?.code) {
        inst?.let { runCatching { c.packageManager.getApplicationIcon(it.pkg).toBitmap(192, 192).asImageBitmap() }.getOrNull() }
    }
    if (bmp != null) Image(bmp, null, Modifier.size(size))
    else if (app.id == "fotos") Box(Modifier.size(size).clip(CircleShape).background(Brush.verticalGradient(listOf(Color(0xFF2A0F6B), Color(0xFF5B21D6)))),
        contentAlignment = Alignment.Center) {
        // adaptive icon: 108 dp art, the middle 72 dp are visible
        Image(painterResource(R.drawable.logo_gallerie), null, Modifier.requiredSize(size * 1.5f))
    } else Box(Modifier.size(size).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
        Icon(symbolFor(app.id), null, Modifier.size(size * 0.5f), tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

private fun sizeText(b: Long): String = when {
    b <= 0 -> ""
    b < 1024 * 1024 -> "${(b + 1023) / 1024} KB"
    else -> String.format(Locale.GERMAN, "%.1f MB", b / 1024.0 / 1024.0)
}

private fun statusText(app: StoreApp, inst: Installed?, job: Job?): String = when (job) {
    is Job.Downloading -> "Wird geladen … ${(job.progress * 100).toInt()} %"
    Job.Installing -> "Wird installiert …"
    is Job.Confirm -> "Wartet auf deine Bestätigung"
    null -> when {
        inst == null -> listOf("Version ${app.version}", sizeText(app.size)).filter { it.isNotEmpty() }.joinToString(" · ")
        inst.pkg != app.pkg -> "Neue Version ${app.version} – zieht auf den neuen Namen um"
        app.code > inst.code -> "Update: ${inst.version} → ${app.version}"
        else -> "Installiert · Version ${inst.version}" + if (app.self) " · diese App" else ""
    }
}

@Composable
private fun ActionButton(app: StoreApp, inst: Installed?, job: Job?, onAction: () -> Unit) {
    val key = when {
        job is Job.Confirm -> "confirm"
        job != null -> "busy"
        inst == null -> "install"
        Catalog.hasUpdate(app, inst) -> "update"
        app.self -> "self"
        else -> "open"
    }
    AnimatedContent(key, transitionSpec = { (fadeIn() + scaleIn(initialScale = 0.9f)) togetherWith (fadeOut() + scaleOut(targetScale = 0.9f)) },
        label = "action") { k ->
        when (k) {
            "busy" -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                val p = (job as? Job.Downloading)?.progress
                if (p != null && p > 0f) CircularWavyProgressIndicator(progress = { p }, modifier = Modifier.size(32.dp))
                else CircularWavyProgressIndicator(modifier = Modifier.size(32.dp))
            }
            "confirm" -> Button(onClick = onAction) { Text("Bestätigen") }
            "install" -> FilledTonalButton(onClick = onAction) { Text("Installieren") }
            "update" -> Button(onClick = onAction) { Text("Aktualisieren") }
            "self" -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Check, "Aktuell", tint = MaterialTheme.colorScheme.primary)
            }
            else -> OutlinedButton(onClick = onAction) { Text("Öffnen") }
        }
    }
}

@Composable
private fun AppRow(app: StoreApp, inst: Installed?, job: Job?, index: Int, count: Int, modifier: Modifier,
                   onClick: () -> Unit, onAction: () -> Unit) {
    Surface(onClick = onClick, shape = segmentShape(index, count), color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth()) {
        Column {
            Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app, inst, 52.dp)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(statusText(app, inst, job), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                ActionButton(app, inst, job, onAction)
            }
            AnimatedVisibility(job is Job.Downloading) {
                val p = ((job as? Job.Downloading)?.progress ?: 0f).coerceIn(0f, 1f)
                LinearWavyProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
            }
        }
    }
}

@Composable
private fun Banner(icon: ImageVector, title: String, text: String, button: String?, onClick: (() -> Unit)?, modifier: Modifier) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            if (button != null && onClick != null) {
                Spacer(Modifier.width(8.dp))
                Button(onClick = onClick) { Text(button) }
            }
        }
    }
}

@Composable
private fun UpdatesCard(updates: List<StoreApp>, modifier: Modifier, onAll: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.SystemUpdate, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                Spacer(Modifier.width(12.dp))
                Text(if (updates.size == 1) "1 Update verfügbar" else "${updates.size} Updates verfügbar",
                    style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.height(4.dp))
            Text(updates.joinToString(", ") { it.name }, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAll) {
                Icon(Icons.Filled.Download, null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(if (updates.size == 1) "Aktualisieren" else "Alle aktualisieren")
            }
        }
    }
}

@Composable
private fun EmptyState(icon: ImageVector, title: String, text: String, action: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Spacer(Modifier.height(48.dp))
        Box(Modifier.size(96.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.height(20.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        action?.let { Spacer(Modifier.height(20.dp)); it() }
    }
}

@Composable
private fun Offline(error: String, onRetry: (code: String) -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current
    var server by remember { mutableStateOf(Server.host) }
    var wrong by remember { mutableStateOf(false) }
    EmptyState(Icons.Filled.CloudOff, if (Server.host.isEmpty()) "Mit deinem Server verbinden" else "Keine Verbindung", error) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ScanServerButton { address, code -> Server.set(c, address); onRetry(code) }
            // the router decides the server's address - if it changed, enter the new one here
            androidx.compose.material3.OutlinedTextField(server, { server = it.trim(); wrong = false }, singleLine = true, isError = wrong,
                label = { Text("Server-Adresse") },
                supportingText = { Text(if (wrong) "Das ist keine gültige Adresse, z. B. 192.168.178.20" else "Zeigt der Router in seiner Geräteliste") })
            FilledTonalButton(onClick = { if (Server.valid(server)) { Server.set(c, server); onRetry("") } else wrong = true }) { Text(if (Server.host.isEmpty()) "Verbinden" else "Erneut versuchen") }
        }
    }
}

// ------------------------------------------------------------------ sheets

@Composable
private fun DetailSheet(app: StoreApp, inst: Installed?, job: Job?, snackbar: SnackbarHostState, onDismiss: () -> Unit, onAction: () -> Unit,
                        onOpen: () -> Unit, onUninstall: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp).navigationBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app, inst, 72.dp)
                Spacer(Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.name, style = MaterialTheme.typography.headlineSmall)
                    val date = if (app.published > 0) SimpleDateFormat("d. MMMM yyyy", Locale.GERMAN).format(Date(app.published * 1000)) else ""
                    Text(listOf("Version ${app.version}", sizeText(app.size), date).filter { it.isNotEmpty() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (app.about.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(app.about, style = MaterialTheme.typography.bodyLarge)
            }
            if (app.notes.isNotBlank()) {
                Spacer(Modifier.height(16.dp))
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Was ist neu", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(4.dp))
                        Text(app.notes, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(statusText(app, inst, job), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AnimatedVisibility(job is Job.Downloading) {
                val p = ((job as? Job.Downloading)?.progress ?: 0f).coerceIn(0f, 1f)
                LinearWavyProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            SnackbarHost(snackbar)          // the one of the page behind lies under this sheet
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                val update = Catalog.hasUpdate(app, inst)
                when {
                    job is Job.Confirm -> Button(onClick = onAction, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Bestätigen") }
                    job != null -> FilledTonalButton(onClick = {}, enabled = false, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(if (job is Job.Installing) "Wird installiert …" else "Wird geladen …")
                    }
                    inst == null -> Button(onClick = onAction, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Installieren") }
                    update -> Button(onClick = onAction, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Aktualisieren") }
                }
                if (inst != null && !app.self) FilledTonalButton(onClick = onOpen, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Öffnen") }
            }
            if (inst != null && !app.self && job == null) {
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = onUninstall, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text("Deinstallieren", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun SettingsSheet(prefs: Prefs, onDismiss: () -> Unit) {
    val c = LocalContext.current
    var auto by remember { mutableStateOf(prefs.auto) }
    var notify by remember { mutableStateOf(prefs.notify) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp).navigationBarsPadding()) {
            Text("Einstellungen", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
            GroupTitle("Updates")
            SettingRow(Icons.Filled.SystemUpdate, "Automatisch aktualisieren",
                "Updates im Hintergrund laden und installieren. Bei Apps, die nicht über den Store kamen, fragt Android einmal nach.",
                auto, 0, 2) { auto = it; prefs.auto = it }
            Spacer(Modifier.height(2.dp))
            SettingRow(Icons.Filled.Notifications, "Bei Updates benachrichtigen",
                "Hinweis, wenn eine neue Version da ist (wenn nicht automatisch aktualisiert wird).",
                notify, 1, 2) { notify = it; prefs.notify = it }
            GroupTitle("Über")
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.LocalMall, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text("BCC Store", style = MaterialTheme.typography.titleMedium)
                        Text("Version ${versionName(c)} · sucht etwa zweimal am Tag nach Updates", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun versionName(c: Context): String =
    runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "?"

@Composable
private fun SettingRow(icon: ImageVector, title: String, sub: String, checked: Boolean, index: Int, count: Int, onChange: (Boolean) -> Unit) {
    Surface(onClick = { onChange(!checked) }, shape = segmentShape(index, count), color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = onChange, thumbContent = if (checked) {
                { Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
            } else null)
        }
    }
}
