package de.bccfamilie.kalender

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Key
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First start: log in with name + PIN (the PIN is not sent: SRP), then the BCC key: created here when the person
 * has none yet, taken from another BCC app on this phone, or brought over by pairing (code/QR approved in the BCC app
 * on a paired device). The recovery code and - for keys of older calendar versions - the calendar password still work.
 */
private sealed interface Step {
    data object Login : Step
    data object Loading : Step
    data class Recovery(val bundle: KeyBundle, val identity: Identity, val code: String? = null) : Step
    data class Locked(val bundle: KeyBundle) : Step
    data class Code(val bundle: KeyBundle) : Step
    data class Password(val bundle: KeyBundle) : Step
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SetupScreen(onDone: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<Step>(if (Secure.token(c) != null) Step.Loading else Step.Login) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val key = remember {
        BccKey(Api.keyApi(c.applicationContext), Secure.deviceId(c), Secure.deviceName(), sibling = {
            val me = Secure.user(c)
            if (me == null) null else withContext(Dispatchers.IO) { KeyShare.fromOtherApps(c.applicationContext, me) }
        })
    }

    suspend fun finish(b: KeyBundle, id: Identity) {
        Secure.saveIdentity(c, b, id)
        Store.unlocked()
        onDone()
    }

    suspend fun afterLogin() {
        when (val r = key.load()) {
            is BccKey.Result.Ready -> if (r.createdNow) {
                Secure.saveIdentity(c, r.bundle, r.identity)
                // own calendar right away; the family calendar comes with the first sync
                runCatching { Store.load(); Store.createCalendar(cap(Secure.user(c) ?: "Ich"), PALETTE[6].second) }
                step = Step.Recovery(r.bundle, r.identity)
            } else finish(r.bundle, r.identity)
            is BccKey.Result.Locked -> step = Step.Locked(r.bundle)
        }
    }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { block() } catch (e: Exception) { error = e.message ?: "Error" }
            busy = false
        }
    }

    var newServer by remember { mutableStateOf<java.security.cert.X509Certificate?>(null) }   // not known yet: asks for its code
    var entered by remember { mutableStateOf("" to "") }      // name and PIN, to go on with after the code
    var scanned by remember { mutableStateOf("") }            // code of the server, from its QR code
    fun login() = run {
        val (name, pin) = entered
        val r = try { Api.login(c, name, pin) } catch (e: Offline) {
            if (e.cause is javax.net.ssl.SSLException) newServer = withContext(Dispatchers.IO) { ServerTrust.unknown(c, Server.host) }
            if (newServer != null) return@run
            throw e
        }
        entered = "" to ""
        Secure.saveLogin(c, r.getString("user"), r.getString("token"))
        step = Step.Loading
        try { afterLogin() } catch (e: Exception) { step = Step.Login; throw e }
    }

    LaunchedEffect(Unit) {
        if (step == Step.Loading) try { afterLogin() } catch (e: Exception) { error = e.message; step = Step.Login }
    }

    newServer?.let { ca ->
        NewServerDialog(ca, scanned, onTrusted = { newServer = null; login() }, onDismiss = { newServer = null; error = it })
    }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(84.dp).clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                Icon(if (step is Step.Login || step is Step.Loading) Icons.Filled.CalendarMonth else Icons.Filled.Key, null, Modifier.size(44.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            AnimatedContent(step, label = "setup", contentKey = { it::class }) { s ->
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    when (s) {
                        Step.Loading -> LoadingIndicator(Modifier.size(64.dp))
                        Step.Login -> LoginForm(busy) { name, pin, code -> entered = name to pin; scanned = code; login() }
                        is Step.Recovery -> if (s.code == null) RecoveryOffer(busy,
                            onCreate = { run { val (code, nb) = key.newRecoveryCode(s.bundle, s.identity); Secure.saveBundle(c, nb); step = s.copy(bundle = nb, code = code) } },
                            onLater = { run { finish(s.bundle, s.identity) } })
                        else CodeScreen(s.code, busy) { run { finish(s.bundle, s.identity) } }
                        is Step.Locked -> PairScreen(key, s.bundle, onReady = { id -> run { finish(s.bundle, id) } },
                            onCode = if (s.bundle.mkRc != null) ({ step = Step.Code(s.bundle) }) else null,
                            onPassword = if (s.bundle.mkPw != null) ({ step = Step.Password(s.bundle) }) else null)
                        is Step.Code -> UnlockForm(true, busy, onBack = { step = Step.Locked(s.bundle) }) { v ->
                            run {
                                val id = withContext(Dispatchers.Default) { key.unlockWithCode(s.bundle, v) }
                                runCatching { key.register(s.bundle) }
                                finish(s.bundle, id)
                            }
                        }
                        is Step.Password -> UnlockForm(false, busy, onBack = { step = Step.Locked(s.bundle) }) { pw ->
                            run {
                                val id = try { withContext(Dispatchers.Default) { Keys.unlockWithPassword(s.bundle, pw) } }
                                    catch (e: Exception) { throw Exception("Wrong calendar password.") }
                                runCatching { key.register(s.bundle) }
                                finish(s.bundle, id)
                            }
                        }
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
        }
    }
}

@Composable
private fun Title(title: String, text: String) {
    Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

@Composable
private fun BigButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(text) }
}

