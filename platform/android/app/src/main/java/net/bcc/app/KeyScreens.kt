package net.bcc.app

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Pause before the next try after the key could not be loaded (e.g. the VPN was still connecting): 2 s, doubling, at most 30 s. */
fun keyRetryWait(attempt: Int): Long = (2000L shl attempt.coerceIn(0, 4)).coerceAtMost(30_000L)

/** Only a failed load is tried again; OFF/LOCKED/READY are real answers from the server. */
fun keyRetryNeeded(s: BccKeys.State) = s == BccKeys.State.ERROR

/** The person's BCC key in this app (one per login). */
object BccKeys {
    enum class State { OFF, LOADING, READY, LOCKED, ERROR }

    val state = MutableStateFlow(State.OFF)
    /** Bumped when lists inside the key manager changed (family devices waiting, devices). */
    val version = MutableStateFlow(0)
    var km: KeyManager? = null; private set

    private fun http(api: NasApi) = object : Http {
        override suspend fun get(path: String) = api.getJson(path)
        override suspend fun post(path: String, body: JSONObject) = api.postJson(path, body)
        override suspend fun put(path: String, body: JSONObject) = api.putJson(path, body)
        override suspend fun delete(path: String) = api.deleteJson(path)
    }

    private fun secrets(c: Context) = object : Secrets {
        override fun get(name: String) = Vault.get(c, name)
        override fun put(name: String, value: ByteArray?) = Vault.put(c, name, value)
    }

    /** Loads (or on the first device: creates) the key. Quietly does nothing on a server without the key API. */
    suspend fun start(c: Context, api: NasApi, me: String) {
        if (state.value == State.LOADING) return
        state.value = State.LOADING
        val m = KeyManager(http(api), secrets(c.applicationContext), Vault.deviceId(c), Vault.deviceName(), me,
            sibling = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { KeyShare.fromOtherApps(c.applicationContext, me) } })
        state.value = try {
            // Keys only once the server has switched this person to the encrypted store: before that nothing is
            // encrypted, so no key is created and nobody is asked to pair (calendar keys stay untouched).
            if (http(api).get("/api/store/spaces").optString("mode") != "store") { km = null; state.value = State.OFF; version.value++; return }
            km = m
            if (m.load() == KeyManager.Status.READY) State.READY else State.LOCKED
        } catch (e: ApiException) {
            if (e.code == 404) State.OFF else State.ERROR
        } catch (e: Exception) { State.ERROR }
        version.value++
    }

    fun ready(): KeyManager? = km.takeIf { state.value == State.READY }

    fun logout(c: Context) {
        km = null
        state.value = State.OFF
        Vault.clear(c)
        c.getSharedPreferences("vault_ui", Context.MODE_PRIVATE).edit().clear().apply()       // the next person gets the questions, too
    }

    fun markReady() { state.value = State.READY; version.value++ }
}

