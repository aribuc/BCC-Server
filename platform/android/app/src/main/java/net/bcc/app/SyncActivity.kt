@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/** Settings page for the automatic backup: photo sync, backed-up phone folders, status. Opened from the account sheet. */
class SyncActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (SyncPrefs(this).token == null) {      // logging in happens on the app's start page
            toast(this, "Please sign in in the app first.")
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        setContent { BccTheme { SyncScreen(onBack = { finish() }) } }
    }
}

/**
 * The switch for the photo backup with everything behind it: asks for the photos (and notifications), starts the first run and
 * goes back to off without access. The same on this page and in the account sheet.
 */
@Composable
fun rememberPhotoSwitch(prefs: SyncPrefs, onChange: (Boolean) -> Unit): (Boolean) -> Unit {
    val c = LocalContext.current
    val media = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPhotoAccess(c)) SyncJob.runNow(c)
        else {
            prefs.photos = false; onChange(false)
            toast(c, "Without access to the photos the photo backup does not work. Please choose “Allow all”.")
            // refused twice: Android does not ask any more, only its settings page helps
            val ask = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
            if ((c as? android.app.Activity)?.shouldShowRequestPermissionRationale(ask) == false)
                c.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.packageName)))
        }
    }
    return { on ->
        prefs.photos = on; onChange(on)
        val perms = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
        if (on) { if (perms.any { c.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) media.launch(perms) else SyncJob.runNow(c) }
    }
}

private data class SyncState(val progress: String, val lastRun: Long, val lastResult: String, val lastOk: Boolean, val off: Boolean)

private fun syncState(p: SyncPrefs) = SyncState(if (Syncer.running.get()) p.progress.ifBlank { "Connecting …" } else "",      // the stored text alone could be left over from a run that was killed
    p.lastRun, p.lastResult, p.lastOk, !p.photos && p.folders.isEmpty())

