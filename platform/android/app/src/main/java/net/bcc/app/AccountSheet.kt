@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Numbers of the last opening: the sheet shows them at once and refreshes in the background. */
private var lastUsage: Usage? = null
private var lastMissing: Int? = null

/** What the backup row knows, all read from the phone. [missing] = camera photos not on the NAS yet, null = not counted yet. */
data class BackupInfo(
    val photos: Boolean, val access: Boolean, val folders: Int, val missing: Int?,
    val running: Boolean, val progress: String, val waiting: Boolean,
    val lastRun: Long, val lastOk: Boolean, val lastResult: String, val locked: Boolean = false,
) {
    /** Nothing chosen to back up. */
    val off get() = !photos && folders == 0
}

/** The backup row: cloud with a check ([done]), two lines and, while running, how far it is (null = not known yet). */
data class BackupLine(val done: Boolean, val title: String, val text: String, val fraction: Float?)

/** The progress text of [Syncer]: "Fotos: 3 von 12", "Musik: 1 von 4" (the number is the one being worked on). */
private val STEP = Regex("(.+): (\\d+) von (\\d+)")
/** Lines of a finished run that still need the person, although the run itself counts as ok. */
private val TROUBLE = Regex("voll!|Achtung|nicht lesbar|nicht bereit|kein Zugriff|nicht gefunden")
/** Lines of a run that did not get everything done (time over, a file changed meanwhile): the next one goes on. */
private val OPEN = Regex("noch offen|fortgesetzt")

/** Headline of the page "Backup & Foto-Sync": "Alles gesichert" only when that is true. */
fun statusTitle(off: Boolean, running: Boolean, lastRun: Long, lastOk: Boolean, lastResult: String): String = when {
    running -> "Sichert gerade …"
    off -> "Sicherung ist aus"
    lastRun == 0L -> "Noch nicht gelaufen"
    !lastOk || TROUBLE.containsMatchIn(lastResult) -> "Letzte Sicherung hatte Probleme"
    OPEN.containsMatchIn(lastResult) || "pausiert" in lastResult || "fehlt" in lastResult -> "Noch nicht alles gesichert"
    else -> "Alles gesichert"
}

fun backupLine(i: BackupInfo): BackupLine {
    val trouble = if (!i.lastOk) i.lastResult.lines().last() else i.lastResult.lines().firstOrNull { TROUBLE.containsMatchIn(it) }.orEmpty()
    val open = i.folders > 0 && i.lastResult.lines().any { !it.startsWith("Fotos:") && OPEN.containsMatchIn(it) }
    val done = if (i.photos) i.access && i.missing == 0 else i.folders > 0 && i.lastRun != 0L && trouble.isEmpty() && !open && !i.locked
    val title = when {
        i.off -> "Sicherung ist aus"
        !i.photos -> if (done) "Handy-Ordner sind auf dem NAS" else if (i.lastRun == 0L) "Handy-Ordner noch nicht gesichert" else if (open && trouble.isEmpty()) "Handy-Ordner noch nicht ganz gesichert" else "Letzte Sicherung hatte Probleme"
        !i.access -> "Kein Zugriff auf die Fotos"
        i.missing == null -> "Prüfe Fotos …"
        i.missing == 0 -> "Alle Fotos sind auf dem NAS"
        i.missing == 1 -> "1 Foto noch nicht gesichert"
        else -> "${i.missing} Fotos noch nicht gesichert"
    }
    val step = if (i.running) STEP.matchEntire(i.progress)?.destructured else null
    val text = when {
        step != null -> step.let { (what, n, all) -> (if (what == "Fotos") "Wird gesichert" else "„$what“ wird gesichert") + ": $n von $all" }
        i.running -> i.progress.ifBlank { "Wird gesichert …" }
        i.off -> "Oben einschalten, dann kommen neue Fotos von selbst auf das NAS."
        i.photos && !i.access -> "Ohne Erlaubnis kann die App keine Fotos sichern."
        i.locked -> "Pausiert – erst unten bei „BCC-Schlüssel“ dieses Handy koppeln."
        i.waiting -> "Startet, sobald WLAN da ist."
        trouble.isNotBlank() -> trouble
        done && open -> "Handy-Ordner noch nicht ganz gesichert – geht von selbst weiter."
        done -> "Alles gesichert"
        else -> "Sichert von selbst, sobald WLAN da ist."
    }
    val fraction = step?.let { (_, n, all) -> if (all.toInt() > 0) ((n.toInt() - 1f) / all.toInt()).coerceIn(0f, 1f) else null }
    return BackupLine(done, title, text, fraction)
}