fun qrBitmap(text: String, size: Int = 640): Bitmap {
    val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
    val px = IntArray(size * size) { if (m[it % size, it / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}

/** This phone has no key yet, but the person has one: pair via QR on another device or type the recovery code. */
@Composable
fun PairThisDeviceDialog(onClose: () -> Unit) {
    val km = BccKeys.km ?: return
    var code by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var askCode by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            km.pair({ code = it }, { error = it?.let(::errorText) })
            BccKeys.markReady(); onClose()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { error = errorText(e) }
    }
    AlertDialog(onDismissRequest = onClose, title = { Text("Pair this phone") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Your files are end-to-end encrypted. Open the BCC app on a device that is already paired: " +
                    "Account › BCC key › “Pair a device” and scan this code.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                val c = code
                if (c == null) { if (error == null) CircularProgressIndicator() }
                else {
                    val bmp = remember(c) { qrBitmap("bccpair:$c") }
                    Image(bmp.asImageBitmap(), "QR code", Modifier.size(220.dp))
                    Spacer(Modifier.height(8.dp))
                    Text(c, fontFamily = FontFamily.Monospace, fontSize = 22.sp, letterSpacing = 3.sp)
                    Text("valid for 10 minutes", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
                if (km.hasRecovery) TextButton(onClick = { askCode = true }, modifier = Modifier.padding(top = 8.dp)) { Text("Unlock with the recovery code") }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Later") } })
    if (askCode) TextDialog("Recovery code", "", "Unlock", { askCode = false },
        note = "The code of 24 characters that you got when you set it up.") { input ->
        km.unlockWithCode(input)
        BccKeys.markReady()
        onClose()
    }
}

/** Shows a new recovery code once. */
@Composable
fun RecoveryCodeDialog(onClose: () -> Unit) {
    val km = BccKeys.ready() ?: return
    var code by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (code == null) onClose() }, icon = { Icon(Icons.Filled.Key, null) }, title = { Text("Recovery code") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (code == null) Text("For an emergency: if all your devices are lost, only this code gets you back to your " +
                    "encrypted files. A new code replaces an old one.")
                else {
                    Text("Print it or save it in the password manager. It is only shown now.")
                    Spacer(Modifier.height(12.dp))
                    Text(E2e.formatCode(code!!), fontFamily = FontFamily.Monospace, fontSize = 18.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (code == null) TextButton(onClick = { scope.launch { try { code = km.newRecoveryCode() } catch (e: Exception) { error = e.message } } }) { Text("Show the code") }
            else TextButton(onClick = onClose) { Text("Saved") }
        },
        dismissButton = { if (code == null) TextButton(onClick = onClose) { Text("Later") } })
}

/** Account › BCC key: pair another device, devices, recovery code. */
@Composable
fun KeySheet(onClose: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by BccKeys.state.collectAsState()
    val ver by BccKeys.version.collectAsState()
    var devices by remember { mutableStateOf<List<Device>>(emptyList()) }
    var pairReq by remember { mutableStateOf<PairRequest?>(null) }
    var typeCode by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Device?>(null) }
    var unlock by remember { mutableStateOf(false) }
    val km = BccKeys.km
    LaunchedEffect(state, ver) { devices = try { BccKeys.ready()?.devices() ?: emptyList() } catch (e: Exception) { emptyList() } }
    // waiting family devices (e.g. the family laptop in MediaSorter or BCC-Sync): ask the server fresh each time this opens
    var waiting by remember { mutableStateOf<List<FamilyDevice>?>(null) }
    var famError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state, ver) {
        val k = BccKeys.ready() ?: return@LaunchedEffect
        try { k.syncSpaces(); famError = null; waiting = k.familyDevices } catch (e: Exception) { famError = e.message ?: "Error"; waiting = emptyList() }
    }
    fun ask(code: String) = scope.launch {
        try { pairReq = km?.pairInfo(code) }
        catch (e: Exception) { toast(c, if (e is ApiException && e.code == 404) "The code is unknown or has expired." else e.message ?: "Error") }
    }
    val scanner = androidx.activity.compose.rememberLauncherForActivityResult(ScanQr()) { t ->
        if (t == null) return@rememberLauncherForActivityResult
        if (t.startsWith("bccpair:")) ask(t) else toast(c, "This is not a BCC pairing code.")
    }
    fun scan() = scanner.launch(Unit)
    AlertDialog(onDismissRequest = onClose, icon = { Icon(Icons.Filled.Key, null) }, title = { Text("BCC key") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    BccKeys.State.READY -> {
                        Text("Your files are encrypted and decrypted on this phone. The server sees neither their content nor their names.",
                            style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = { scan() }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Filled.QrCodeScanner, null); Spacer(Modifier.width(8.dp)); Text("Pair a device") }
                        TextButton(onClick = { typeCode = true }) { Text("Type the code instead of scanning") }
                        GroupTitle("Paired devices")
                        devices.forEach { d ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Devices, null)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(d.name + if (d.me) " (this one)" else "")
                                    d.lastSeen?.let { Text("last seen ${relTime(it)}", style = MaterialTheme.typography.bodySmall) }
                                }
                                if (!d.me) TextButton(onClick = { removing = d }) { Text("Remove") }
                            }
                        }
                        GroupTitle("Family devices")
                        when {
                            waiting == null -> Text("Checking …", style = MaterialTheme.typography.bodySmall)
                            famError != null -> Text("Could not check: $famError", style = MaterialTheme.typography.bodySmall)
                            waiting!!.isEmpty() -> Text("No family device is waiting for approval.", style = MaterialTheme.typography.bodySmall)
                        }
                        waiting.orEmpty().forEach { d ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Devices, null)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(d.name)
                                    Text("wants to open the family folder", style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(onClick = { scope.launch {
                                    try { km?.approveFamilyDevice(d); toast(c, "“${d.name}” approved."); BccKeys.version.value++ }
                                    catch (e: Exception) { toast(c, e.message ?: "Error") }
                                } }) { Text("Approve") }
                            }
                        }
                        TextButton(onClick = { recovery = true }) { Text(if (km?.hasRecovery == true) "New recovery code" else "Set up a recovery code") }
                    }
                    BccKeys.State.LOCKED -> {
                        Text("This phone is not paired yet.")
                        Button(onClick = { unlock = true }) { Text("Pair now") }
                    }
                    BccKeys.State.LOADING -> CircularProgressIndicator()
                    else -> Text("The server does not know the encryption yet or cannot be reached.")
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Done") } })
    if (typeCode) TextDialog("Pairing code", "", "Next", { typeCode = false }, note = "The code of 8 characters below the QR code.") { ask(it).join() }
    pairReq?.let { r ->
        AlertDialog(onDismissRequest = { pairReq = null }, title = { Text("Approve the device?") },
            text = { Text("“${r.name}” wants to open your encrypted files. Only approve it if this is your device and you see the code yourself right now.") },
            confirmButton = { TextButton(onClick = {
                scope.launch { try { km?.approve(r); toast(c, "Freigegeben."); BccKeys.version.value++ } catch (e: Exception) { toast(c, e.message ?: "Error") }; pairReq = null }
            }) { Text("Approve") } },
            dismissButton = { TextButton(onClick = { pairReq = null }) { Text("Cancel") } })
    }
    removing?.let { d ->
        ConfirmDialog("Remove “${d.name}”?", "The device is signed out and can no longer get your files.", "Remove", { removing = null }) {
            scope.launch { try { km?.removeDevice(d.id); BccKeys.version.value++ } catch (e: Exception) { toast(c, e.message ?: "Error") } }
        }
    }
    if (recovery) RecoveryCodeDialog { recovery = false }
    if (unlock) PairThisDeviceDialog { unlock = false }
}

/** Questions the key needs from the person, shown over the main screen: pair this phone, recovery code once, family devices. */
@Composable
fun KeyPrompts(api: NasApi, me: String) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by BccKeys.state.collectAsState()
    val ver by BccKeys.version.collectAsState()
    LaunchedEffect(me) {
        BccKeys.start(c, api, me)
        // a failed first try (no network yet, VPN still connecting) must not leave the files empty until the app restarts
        var attempt = 0
        while (keyRetryNeeded(BccKeys.state.value)) { delay(keyRetryWait(attempt++)); BccKeys.start(c, api, me) }
    }
    val prefs = remember { c.getSharedPreferences("vault_ui", Context.MODE_PRIVATE) }
    var pairAsk by remember { mutableStateOf(false) }
    var codeAsk by remember { mutableStateOf(false) }
    LaunchedEffect(state, ver) {
        val km = BccKeys.km ?: return@LaunchedEffect
        if (state == BccKeys.State.LOCKED && System.currentTimeMillis() - prefs.getLong("pair_asked", 0) > 24 * 3600_000L) {
            prefs.edit().putLong("pair_asked", System.currentTimeMillis()).apply(); pairAsk = true
        }
        // recovery code: offered after creating the key, then at most once a month while there is none and only one device
        if (state == BccKeys.State.READY && !km.hasRecovery && System.currentTimeMillis() - prefs.getLong("rc_asked", 0) > 30L * 24 * 3600_000L) {
            val single = try { km.devices().size <= 1 } catch (e: Exception) { false }
            if (km.createdNow || single) { prefs.edit().putLong("rc_asked", System.currentTimeMillis()).apply(); codeAsk = true }
        }
    }
    if (pairAsk) PairThisDeviceDialog { pairAsk = false }
    if (codeAsk && !pairAsk) RecoveryCodeDialog { codeAsk = false }
    var skipped by remember { mutableStateOf(setOf<String>()) }
    val fam = remember(ver, state, skipped) { (BccKeys.ready()?.familyDevices ?: emptyList()).filter { it.name !in skipped } }
    fam.firstOrNull()?.let { d ->
        AlertDialog(onDismissRequest = {}, title = { Text("Approve the family device?") },
            text = { Text("“${d.name}” wants to open the family folder. Approve it?") },
            confirmButton = { TextButton(onClick = { scope.launch { try { BccKeys.ready()?.approveFamilyDevice(d) } catch (e: Exception) { toast(c, e.message ?: "Error") }; BccKeys.version.value++ } }) { Text("Approve") } },
            dismissButton = { TextButton(onClick = { skipped = skipped + d.name }) { Text("Later") } })
    }
}
