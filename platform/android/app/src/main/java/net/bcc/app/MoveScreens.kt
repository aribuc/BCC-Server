@file:kotlin.OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Starts what runs in the background: backup job (when logged in) and the service for server messages / VPN. */
fun startBackgroundWork(c: Context) {
    if (SyncPrefs(c).token != null) SyncJob.schedule(c)
    Alerts.start(c)
}

/** Decides between the app, the welcome page after the move (new app) and the "moved" page (old app). */
@Composable
fun Root(api: NasApi) {
    val c = LocalContext.current
    var welcome by remember { mutableStateOf(Migration.showWelcome(c)) }
    var moved by remember { mutableStateOf(Migration.showMoved(c)) }
    var newWaiting by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            moved = Migration.showMoved(c)
            newWaiting = Migration.newAppWaiting(c)
        }
    }
    val page = when { welcome -> 0; moved -> 1; else -> 2 }
    AnimatedContent(page, label = "root-page", transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(150)) }) { p ->
        when (p) {
            0 -> MoveInScreen { welcome = false }
            1 -> MovedScreen()
            else -> AppRoot(api)
        }
    }
    if (newWaiting && !moved) AlertDialog(onDismissRequest = { newWaiting = false },
        title = { Text("Neue BCC-App ist installiert") },
        text = { Text("Öffne sie jetzt einmal: Sie übernimmt Anmeldung, Backup, Server-Nachrichten und VPN von dieser App. Danach kannst du diese alte App entfernen.") },
        confirmButton = { TextButton(onClick = { newWaiting = false; Migration.openNew(c) }) { Text("Neue App öffnen") } },
        dismissButton = { TextButton(onClick = { newWaiting = false }) { Text("Später") } })
}

// ------------------------------------------------------------------ new app: welcome page
private class Step(val icon: ImageVector, val title: String, val sub: String, val done: Boolean, val go: () -> Unit)

private fun mediaPerms() = if (Build.VERSION.SDK_INT >= 33)
    arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION)
else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)

private fun granted(c: Context, vararg perms: String) = perms.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/** New app, first start: takes everything over from the old app, then asks once for what Android does not pass on. */
@Composable
fun MoveInScreen(onDone: () -> Unit) {
    val c = LocalContext.current
    var importing by remember { mutableStateOf(Migration.needsImport(c)) }
    LaunchedEffect(Unit) {
        if (importing) {
            withContext(Dispatchers.IO) { Migration.import(c) }
            startBackgroundWork(c)
            importing = false
        }
    }
    AnimatedContent(importing, label = "move", transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(150)) }) { busy ->
        if (busy) Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Loading()
            Text("Übernehme deine Einstellungen aus der alten App …", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        } else MoveSteps(onDone)
    }
}