private fun backupInfo(c: Context, p: SyncPrefs, missing: Int?): BackupInfo {
    val running = Syncer.running.get()          // the stored progress text alone could be left over from a run that was killed
    return BackupInfo(p.photos, hasPhotoAccess(c), p.folders.size, missing, running, if (running) p.progress else "", SyncJob.waiting(c),
        p.lastRun, p.lastOk, p.lastResult, locked = BccKeys.state.value == BccKeys.State.LOCKED)
}

/**
 * The account behind the picture at the top right. Built exactly like the one in the BCC Gallerie (same header, storage card,
 * groups, switches, backup row and movement), plus what only this app has: phone folders, VPN, server messages, Verwaltung.
 */
@Composable
fun AccountSheet(api: NasApi, me: String, onDismiss: () -> Unit, onLogout: () -> Unit) {
    val c = LocalContext.current
    val prefs = remember { SyncPrefs(c) }
    val keyState by BccKeys.state.collectAsState()
    var usage by remember { mutableStateOf(lastUsage) }
    var missing by remember { mutableStateOf(lastMissing) }
    var info by remember { mutableStateOf(backupInfo(c, prefs, missing)) }
    var alertsOn by remember { mutableStateOf(Alerts.enabled(c)) }
    var vpnOn by remember { mutableStateOf(HomeVpn.configured(c)) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var alertsAsk by remember { mutableStateOf(false) }
    var alertsOff by remember { mutableStateOf(false) }
    var vpnOpen by remember { mutableStateOf(false) }
    var keysOpen by remember { mutableStateOf(false) }
    fun refresh() {
        info = backupInfo(c, prefs, missing)
        alertsOn = Alerts.enabled(c)
        vpnOn = HomeVpn.configured(c)
    }

    LaunchedEffect(info.lastRun) { try { api.usage().also { usage = it; lastUsage = it } } catch (e: Exception) { } }     // at the start and after each backup
    // right again after coming back from a permission question or another page, and while the backup runs
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var counted: Long? = null
            while (true) {
                refresh()
                if (counted == null || !info.running && counted != info.lastRun) {      // the photos are counted once, and again after each run
                    counted = info.lastRun
                    missing = try { withContext(Dispatchers.IO) { Syncer(c).missingPhotos() } } catch (e: CancellationException) { throw e } catch (e: Exception) { missing }
                    lastMissing = missing
                    refresh()
                }
                delay(if (info.running) 500 else 1000)
            }
        }
    }
    val setPhotos = rememberPhotoSwitch(prefs) { refresh() }
    val setAlerts: (Boolean) -> Unit = { if (it) alertsAsk = true else alertsOff = true }

    // The content always fills the height. Reason: Material adds the status bar's height to the sheet while it slides up there. A sheet
    // almost as tall as the screen then grows and shrinks with its own position, never comes to rest, and takes every tap for a
    // new swipe - the buttons did nothing on phones where the content happened to have that height.
    // Colour: in light mode this app's surfaceContainerLow is a touch darker than the Gallerie's, whose value is our surface.
    ModalBottomSheet(onDismissRequest = onDismiss, shape = RoundedCornerShape(topStart = 36.dp, topEnd = 36.dp),
        containerColor = if (isSystemInDarkTheme()) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.padding(start = 8.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(me, 56)
                Spacer(Modifier.width(16.dp))
                Column { Text(me, style = MaterialTheme.typography.headlineSmall); Text("Angemeldet", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            // always in place (last value from the previous opening, else empty bars): nothing jumps when the numbers arrive
            Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(bottom = 14.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Meter("Dein Speicher", usage?.used, usage?.quota)
                    Meter("Familienordner", usage?.familyUsed, usage?.familyQuota)
                }
            }
            if (info.photos && !info.access) {
                Surface(onClick = { setPhotos(true) }, shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.padding(bottom = 14.dp)) {
                    Text("Die App darf deine Fotos nicht sehen – neue werden nicht gesichert. Tippen, um alle Fotos zu erlauben.",
                        color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.fillMaxWidth().padding(20.dp))
                }
            }

            SettingRow(0, 3, Icons.Outlined.Backup, "Fotos sichern", "Neue Fotos und Videos dieses Handys werden im WLAN automatisch auf das NAS kopiert.",
                onClick = { setPhotos(!info.photos) }) { Toggle(info.photos, setPhotos) }
            SettingRow(1, 3, Icons.Outlined.Folder, "Backup & Foto-Sync",
                when (info.folders) {
                    0 -> "Auch Handy-Ordner sichern und mehr einstellen"
                    1 -> "1 Handy-Ordner wird gesichert – tippen für mehr"
                    else -> "${info.folders} Handy-Ordner werden gesichert – tippen für mehr"
                }, onClick = { onDismiss(); c.startActivity(Intent(c, SyncActivity::class.java)) })
            BackupRow(info) {
                if (info.photos && !info.access) setPhotos(true) else SyncJob.runNow(c)
                refresh()
            }
            Spacer(Modifier.height(12.dp))
            SettingRow(0, 3, Icons.Outlined.Language, "Unterwegs-Zugang (VPN)",
                if (vpnOn) "Eingerichtet – unterwegs automatisch an" else "FRITZ!Box-VPN in der App einrichten", onClick = { vpnOpen = true })
            SettingRow(1, 3, Icons.Outlined.Notifications, "Server-Nachrichten",
                if (alertsOn) "An – Warnungen vom Server kommen hier an" else "Aus – mit dem Admin-Passwort einschalten",
                onClick = { setAlerts(!alertsOn) }) { Toggle(alertsOn, setAlerts) }
            SettingRow(2, 3, Icons.Outlined.AdminPanelSettings, "Verwaltung", "Server-Status und Einstellungen (nur Admin)",
                onClick = { onDismiss(); c.startActivity(Intent(c, AdminActivity::class.java)) })
            Spacer(Modifier.height(12.dp))
            SettingRow(0, 1, Icons.Outlined.Key, "BCC-Schlüssel",
                when (keyState) {
                    BccKeys.State.READY -> "Deine Dateien sind Ende-zu-Ende verschlüsselt – nur deine Geräte können sie sehen. Tippen: Geräte koppeln"
                    BccKeys.State.LOCKED -> "Dieses Handy ist noch nicht gekoppelt – tippen zum Koppeln"
                    BccKeys.State.ERROR -> "Gerade nicht erreichbar"
                    else -> "Wird geladen …"
                }, onClick = { keysOpen = true })
            Spacer(Modifier.height(12.dp))
            SettingRow(0, 1, Icons.Outlined.Info, "BCC-App",
                "Version ${appVersion(c)}\nDeine Dateien, Handy-Backups und der Familienordner auf dem BCC-NAS.")
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { confirm = true }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.AutoMirrored.Outlined.Logout, null); Spacer(Modifier.width(8.dp)); Text("Abmelden")
            }
        }
    }

    if (vpnOpen) VpnDialog { vpnOpen = false; refresh() }
    if (keysOpen) KeySheet { keysOpen = false }
    if (alertsAsk) TextDialog("Server-Nachrichten einschalten", "", "Einschalten", { alertsAsk = false }, password = true,
        note = "Der Server meldet sich hier, wenn etwas nicht stimmt (Festplatte, Ausfall, USB-Gerät) und vor dem Nachtmodus. " +
            "Eine zusätzliche App ist nicht nötig.") { pw ->
        withContext(Dispatchers.IO) { Alerts.enable(c, pw) }
        alertsOn = true
        val act = c as? android.app.Activity
        if (Build.VERSION.SDK_INT >= 33 && !Alerts.canNotify(c)) act?.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 13)
        // without this Android may pause the connection while the phone sleeps -> messages would come late
        val pm = c.getSystemService(android.os.PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(c.packageName)) try {
            c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + c.packageName)))
        } catch (e: Exception) { }
        toast(c, "Server-Nachrichten sind an")
    }
    if (alertsOff) ConfirmDialog("Server-Nachrichten ausschalten?", "Dieses Handy bekommt dann keine Warnungen vom Server mehr.", "Ausschalten",
        { alertsOff = false }) { Alerts.disable(c); alertsOn = false; alertsOff = false }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, shape = RoundedCornerShape(36.dp), icon = { Icon(Icons.AutoMirrored.Outlined.Logout, null) }, title = { Text("Abmelden?") },
        text = { Text("Auch die automatische Foto- und Ordner-Sicherung stoppt. Auf dem NAS bleibt alles erhalten.") },
        confirmButton = { Button(onClick = {
            lastUsage = null; lastMissing = null            // the next person must not see these numbers
            confirm = false; onDismiss(); onLogout()
        }) { Text("Abmelden") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Abbrechen") } })
}

private fun appVersion(c: Context) = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (e: Exception) { "?" }

@Composable
private fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit) = Switch(checked, onChange,
    thumbContent = if (checked) ({ Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null)

/** Last row of the backup group: is everything on the NAS, how far is the running backup, and "Jetzt sichern". */
@Composable
private fun BackupRow(info: BackupInfo, onRun: () -> Unit) {
    val line = backupLine(info)
    Segment(2, 3) {
        // backup finished: the cloud with the check hops once
        val hop = rememberHop(info.missing != null, line.done)
        Box(Modifier.graphicsLayer { scaleX = hop; scaleY = hop }.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center) {
            Icon(if (line.done) Icons.Outlined.CloudDone else Icons.Outlined.CloudOff, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(line.title, style = MaterialTheme.typography.titleMedium)
            Text(line.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (info.running) {
                val bar = Modifier.fillMaxWidth().padding(top = 8.dp)
                if (line.fraction != null) LinearWavyProgressIndicator(progress = { line.fraction }, modifier = bar) else LinearWavyProgressIndicator(bar)
            }
        }
        Spacer(Modifier.width(8.dp))
        FilledTonalButton(onClick = onRun, enabled = !info.running && !info.off, shapes = ButtonDefaults.shapes()) { Text("Jetzt sichern") }
    }
}

/** Storage bar: thick and round, fills up with a soft spring when the sheet opens. */
@Composable
private fun Meter(label: String, used: Long?, quota: Long?) {
    val pct = if (used != null && quota != null && quota > 0) used.toFloat() / quota else 0f
    val fill = remember { Animatable(0f) }
    LaunchedEffect(pct) { fill.animateTo(pct.coerceIn(0f, 1f), spring(dampingRatio = 0.8f, stiffness = 60f)) }
    val bad = pct >= .9f
    val color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(if (used == null) "" else if (pct >= 1f) "voll" else if (bad) "fast voll" else "${(pct * 100).toInt()} %", style = MaterialTheme.typography.labelLarge,
                color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LinearProgressIndicator(progress = { fill.value.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(10.dp), color = color,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest, strokeCap = StrokeCap.Round)
        Text(if (used == null || quota == null) "Wird geladen …" else "${bytes(used)} von ${bytes(quota)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
