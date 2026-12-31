package de.bcc.fotos.e2e

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Der BCC-Schlüssel der angemeldeten Person in der Gallerie (wie BccKeys in der BCC-App).
 * Ist die BCC-App auf dem Handy schon entsperrt, holt die Gallerie den Schlüssel still von dort (KeyShare) –
 * sonst Koppeln per QR-Code in der BCC-App auf einem anderen Gerät oder Wiederherstellungs-Code.
 */
object GalleryKeys {
    enum class State { OFF, LOADING, READY, LOCKED, ERROR }

    val state = MutableStateFlow(State.OFF)
    val version = MutableStateFlow(0)
    @Volatile var km: KeyManager? = null; private set
    @Volatile var http: JsonHttp? = null; private set

    private fun secrets(c: Context) = object : Secrets {
        override fun get(name: String) = Vault.get(c, name)
        override fun put(name: String, value: ByteArray?) = Vault.put(c, name, value)
    }

    /** start() lief schon für diese Anmeldung (bei ERROR wird es beim nächsten Aktualisieren wiederholt). */
    @Volatile var started = false; private set
    /** Der Server hat die Person auf den verschlüsselten Speicher umgestellt (auch bekannt, wenn das Handy noch nicht gekoppelt ist). */
    @Volatile var serverStore = false; private set

    /** Ohne Netz gestartet: der Schlüssel kommt vom letzten Start mit Netz; beim nächsten Aktualisieren wieder online versuchen. */
    @Volatile var offline = false; private set

    /**
     * Lädt den Schlüssel (oder legt ihn auf dem ersten Gerät an). Server ohne Schlüssel-API: still OFF.
     * `storeSeen`: das Handy war schon auf dem verschlüsselten Speicher – ohne Netz geht es dann mit dem gemerkten Stand weiter.
     */
    suspend fun start(c: Context, base: String, client: OkHttpClient, token: String, me: String, storeSeen: Boolean = false) {
        if (state.value == State.LOADING) return
        started = true
        // offline schon bereit: beim neuen Versuch bleibt die Bibliothek sichtbar, bis das Netz antwortet
        val retry = offline && state.value == State.READY
        if (!retry) state.value = State.LOADING
        val app = c.applicationContext
        val h = JsonHttp(base, client, token)
        val m = KeyManager(h, secrets(app), Vault.deviceId(app), Vault.deviceName(), me,
            sibling = { withContext(Dispatchers.IO) { KeyShare.fromOtherApps(app, me) } }, albums = true)
        http = h
        state.value = try {
            // Schlüssel erst, wenn der Server die Person auf den verschlüsselten Speicher umgestellt hat: vorher ist nichts
            // verschlüsselt, also kein neuer Schlüssel und keine Koppel-Frage (Kalender-Schlüssel bleiben unberührt).
            val mode = try { h.get("/api/store/spaces").optString("mode") }
                catch (e: java.io.IOException) { if (e is E2eException) throw e else null }
            if (mode == null) {
                // kein Netz: Schlüssel vom letzten Start mit Netz (die Fotos kommen aus der Kopie auf dem Handy)
                if (retry) return
                offline = true
                km = m
                if (storeSeen && m.loadOffline() == KeyManager.Status.READY) State.READY else State.ERROR
            } else if (mode != "store") {
                started = false          // beim nächsten Aktualisieren wieder nachsehen
                serverStore = false
                state.value = State.OFF
                version.value++
                return
            } else {
                km = m
                offline = false
                if (m.load() == KeyManager.Status.READY) State.READY else State.LOCKED
            }
        } catch (e: E2eException) {
            if (e.code == 404) State.OFF else State.ERROR
        } catch (e: Exception) { State.ERROR }
        serverStore = state.value == State.READY || state.value == State.LOCKED
        version.value++
    }

    fun ready(): KeyManager? = km.takeIf { state.value == State.READY }

    /** Der verschlüsselte Speicher, sobald der Server die Person umgestellt hat und der Schlüssel hier entsperrt ist. */
    fun store(c: Context): StoreFs? = BccStore.get(c)

    fun markReady() { state.value = State.READY; version.value++ }

    /**
     * Abmelden: Schlüssel und Bibliothek dieser Person auf dem Handy vergessen. Den Geräteschlüssel des gesperrten
     * Ordners nur mit [forgetLocked] (ausdrücklich „Dieses Gerät vergessen“) – nie bei abgelaufener Sitzung (401).
     */
    fun logout(c: Context, forgetLocked: Boolean = false) {
        km = null
        http = null
        started = false
        offline = false
        serverStore = false
        state.value = State.OFF
        BccStore.close(c)
        Vault.clear(c)
        if (forgetLocked) LockedDevice.reset(c)
    }
}