@Composable
private fun MoveSteps(onDone: () -> Unit) {
    val c = LocalContext.current
    val prefs = remember { SyncPrefs(c) }
    val summary = remember { Migration.summary(c) }
    val failed = remember { Migration.failed(c) }
    val hadOld = remember { Migration.installed(c, Migration.OLD) }
    var tick by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    // permissions are given in Android's own dialogs / settings pages -> look again while the page is visible
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { while (true) { tick++; delay(1500) } } }

    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val media = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tick++
        if (granted(c, *mediaPerms().take(if (Build.VERSION.SDK_INT >= 33) 2 else 1).toTypedArray())) SyncJob.runNow(c)
    }
    val vpn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { Alerts.start(c); tick++ }
    var picking by remember { mutableStateOf<SyncPrefs.Folder?>(null) }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val f = picking
        picking = null
        if (uri != null && f != null && !regrantFolder(c, prefs, f, uri)) toast(c, "Das war ein anderer Ordner – bitte „${f.label}“ wählen.")
        tick++
    }

    val steps = remember(tick) {
        buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Step(Icons.Filled.Notifications, "Benachrichtigungen", "Für Backup-Fortschritt und Server-Nachrichten",
                Alerts.canNotify(c)) { notify.launch(Manifest.permission.POST_NOTIFICATIONS) })
            if (prefs.token != null && prefs.photos) add(Step(Icons.Filled.PhotoLibrary, "Fotos & Videos", "Für die Foto-Sicherung – bitte „Alle erlauben“ wählen",
                granted(c, *mediaPerms().take(if (Build.VERSION.SDK_INT >= 33) 2 else 1).toTypedArray())) { media.launch(mediaPerms()) })
            if (prefs.token != null) prefs.folders.forEach { f ->
                add(Step(Icons.Filled.Folder, "Backup-Ordner „${f.label}“", "Android zeigt den Ordner – unten „Diesen Ordner verwenden“ und „Zulassen“ tippen",
                    hasFolderAccess(c, f)) { picking = f; tree.launch(Uri.parse(f.uri)) })
            }
            if (HomeVpn.configured(c)) add(Step(Icons.Filled.VpnKey, "Unterwegs-Zugang (VPN)", "Android fragt, ob die BCC-App ein VPN aufbauen darf",
                HomeVpn.consentIntent(c) == null) { HomeVpn.consentIntent(c)?.let { vpn.launch(it) } })
            if (Alerts.enabled(c) || HomeVpn.configured(c)) {
                val pm = c.getSystemService(android.os.PowerManager::class.java)
                add(Step(Icons.Filled.BatteryFull, "Akku nicht einschränken", "Damit Server-Nachrichten und VPN auch im Standby funktionieren",
                    pm.isIgnoringBatteryOptimizations(c.packageName)) {
                    try {
                        c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.packageName)))
                    } catch (e: Exception) { }
                })
            }
            if (hadOld) add(Step(Icons.Filled.DeleteForever, "Alte App entfernen", "Öffnet die App-Info der alten BCC-App – dort „Deinstallieren“ tippen",
                !Migration.installed(c, Migration.OLD)) { Migration.uninstallOld(c) })
        }
    }
    val open = steps.filter { !it.done }
    fun finish() { Migration.finishWelcome(c); onDone() }

    Scaffold(containerColor = MaterialTheme.colorScheme.surface) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 32.dp,
            bottom = pad.calculateBottomPadding() + 32.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Appear {
                        Box(Modifier.size(88.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.LocalShipping, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    Text("Die BCC-App ist umgezogen", style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    Text("Android verlangt bald, dass jede App bei Google angemeldet ist. Darum hat die BCC-App einen neuen Namen bekommen.\n\n" + when {
                            summary.isNotEmpty() -> "Übernommen: $summary."
                            failed -> "Deine Einstellungen konnten nicht übernommen werden – melde dich gleich einfach neu an. Auf dem NAS ist alles noch da."
                            else -> "Melde dich gleich an – auf dem NAS ist alles noch da."
                        },
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }
            if (steps.isNotEmpty()) {
                item { GroupTitle("Noch einmal erlauben", Modifier.padding(top = 8.dp)) }
                item {
                    Text("Diese Erlaubnisse gibt Android nicht an die neue App weiter:", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                itemsIndexed(steps, key = { _, s -> s.title }) { i, s ->
                    Segment(i, steps.size, Modifier.animateItem(), onClick = if (s.done) null else s.go) {
                        Box(Modifier.size(40.dp).clip(CircleShape).background(
                            if (s.done) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center) {
                            Icon(s.icon, null, Modifier.size(22.dp), tint = if (s.done) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(s.title, style = MaterialTheme.typography.titleMedium)
                            Text(if (s.done) "Erledigt" else s.sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(8.dp))
                        AnimatedContent(s.done, label = "done") { d ->
                            if (d) Icon(Icons.Filled.CheckCircle, "Erledigt", Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                            else FilledTonalButton(onClick = s.go, shapes = ButtonDefaults.shapes()) { Text(if (s.icon == Icons.Filled.DeleteForever) "Öffnen" else "Erlauben") }
                        }
                    }
                }
            }
            item {
                Button(onClick = { if (open.isEmpty()) finish() else confirm = true }, shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().padding(top = 28.dp).height(56.dp)) { Text(if (summary.isEmpty()) "Weiter zur Anmeldung" else "Fertig") }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Noch nicht alles erledigt") },
        text = { Text("Offen: ${open.joinToString(", ") { it.title }}.\n\nOhne diese Erlaubnisse funktioniert das nicht vollständig." +
            (if (open.any { it.icon == Icons.Filled.DeleteForever }) " Solange die alte App da ist, liegen zwei BCC-Symbole auf dem Handy." else "")) },
        confirmButton = { TextButton(onClick = { confirm = false; finish() }) { Text("Trotzdem weiter") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Zurück") } })
}

// ------------------------------------------------------------------ old app: "moved" page
@Composable
fun MovedScreen() {
    val c = LocalContext.current
    Scaffold(containerColor = MaterialTheme.colorScheme.surface) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Appear {
                Box(Modifier.size(88.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.LocalShipping, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            Spacer(Modifier.height(20.dp))
            Text("Die BCC-App ist umgezogen", style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text("Alles läuft jetzt in der neuen BCC-App – Anmeldung, Backup, Server-Nachrichten und VPN. Diese alte App macht nichts mehr und kann weg.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            Spacer(Modifier.height(32.dp))
            Button(onClick = { Migration.openNew(c) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Neue App öffnen") }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { Migration.uninstallOld(c) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("Diese alte App entfernen")
            }
            Text("Öffnet die App-Info – dort „Deinstallieren“ tippen.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
