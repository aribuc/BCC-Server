package de.bcc.fotos.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.ScanQr
import de.bcc.fotos.data.serverQr

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LoginScreen(
    initialBase: String,
    initialUser: String,
    busy: Boolean,
    error: String?,
    onLogin: (base: String, user: String, pin: String, code: String) -> Unit,
    /** "Ohne Anmeldung weiter" */
    onSkip: () -> Unit,
) {
    var base by rememberSaveable { mutableStateOf(initialBase) }
    var code by rememberSaveable { mutableStateOf("") }      // from the QR code
    var user by rememberSaveable { mutableStateOf(initialUser) }
    // Password only in the memory of this screen, never stored (rememberSaveable would write it into the app's state).
    var pin by remember { mutableStateOf("") }
    var showPin by rememberSaveable { mutableStateOf(false) }
    val canLogin = !busy && base.isNotBlank() && user.isNotBlank() && pin.isNotEmpty()
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = {
        if (canLogin) {
            keyboard?.hide()                                // it would cover the error
            onLogin(base.trim(), user.trim(), pin, code)
            pin = ""
        }
    }

    val ctx = LocalContext.current
    val scan = rememberLauncherForActivityResult(ScanQr()) { text ->
        val qr = serverQr(text ?: return@rememberLauncherForActivityResult)
        if (qr == null) Toast.makeText(ctx, R.string.login_scan_other, Toast.LENGTH_LONG).show()
        else { base = qr.address; code = qr.code }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LoginIcon()
            Text(stringResource(R.string.login_title), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(R.string.login_text),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(onClick = { scan.launch(Unit) }, enabled = !busy, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Icon(Icons.Outlined.QrCodeScanner, null, Modifier.padding(end = 12.dp))
                Text(stringResource(R.string.login_scan))
            }
            Text(
                stringResource(R.string.login_scan_text), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = base,
                onValueChange = { base = it; code = "" },
                label = { Text(stringResource(R.string.login_server)) },
                placeholder = { Text("192.168.1.20") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = user,
                onValueChange = { user = it },
                label = { Text(stringResource(R.string.login_user)) },
                singleLine = true,
                // like an e-mail address: only then no keyboard "corrects" a name
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, false, KeyboardType.Email, ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it },
                label = { Text(stringResource(R.string.login_pin)) },
                singleLine = true,
                visualTransformation = if (showPin) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                trailingIcon = {
                    IconButton(onClick = { showPin = !showPin }) {
                        Icon(
                            if (showPin) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            stringResource(if (showPin) R.string.login_hide_pin else R.string.login_show_pin),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            AnimatedVisibility(error != null) {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Button(onClick = submit, enabled = canLogin, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                if (busy) LoadingIndicator(Modifier.padding(0.dp)) else Text(stringResource(R.string.login_button))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(onClick = onSkip, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.login_skip)) }
                Text(
                    stringResource(R.string.login_skip_text), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The app does not know the certificate of this server yet: only somebody who can read the code in the administration of the
 * server gets further. What the server itself sent is not shown, that would be the code a wrong server wants to see typed.
 */
@Composable
fun ServerCodeDialog(wrong: Boolean, onCode: (String) -> Unit, onDismiss: () -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val full = code.count { it.isLetterOrDigit() } >= 16
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Dns, null) },
        title = { Text(stringResource(R.string.server_new_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.server_new_text))
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.take(40) },
                    label = { Text(stringResource(R.string.server_code)) },
                    placeholder = { Text("XXXX-XXXX-XXXX-XXXX") },
                    singleLine = true,
                    isError = wrong,
                    supportingText = if (wrong) ({ Text(stringResource(R.string.server_code_wrong)) }) else null,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (full) onCode(code) }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { Button(onClick = { onCode(code) }, enabled = full) { Text(stringResource(R.string.server_code_ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun LoginIcon() {
    // like the app icon: of the 108 dp picture the centre (72 dp) can be seen
    Box(
        Modifier.padding(top = 24.dp).size(88.dp).clip(MaterialTheme.shapes.extraLarge)
            .background(Brush.verticalGradient(listOf(Color(0xFF2A0F6B), Color(0xFF5B21D6)))),
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(132.dp))
    }
}

@Preview(showBackground = true)
@Composable
private fun LoginPreview() {
    BccTheme { LoginScreen("", "", busy = false, error = null, { _, _, _, _ -> }, {}) }
}