@Composable
private fun SyncScreen(onBack: () -> Unit) {
    val c = LocalContext.current
    val prefs = remember { SyncPrefs(c) }
    var photos by remember { mutableStateOf(prefs.photos) }
    var mirror by remember { mutableStateOf(prefs.deleteMirror) }
    var folders by remember { mutableStateOf(prefs.folders) }
    var askMirror by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf(syncState(prefs)) }

    // the status changes while the backup runs in the background -> refresh it while the page is visible
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { while (true) { state = syncState(prefs); folders = prefs.folders; delay(1500) } }
    }

    val setPhotos = rememberPhotoSwitch(prefs) { photos = it }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && addFolder(c, prefs, uri)) {
            folders = prefs.folders
            if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    var regrant by remember { mutableStateOf<SyncPrefs.Folder?>(null) }
    val again = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val f = regrant
        regrant = null
        if (uri != null && f != null) {
            if (regrantFolder(c, prefs, f, uri)) toast(c, "The access to “${f.label}” is back.")
            else toast(c, "That was another folder – please choose “${f.label}”.")
            folders = prefs.folders
        }
    }
    fun setMirror(on: Boolean) { if (on) askMirror = true else { prefs.deleteMirror = false; mirror = false } }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeTopAppBar(title = { Text("Backup & photo sync", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                scrollBehavior = scroll,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer))
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(),
            bottom = pad.calculateBottomPadding() + 32.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item {
                Text("Runs automatically in the background as soon as the phone is in a Wi-Fi – at home or elsewhere with the VPN.",
                    Modifier.padding(start = 4.dp, end = 4.dp, bottom = 16.dp), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item { Appear(from = 0.9f) { StatusCard(state) { SyncJob.runNow(c); toast(c, "Starts as soon as there is Wi-Fi.") } } }

            item { GroupTitle("Photos & videos", Modifier.padding(top = 8.dp)) }
            item {
                SettingRow(0, 2, Icons.Filled.PhotoLibrary, "Back up photos & videos",
                    "Photos of the camera go to Phone backup › this phone › Fotos › year › month › day", onClick = { setPhotos(!photos) }) {
                    Switch(photos, { setPhotos(it) }, thumbContent = if (photos) ({ Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null)
                }
            }
            item {
                SettingRow(1, 2, Icons.Filled.DeleteSweep, "Delete deleted photos too",
                    if (mirror) "On – deleted on the phone = also deleted on the server (30 days in the trash)" else "Off – the server keeps all photos, even when you make room on the phone",
                    onClick = { setMirror(!mirror) }) {
                    Switch(mirror, { setMirror(it) }, thumbContent = if (mirror) ({ Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null)
                }
            }

            item { GroupTitle("Folders of the phone", Modifier.padding(top = 8.dp)) }
            item {
                Text("These folders are backed up – separate from your files. You can look at them in the app under “Phone backup”.",
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            itemsIndexed(folders, key = { _, f -> f.uri }) { i, f ->
                val access = remember(folders, state) { hasFolderAccess(c, f) }
                Segment(i, folders.size + 1, Modifier.animateItem(), padding = PaddingValues(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    onClick = if (access) null else ({ regrant = f; again.launch(Uri.parse(f.uri)) })) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Folder, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(f.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!access) Text("Access missing – tap and choose the same folder", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error)
                    }
                    IconButton(onClick = {
                        try { c.contentResolver.releasePersistableUriPermission(Uri.parse(f.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                        prefs.folders = prefs.folders.filter { it.uri != f.uri }
                        folders = prefs.folders
                        toast(c, "“${f.label}” is no longer backed up. The backup stays.")
                    }) { Icon(Icons.Filled.RemoveCircleOutline, "Stop backing up", tint = MaterialTheme.colorScheme.error) }
                }
            }
            item(key = "add") {
                Segment(folders.size, folders.size + 1, Modifier.animateItem(), onClick = { pick.launch(null) }) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.onPrimary)
                    }
                    Spacer(Modifier.width(16.dp))
                    Text("Add a folder", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            item {
                Text("Tip: for example Download, Documents or WhatsApp › Media. What you delete on the phone stays in the backup.",
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Text("Signed in as ${prefs.user} · device “${prefs.device}”", Modifier.fillMaxWidth().padding(top = 28.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }

    if (askMirror) ConfirmDialog("Delete on the server too?",
        "When you delete a photo on the phone, it is deleted on the server too. It then stays in the trash of the server for another 30 days.\n\n" +
            "Off = the server keeps all photos, even when you make room on the phone.", "Yes, delete too", { askMirror = false }) {
        prefs.volumes = emptySet(); prefs.deleteMirror = true; mirror = true
    }
}

/** Big rounded status card: a turning shape while the backup runs, a check when all is saved. */
@Composable
private fun StatusCard(s: SyncState, onRun: () -> Unit) {
    val running = s.progress.isNotBlank()
    val title = statusTitle(s.off, running, s.lastRun, s.lastOk, s.lastResult)
    val bad = title == "The last backup had problems"
    val icon = when {
        running -> Icons.Filled.CloudSync
        bad -> Icons.Filled.ErrorOutline
        title == "Everything is backed up" -> Icons.Filled.CloudDone
        else -> Icons.Filled.Schedule
    }
    val container = if (bad) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
    val onContainer = if (bad) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
    val turn = rememberInfiniteTransition(label = "sync")
    val angle by turn.animateFloat(0f, 360f, infiniteRepeatable(tween(6_000, easing = LinearEasing)), label = "angle")
    Surface(shape = RoundedCornerShape(28.dp), color = container, contentColor = onContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp).graphicsLayer { rotationZ = if (running) angle else 0f }
                    .clip(MaterialShapes.Cookie9Sided.toShape()).background(onContainer.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(28.dp).graphicsLayer { rotationZ = if (running) -angle else 0f })
                }
                Spacer(Modifier.width(16.dp))
                AnimatedContent(title, label = "title", transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) }) { t ->
                    Text(t, style = MaterialTheme.typography.titleLarge)
                }
            }
            AnimatedContent(running, label = "detail", transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) }) { r ->
                Text(when {
                    r -> s.progress
                    s.off -> "Switch on below what should be backed up."
                    s.lastRun == 0L -> "The first backup starts as soon as the phone is in a Wi-Fi."
                    else -> "Last time: " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, java.util.Locale.UK).format(Date(s.lastRun)) +
                        (if (s.lastResult.isNotBlank()) "\n${s.lastResult}" else "")
                }, style = MaterialTheme.typography.bodyMedium)
            }
            AnimatedVisibility(running, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp), color = onContainer, trackColor = onContainer.copy(alpha = 0.18f))
            }
            Button(onClick = onRun, shapes = ButtonDefaults.shapes(), enabled = !running, modifier = Modifier.height(48.dp)) { Text("Back up now") }
        }
    }
}

/** Remembers a chosen phone folder (readable after restarts) under a unique name. Returns false if it was already there. */
private fun addFolder(c: Context, prefs: SyncPrefs, uri: Uri): Boolean {
    prefs.folders.firstOrNull { sameFolder(Uri.parse(it.uri), uri) }?.let { f ->
        if (regrantFolder(c, prefs, f, uri)) toast(c, "The access to “${f.label}” is back.")
        return false
    }
    c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
    var label = c.contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Folder"
    label = label.replace("/", "-")
    val taken = prefs.folders.map { it.label }.toSet()
    var unique = label
    var i = 2
    while (unique in taken) unique = "$label ($i)".also { i++ }
    prefs.folders = prefs.folders + SyncPrefs.Folder(uri.toString(), unique)
    SyncJob.schedule(c)
    SyncJob.runNow(c)
    return true
}

/** Same phone folder? (compares the folder, not the spelling of the address) */
fun sameFolder(a: Uri, b: Uri): Boolean = try {
    a.authority == b.authority && DocumentsContract.getTreeDocumentId(a) == DocumentsContract.getTreeDocumentId(b)
} catch (e: Exception) { a == b }

/** May the app still read this backup folder? (lost after the move to the new app - Android keeps it per app) */
fun hasFolderAccess(c: Context, f: SyncPrefs.Folder): Boolean {
    val u = Uri.parse(f.uri)
    return c.contentResolver.persistedUriPermissions.any { it.isReadPermission && sameFolder(it.uri, u) }
}

/** The user picked [uri] to give the access to [f] back. False if it is a different folder. */
fun regrantFolder(c: Context, prefs: SyncPrefs, f: SyncPrefs.Folder, uri: Uri): Boolean {
    if (!sameFolder(Uri.parse(f.uri), uri)) return false
    c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (uri.toString() != f.uri) prefs.folders = prefs.folders.map { if (it.uri == f.uri) it.copy(uri = uri.toString()) else it }
    SyncJob.schedule(c)
    SyncJob.runNow(c)
    return true
}
