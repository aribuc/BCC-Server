package de.bcc.fotos.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import de.bcc.fotos.MainViewModel
import de.bcc.fotos.R
import de.bcc.fotos.data.Photo
import de.bcc.fotos.e2e.LockedApi
import de.bcc.fotos.e2e.LockedDeviceInfo
import de.bcc.fotos.e2e.lockedRemoveBlocked
import de.bcc.fotos.findActivity

/**
 * Der gesperrte Ordner. Bilder kommen nur aus dem Speicher-Cache des ViewModels (nie Coil, nie Platte); solange dieser
 * Bildschirm zu sehen ist, setzt MainActivity FLAG_SECURE (keine Bildschirmfotos, schwarz in „Zuletzt verwendet“).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LockedScreen(vm: MainViewModel, onBack: () -> Unit) {
    val activity = LocalContext.current.findActivity()
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var viewing by remember { mutableStateOf<Int?>(null) }
    var devices by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf(false) }
    var anew by remember { mutableStateOf(false) }                // „Neu einrichten“ statt „Einrichten“
    var codeFor by remember { mutableStateOf<String?>(null) }      // "recover" | "save"
    var removing by remember { mutableStateOf<LockedDeviceInfo?>(null) }
    var approving by remember { mutableStateOf<LockedDeviceInfo?>(null) }
    var autoUnlock by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) { vm.lockedCheck() }
    // einmal beim Öffnen gleich nach Fingerabdruck/PIN fragen
    LaunchedEffect(vm.lockedState, vm.lockedOpen) {
        if (autoUnlock && !vm.lockedOpen && vm.lockedState == LockedApi.State.READY) {
            autoUnlock = false
            vm.lockedUnlock(activity)
        }
    }
    if (!vm.lockedOpen) { selection = emptySet(); viewing = null }
    BackHandler(selection.isNotEmpty()) { selection = emptySet() }

    val photos = vm.lockedPhotos
    val view = viewing
    if (view != null && vm.lockedOpen && view in photos.indices) {
        LockedViewer(vm, photos[view], onClose = { viewing = null }, onTakeOut = { p -> vm.moveFromLocked(listOf(p)) { viewing = null } })
        return
    }

    Scaffold(
        topBar = {
            if (selection.isNotEmpty()) {
                TopAppBar(
                    title = { FitText(pluralStringResource(R.plurals.selected_n, selection.size, selection.size), androidx.compose.material3.LocalTextStyle.current) },
                    navigationIcon = { IconButton(onClick = { selection = emptySet() }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                    actions = {
                        TextButton(onClick = {
                            val list = photos.filter { it.key in selection }
                            vm.moveFromLocked(list) { selection = emptySet() }
                        }) { Text(stringResource(R.string.locked_take_out)) }
                    },
                )
            } else {
                TopAppBar(
                    title = { Text(stringResource(R.string.locked_title)) },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                    actions = {
                        if (vm.lockedState != null && vm.lockedState != LockedApi.State.NONE) {
                            IconButton(onClick = { devices = true }) { Icon(Icons.Outlined.Devices, stringResource(R.string.locked_devices)) }
                        }
                        if (vm.lockedOpen) IconButton(onClick = { vm.lock() }) { Icon(Icons.Outlined.Lock, stringResource(R.string.locked_lock_now)) }
                    },
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                vm.lockedOpen -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    contentPadding = PaddingValues(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (!vm.lockedHasRecovery || vm.lockedOldCode) item(span = { GridItemSpan(maxLineSpan) }) {
                        Card(Modifier.padding(8.dp).fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text(stringResource(if (vm.lockedHasRecovery) R.string.locked_old_recovery else R.string.locked_no_recovery),
                                    style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = { codeFor = "save" }) { Text(stringResource(R.string.locked_save_recovery)) }
                            }
                        }
                    }
                    if (photos.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        EmptyState(Icons.Outlined.Lock, stringResource(R.string.locked_empty_title), stringResource(R.string.locked_empty_text),
                            Modifier.height(360.dp))
                    }
                    itemsIndexed(photos, key = { _, p -> p.key }) { i, p ->
                        val selected = p.key in selection
                        Box(
                            Modifier.animateItem().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainerHigh).combinedClickable(
                                onClick = {
                                    if (selection.isNotEmpty()) selection = if (selected) selection - p.key else selection + p.key
                                    else viewing = i
                                },
                                onLongClick = { selection = selection + p.key },
                            ),
                        ) {
                            val bmp by produceState<Bitmap?>(null, p.key) { value = vm.lockedThumb(p, 256) }
                            bmp?.let { Image(it.asImageBitmap(), p.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                            if (p.video) Icon(Icons.Outlined.PlayCircle, null, Modifier.align(Alignment.Center).size(32.dp), tint = Color.White)
                            if (selected) Icon(Icons.Filled.CheckCircle, null, Modifier.align(Alignment.TopStart).padding(6.dp),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                vm.lockedState == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                vm.lockedState == LockedApi.State.NONE -> EmptyState(Icons.Outlined.Lock, stringResource(R.string.locked_closed_title),
                    stringResource(R.string.locked_closed_text)) {
                    Button(onClick = { anew = false; setup = true }, enabled = !vm.lockedBusy) { Text(stringResource(R.string.locked_setup)) }
                }
                vm.lockedState == LockedApi.State.READY -> EmptyState(Icons.Outlined.Lock, stringResource(R.string.locked_closed_title),
                    stringResource(R.string.locked_closed_text)) {
                    Button(onClick = { vm.lockedUnlock(activity) }, enabled = !vm.lockedBusy) {
                        Icon(Icons.Outlined.LockOpen, null); Spacer(Modifier.size(8.dp)); Text(stringResource(R.string.locked_unlock))
                    }
                }
                else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val pending = vm.lockedState == LockedApi.State.PENDING
                    val code = vm.lockedHasRecovery                    // ohne Notfallkopie hilft kein Code
                    val full = maxHeight                               // große Schrift: lieber scrollen als abschneiden
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        EmptyState(Icons.Outlined.Lock, stringResource(R.string.locked_closed_title), stringResource(when {
                            pending -> if (code) R.string.locked_pending_text else R.string.locked_pending_text_plain
                            vm.lockedEmpty -> R.string.locked_anew_text
                            else -> if (code) R.string.locked_register_text else R.string.locked_register_text_plain
                        }), Modifier.heightIn(min = full)) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                if (vm.lockedEmpty && !pending) {
                                    Button(onClick = { anew = true; setup = true }, enabled = !vm.lockedBusy) { Text(stringResource(R.string.locked_anew)) }
                                    TextButton(onClick = { vm.lockedRegister(activity) }, enabled = !vm.lockedBusy) {
                                        Text(stringResource(R.string.locked_anew_not), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    }
                                } else if (!pending) Button(onClick = { vm.lockedRegister(activity) }, enabled = !vm.lockedBusy) {
                                    Text(stringResource(R.string.locked_register))
                                } else OutlinedButton(onClick = { vm.lockedCheck(asked = true) }, enabled = !vm.lockedBusy) {
                                    Text(stringResource(R.string.locked_check_again))
                                }
                                val fp = vm.lockedFingerprint
                                if (pending && fp != null) {
                                    Spacer(Modifier.height(12.dp))
                                    Text(stringResource(R.string.locked_my_fp, fp), style = MaterialTheme.typography.bodyMedium,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                                if (code) TextButton(onClick = { codeFor = "recover" }, enabled = !vm.lockedBusy) { Text(stringResource(R.string.locked_use_code)) }
                                if (vm.lockedEmpty && pending) TextButton(onClick = { anew = true; setup = true }, enabled = !vm.lockedBusy) {
                                    Text(stringResource(R.string.locked_anew))
                                }
                            }
                        }
                    }
                }
            }
            if (vm.lockedBusy) CircularProgressIndicator(Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(24.dp))
        }
    }

    if (setup) {
        AlertDialog(
            onDismissRequest = { setup = false },
            icon = { Icon(Icons.Outlined.Lock, null) },
            title = { Text(stringResource(R.string.locked_setup_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.locked_setup_text))
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.locked_setup_warning), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.locked_setup_update))
                }
            },
            confirmButton = { Button(onClick = { setup = false; vm.lockedSetup(activity, anew) }) { Text(stringResource(if (anew) R.string.locked_anew else R.string.locked_setup)) } },
            dismissButton = { TextButton(onClick = { setup = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    codeFor?.let { purpose ->
        var code by remember { mutableStateOf("") }
        var show by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { if (!vm.lockedBusy) codeFor = null },
            icon = { Icon(Icons.Outlined.Key, null) },
            title = { Text(stringResource(R.string.locked_code_title)) },
            text = {
                Column {
                    if (purpose == "save") Text(stringResource(R.string.locked_save_recovery_text))
                    else if (vm.lockedOldCode) Text(stringResource(R.string.locked_code_old))
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        code, { code = it; error = null }, label = { Text(stringResource(R.string.locked_code_hint)) }, singleLine = true,
                        isError = error != null,
                        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters, false, KeyboardType.Password, ImeAction.Done),
                        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { show = !show }) {
                                Icon(if (show) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    stringResource(if (show) R.string.locked_code_hide else R.string.locked_code_show))
                            }
                        },
                    )
                    error?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(enabled = code.isNotBlank() && !vm.lockedBusy, onClick = {
                    error = null
                    if (purpose == "save") vm.lockedSaveRecovery(code, { error = it }) { codeFor = null }
                    else vm.lockedRecover(activity, code, { error = it }) { codeFor = null }
                }) {
                    Text(stringResource(when {
                        vm.lockedBusy -> R.string.locked_code_busy
                        purpose == "save" -> R.string.locked_save_recovery
                        else -> R.string.locked_unlock
                    }))
                }
            },
            dismissButton = { TextButton(onClick = { codeFor = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    approving?.let { d ->
        AlertDialog(
            onDismissRequest = { approving = null },
            icon = { Icon(Icons.Outlined.Devices, null) },
            title = { Text(stringResource(R.string.locked_approve_title, d.name)) },
            text = { Text(stringResource(R.string.locked_approve_text, LockedApi.fingerprint(d.pub))) },
            confirmButton = {
                Button(onClick = { approving = null; vm.lockedApprove(d.id, d.pub) }, enabled = !vm.lockedBusy) {
                    Text(stringResource(R.string.locked_approve_ok))
                }
            },
            dismissButton = { TextButton(onClick = { approving = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    removing?.let { d ->
        val me = d.id == vm.lockedDeviceId
        val blocked = lockedRemoveBlocked(vm.lockedDevices, d.id, vm.lockedHasRecovery)
        AlertDialog(
            onDismissRequest = { removing = null },
            icon = { Icon(Icons.Outlined.Lock, null) },
            title = { Text(stringResource(R.string.locked_remove_title, d.name)) },
            text = {
                Text(
                    stringResource(
                        when {
                            blocked -> R.string.locked_remove_last
                            me -> R.string.locked_remove_this
                            else -> R.string.locked_remove_text
                        },
                        d.name,
                    ),
                    color = if (blocked || me) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified,
                )
            },
            confirmButton = {
                if (blocked) {
                    Button(onClick = { removing = null }) { Text(stringResource(R.string.ok)) }
                } else {
                    Button(
                        onClick = { removing = null; vm.lockedRemove(d.id) },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) { Text(stringResource(R.string.locked_remove)) }
                }
            },
            dismissButton = if (blocked) null else {
                { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } }
            },
        )
    }
    if (devices) {
        ModalBottomSheet(onDismissRequest = { devices = false }) {
            Column(Modifier.padding(horizontal = 24.dp).navigationBarsPadding()) {
                Text(stringResource(R.string.locked_devices), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                vm.lockedDevices.forEach { d ->
                    val me = d.id == vm.lockedDeviceId
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.bodyLarge)
                            val sub = listOfNotNull(
                                stringResource(R.string.locked_device_this).takeIf { me },
                                stringResource(R.string.locked_device_waiting).takeIf { d.wrap == null },
                            ).joinToString(" · ")
                            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.locked_fp, LockedApi.fingerprint(d.pub)), style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace)
                        }
                        if (d.wrap == null && vm.lockedOpen) TextButton(onClick = { approving = d }, enabled = !vm.lockedBusy) {
                            Text(stringResource(R.string.locked_approve))
                        }
                        TextButton(onClick = { removing = d }, enabled = !vm.lockedBusy) { Text(stringResource(R.string.locked_remove)) }
                    }
                }
                if (vm.lockedOpen && vm.lockedHasRecovery) {
                    TextButton(onClick = { devices = false; codeFor = "save" }) { Text(stringResource(R.string.locked_save_recovery)) }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/** Ein gesperrtes Foto groß: erst die Vorschau, dann das ganze Bild (beides nur im Speicher). Videos: nur Vorschau. */
@Composable
private fun LockedViewer(vm: MainViewModel, photo: Photo, onClose: () -> Unit, onTakeOut: (Photo) -> Unit) {
    BackHandler(onBack = onClose)
    val preview by produceState<Bitmap?>(null, photo.key) { value = vm.lockedThumb(photo, 1024) }
    val full by produceState<Bitmap?>(null, photo.key) { value = vm.lockedImage(photo) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        (full ?: preview)?.let { Image(it.asImageBitmap(), photo.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            ?: CircularProgressIndicator(Modifier.align(Alignment.Center))
        if (photo.video) {
            Icon(Icons.Outlined.PlayCircle, null, Modifier.align(Alignment.Center).size(64.dp), tint = Color.White)
            Text(stringResource(R.string.locked_video_hint), color = Color.White, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp))
        }
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.cancel), tint = Color.White) }
            Text(photo.name, color = Color.White, modifier = Modifier.weight(1f), maxLines = 1)
            TextButton(onClick = { onTakeOut(photo) }) {
                Icon(Icons.Outlined.Unarchive, null, tint = Color.White)
                Spacer(Modifier.size(6.dp))
                Text(stringResource(R.string.locked_take_out), color = Color.White)
            }
        }
    }
}