@Composable
private fun LoginForm(busy: Boolean, onLogin: (name: String, pin: String, code: String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    val c = androidx.compose.ui.platform.LocalContext.current
    var server by remember { mutableStateOf(Server.host) }
    var editServer by remember { mutableStateOf(server.isEmpty()) }
    var code by remember { mutableStateOf("") }
    Title("BCC Calendar", "Sign in with your name and your PIN – like on the file website.")
    ScanServerButton(!busy) { address, qr -> server = address; code = qr }
    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, false, KeyboardType.Email))      // only then no keyboard "corrects" a name
    OutlinedTextField(pin, { pin = it }, label = { Text("PIN") }, singleLine = true, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
    if (editServer) OutlinedTextField(server, { server = it.trim(); code = "" }, label = { Text("Address of the server") }, singleLine = true,
        shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
        supportingText = { Text("The router shows it in its list of devices, for example 192.168.178.20") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    else androidx.compose.material3.TextButton({ editServer = true }) { Text("Server: $server · change") }
    BigButton(if (busy) "Signing in …" else "Sign in", !busy && name.isNotBlank() && pin.isNotBlank() && Server.valid(server)) {
        Server.set(c, server); onLogin(name.trim(), pin, code)
    }
    Text("Only at home in the Wi-Fi, or elsewhere with the VPN of the BCC app.", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

@Composable
private fun CodeScreen(code: String, busy: Boolean, onOk: () -> Unit) {
    var noted by remember { mutableStateOf(false) }
    Title("Recovery code", "Write this code down or print it and put it in a safe place. " +
        "If you have no paired device any more, only this code gets you back to your events.")
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Text(Crypto.formatCode(code).chunked(15).joinToString("\n"), Modifier.padding(24.dp), fontFamily = FontFamily.Monospace,
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, letterSpacing = 2.sp)
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Checkbox(noted, { noted = it })
        Text("I have written down the code.")
    }
    BigButton(if (busy) "One moment …" else "Done", !busy && noted, onOk)
}

@Composable
private fun RecoveryOffer(busy: Boolean, onCreate: () -> Unit, onLater: () -> Unit) {
    Title("Your BCC key is ready", "Your events are encrypted on the phone. Not even the server can read them. " +
        "You do not need a password for that. You pair more devices with a code.\n\n" +
        "To get back to your events without this phone too, you can write down a recovery code.")
    BigButton(if (busy) "One moment …" else "Make a recovery code", !busy, onCreate)
    TextButton(onClick = onLater, enabled = !busy) { Text("Later") }
}

fun qrBitmap(text: String, size: Int = 640): android.graphics.Bitmap {
    val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
    val px = IntArray(size * size) { if (m[it % size, it / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888)
}

/**
 * The person has a BCC key, but not on this phone: show a pairing code (QR + text) for the BCC app on a paired
 * device and wait. Meanwhile also asks the other BCC apps on this phone again (BCC app unlocked in between).
 */
@Composable
private fun PairScreen(key: BccKey, bundle: KeyBundle, onReady: (Identity) -> Unit, onCode: (() -> Unit)?, onPassword: (() -> Unit)?) {
    var pairing by remember { mutableStateOf<BccKey.Pairing?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var round by remember { mutableStateOf(0) }
    LaunchedEffect(round) {
        problem = null
        try {
            key.fromSibling(bundle)?.let { onReady(it); return@LaunchedEffect }
            val p = key.startPairing()
            pairing = p
            val until = System.currentTimeMillis() + 9 * 60_000
            while (System.currentTimeMillis() < until) {
                kotlinx.coroutines.delay(2500)
                val id = try { key.pollPairing(bundle, p) } catch (e: ApiError) { if (e.code == 404) break else throw e }
                    ?: key.fromSibling(bundle)
                if (id != null) { onReady(id); return@LaunchedEffect }
            }
            pairing = null
            problem = "The code has expired."
        } catch (e: Exception) {
            pairing = null
            problem = e.message ?: "Error"
        }
    }
    Title("Pair this phone", "On a device where you are already signed in, open the BCC app: " +
        "Account › BCC key › Pair a device. Scan the QR code or type the code.")
    val p = pairing
    if (p != null) {
        val bmp = remember(p.code) { qrBitmap("bccpair:${p.code}") }
        Surface(shape = RoundedCornerShape(24.dp), color = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(232.dp)) {
            androidx.compose.foundation.Image(bmp.asImageBitmap(), "QR code for pairing", Modifier.padding(16.dp).fillMaxSize())
        }
        Text(p.code.chunked(4).joinToString("-"), fontFamily = FontFamily.Monospace, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 3.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text("Waiting for approval …", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else if (problem != null) {
        Text(problem!!, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        BigButton("Get a new code", true) { round++ }
    } else LoadingIndicator(Modifier.size(64.dp))
    if (onCode != null) TextButton(onClick = onCode) { Text("With the recovery code") }
    if (onPassword != null) TextButton(onClick = onPassword) { Text("With the old calendar password") }
}

@Composable
private fun UnlockForm(code: Boolean, busy: Boolean, onBack: () -> Unit, onUnlock: (String) -> Unit) {
    var v by remember { mutableStateOf("") }
    if (!code) {
        Title("Calendar password", "Enter the calendar password that you once chose in the calendar app.")
        OutlinedTextField(v, { v = it }, label = { Text("Calendar password") }, singleLine = true, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        BigButton(if (busy) "Unlocking …" else "Unlock", !busy && v.isNotEmpty()) { onUnlock(v) }
    } else {
        Title("Recovery code", "Enter the code that you wrote down when you set it up.")
        OutlinedTextField(v, { v = it }, label = { Text("Code") }, singleLine = true, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace))
        BigButton(if (busy) "Checking …" else "Next", !busy && v.isNotBlank()) { onUnlock(v) }
    }
    TextButton(onClick = onBack) { Text("Back to pairing") }
}
