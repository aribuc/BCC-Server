package de.bccfamilie.kalender

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.security.cert.X509Certificate

const val WRONG_SERVER_CODE = "The code does not fit this server."

private val SERVER_QR = Regex("bccserver:([a-z0-9.-]{1,253})(?::[0-9]{1,5})?/((?:[0-9a-z]{4}-?){4})", RegexOption.IGNORE_CASE)

/** Address and Server-Code from the QR code in the administration of a server (docs/server-code.md), null = some other QR code. */
fun serverQr(text: String): Pair<String, String>? =
    SERVER_QR.matchEntire(text.trim())?.let { it.groupValues[1] to it.groupValues[2] }?.takeIf { Server.valid(it.first) }

/** Button on the sign-in screen: [onServer] gets the address and the code to compare the server with (for [NewServerDialog]). */
@Composable
fun ScanServerButton(enabled: Boolean = true, onServer: (address: String, code: String) -> Unit) {
    val c = LocalContext.current
    val scan = rememberLauncherForActivityResult(ScanQr()) { text ->
        val qr = serverQr(text ?: return@rememberLauncherForActivityResult)
        if (qr == null) Toast.makeText(c, "This is not a QR code of a BCC server.", Toast.LENGTH_LONG).show()
        else onServer(qr.first, qr.second)
    }
    FilledTonalButton(onClick = { scan.launch(Unit) }, enabled = enabled) {
        Icon(Icons.Filled.QrCodeScanner, null, Modifier.padding(end = 12.dp))
        Text("Scan the QR code of the server")
    }
}

/**
 * "Neuer Server": the person types the code of a server the app does not know yet. It never shows the code of the certificate
 * it got: that would be the wrong one if somebody else answers. With the right code [scanned] from the QR code there is
 * nothing to type. (The same file is in every app, see ServerTrust.)
 */
@Composable
fun NewServerDialog(ca: X509Certificate, scanned: String, onTrusted: () -> Unit, onDismiss: (error: String?) -> Unit) {
    val c = LocalContext.current
    if (remember(ca) { ServerTrust.matches(scanned, ca) }) {
        LaunchedEffect(ca) { ServerTrust.save(c, ca); onTrusted() }
        return
    }
    val focus = remember { FocusRequester() }
    var code by remember { mutableStateOf("") }
    var wrong by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(scanned.isNotEmpty()) }
    val confirm = {
        if (ServerTrust.matches(code, ca)) { ServerTrust.save(c, ca); onTrusted() }
        else if (++wrong >= 5) onDismiss(WRONG_SERVER_CODE)
        else error = true
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(onDismissRequest = { onDismiss(null) }, title = { Text("New server") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("The app does not know this server yet. Enter the server code. You find it in the administration under “Connect devices” and at the end of the setup.")
                OutlinedTextField(code, { if (it.length <= 32) { code = it; error = false } }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                    label = { Text("Server code") }, placeholder = { Text("XXXX-XXXX-XXXX-XXXX", fontFamily = FontFamily.Monospace) },
                    textStyle = androidx.compose.material3.MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                    isError = error, supportingText = if (error) ({ Text(WRONG_SERVER_CODE) }) else null,
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false, KeyboardType.Ascii, ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (ServerTrust.complete(code)) confirm() }))
            }
        },
        confirmButton = { TextButton(onClick = confirm, enabled = ServerTrust.complete(code)) { Text("Connect") } },
        dismissButton = { TextButton(onClick = { onDismiss(null) }) { Text("Cancel") } })
}