fun qrBitmap(text: String, size: Int = 640): Bitmap {
    val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
    val px = IntArray(size * size) { if (m[it % size, it / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}

/** Dieses Handy hat den Schlüssel noch nicht: QR-Code in der BCC-App eines gekoppelten Geräts scannen oder Wiederherstellungs-Code. */
@Composable
fun PairThisDeviceDialog(onClose: () -> Unit) {
    val km = GalleryKeys.km ?: return
    var code by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var askCode by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            val c = km.startPairing()
            code = c
            while (true) {
                delay(3000)
                if (km.pollPairing(c)) { GalleryKeys.markReady(); onClose(); break }
            }
        } catch (e: Exception) { error = e.message ?: "Fehler" }
    }
    AlertDialog(onDismissRequest = onClose, icon = { Icon(Icons.Outlined.Key, null) }, title = { Text("Dieses Handy koppeln") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Deine Fotos sind Ende-zu-Ende verschlüsselt. Öffne die BCC-App auf einem Gerät, das schon gekoppelt ist: " +
                    "Konto › BCC-Schlüssel › „Gerät koppeln“ und scanne diesen Code.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                val c = code
                if (c == null) { if (error == null) CircularProgressIndicator() }
                else {
                    val bmp = remember(c) { qrBitmap("bccpair:$c") }
                    Image(bmp.asImageBitmap(), "QR-Code", Modifier.size(220.dp))
                    Spacer(Modifier.height(8.dp))
                    Text(c, fontFamily = FontFamily.Monospace, fontSize = 22.sp, letterSpacing = 3.sp)
                    Text("gültig 10 Minuten", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
                if (km.hasRecovery) TextButton(onClick = { askCode = true }, modifier = Modifier.padding(top = 8.dp)) { Text("Mit Wiederherstellungs-Code entsperren") }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Später") } })
    if (askCode) RecoveryInputDialog(onClose = { askCode = false }) { input ->
        km.unlockWithCode(input)
        GalleryKeys.markReady()
        onClose()
    }
}

@Composable
private fun RecoveryInputDialog(onClose: () -> Unit, onCode: suspend (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = onClose, title = { Text("Wiederherstellungs-Code") },
        text = {
            Column {
                Text("Der Code aus 24 Zeichen, den du beim Einrichten bekommen hast.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(text, { text = it; error = null }, singleLine = true, modifier = Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && text.isNotBlank(), onClick = {
                busy = true
                scope.launch { try { onCode(text.trim()) } catch (e: Exception) { error = e.message ?: "Fehler" }; busy = false }
            }) { Text("Entsperren") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Abbrechen") } })
}

/** Zeigt einen neuen Wiederherstellungs-Code einmal an. */
@Composable
fun RecoveryCodeDialog(onClose: () -> Unit) {
    val km = GalleryKeys.ready() ?: return
    var code by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (code == null) onClose() }, icon = { Icon(Icons.Outlined.Key, null) }, title = { Text("Wiederherstellungs-Code") },
        text = {
            Column {
                if (code == null) Text("Für den Notfall: Gehen alle deine Geräte verloren, kommst du nur mit diesem Code wieder an deine " +
                    "verschlüsselten Fotos und Dateien. Ein neuer Code ersetzt einen alten.")
                else {
                    Text("Ausdrucken oder im Passwort-Manager speichern. Er wird nur jetzt angezeigt.")
                    Spacer(Modifier.height(12.dp))
                    Text(E2e.formatCode(code!!), fontFamily = FontFamily.Monospace, fontSize = 18.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (code == null) TextButton(onClick = { scope.launch { try { code = km.newRecoveryCode() } catch (e: Exception) { error = e.message } } }) { Text("Code anzeigen") }
            else TextButton(onClick = onClose) { Text("Gespeichert") }
        },
        dismissButton = { if (code == null) TextButton(onClick = onClose) { Text("Später") } })
}

/**
 * Fragen, die der Schlüssel braucht, über dem Hauptbildschirm: Handy koppeln (höchstens einmal am Tag),
 * Wiederherstellungs-Code einmal anbieten, wenn dieses Gerät den Schlüssel gerade angelegt hat.
 */
@Composable
fun KeyPrompts() {
    val c = LocalContext.current
    val state by GalleryKeys.state.collectAsState()
    val ver by GalleryKeys.version.collectAsState()
    val prefs = remember { c.getSharedPreferences("vault_ui", Context.MODE_PRIVATE) }
    var pairAsk by remember { mutableStateOf(false) }
    var codeAsk by remember { mutableStateOf(false) }
    LaunchedEffect(state, ver) {
        val km = GalleryKeys.km ?: return@LaunchedEffect
        if (state == GalleryKeys.State.LOCKED && System.currentTimeMillis() - prefs.getLong("pair_asked", 0) > 24 * 3600_000L) {
            prefs.edit().putLong("pair_asked", System.currentTimeMillis()).apply(); pairAsk = true
        }
        if (state == GalleryKeys.State.READY && km.createdNow && !km.hasRecovery && prefs.getLong("rc_asked", 0) == 0L) {
            prefs.edit().putLong("rc_asked", System.currentTimeMillis()).apply(); codeAsk = true
        }
    }
    if (pairAsk) PairThisDeviceDialog { pairAsk = false }
    if (codeAsk && !pairAsk) RecoveryCodeDialog { codeAsk = false }
}
