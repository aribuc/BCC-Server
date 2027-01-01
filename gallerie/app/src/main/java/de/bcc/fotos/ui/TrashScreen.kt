package de.bcc.fotos.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import de.bcc.fotos.MainViewModel
import de.bcc.fotos.MainViewModel.NasTrashState
import de.bcc.fotos.R
import de.bcc.fotos.backup.Backup
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.SPACE_FAMILY
import de.bcc.fotos.data.TrashEntry

/**
 * One trash for phone and NAS, like in other gallery apps: tapping opens the picture, a long press or "Select" picks
 * several. It follows by itself when another app changes the phone's trash.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(vm: MainViewModel, onOpen: (Int) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    var asks by remember { mutableStateOf(vm.phone.canStopAsking) }
    var access by remember { mutableStateOf(Backup.hasPermission(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        asks = vm.phone.canStopAsking
        access = Backup.hasPermission(context)
        vm.openTrash()
    }
    val allowPhotos = rememberPhotoAccess {
        access = Backup.hasPermission(context)
        vm.openTrash()
        vm.refresh()
    }

    val trash = vm.trash
    val entries = trash?.entries.orEmpty()
    val picked = vm.trashPicked
    /** Entries the question is about; an empty list = the whole trash. */
    var asking by remember { mutableStateOf<List<TrashEntry>?>(null) }
    val chosen = remember(trash, picked) { picked?.mapNotNull { trash?.byKey?.get(it) }.orEmpty() }
    val columns = rememberSaveable { mutableIntStateOf(4) }
    val now = remember(trash) { System.currentTimeMillis() / 1000 }
    BackHandler(picked != null) { vm.trashPicked = null }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        contentWindowInsets = pageInsets(),
        topBar = {
            AnimatedContent(picked != null, label = "auswahl") { selecting ->
                if (selecting) TopAppBar(
                    title = {
                        val n = chosen.size
                        FitText(if (n == 0) stringResource(R.string.trash_pick) else pluralStringResource(R.plurals.selected_n, n, n), androidx.compose.material3.LocalTextStyle.current)
                    },
                    navigationIcon = { IconButton(onClick = { vm.trashPicked = null }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    actions = {
                        val all = chosen.size == entries.size
                        TextButton(onClick = { vm.trashPicked = if (all) emptySet() else trash?.byKey?.keys }) {
                            Text(stringResource(if (all) R.string.free_up_select_none else R.string.free_up_select_all))
                        }
                    },
                ) else LargeTopAppBar(
                    title = { Text(stringResource(R.string.trash_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                    actions = {
                        if (entries.isNotEmpty()) {
                            TextButton(onClick = { vm.trashPicked = emptySet() }, enabled = !vm.trashBusy) { Text(stringResource(R.string.pick)) }
                            TextButton(onClick = { asking = emptyList() }, enabled = !vm.trashBusy) { Text(stringResource(R.string.trash_empty_action)) }
                        }
                    },
                    scrollBehavior = scroll,
                )
            }
        },
        bottomBar = {
            AnimatedVisibility(picked != null && entries.isNotEmpty(), enter = expandVertically(), exit = shrinkVertically()) {
                val on = chosen.isNotEmpty() && !vm.trashBusy
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FilledTonalButton(onClick = { vm.restoreTrash(chosen) }, enabled = on, modifier = Modifier.weight(1f).heightIn(min = 52.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                            BarLabel(Icons.Outlined.Restore, stringResource(R.string.restore))
                        }
                        Button(
                            onClick = { asking = chosen }, enabled = on, modifier = Modifier.weight(1f).heightIn(min = 52.dp), contentPadding = PaddingValues(horizontal = 12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                        ) { BarLabel(Icons.Outlined.DeleteForever, stringResource(R.string.delete_forever)) }
                    }
                }
            }
        },
    ) { padding ->
        val hints: @Composable () -> Unit = {
            TrashHints(
                vm, access, empty = entries.isEmpty(),
                offer = asks && vm.offerManage && entries.any { it.phone.isNotEmpty() },
                onAccess = allowPhotos,
            )
        }
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                trash == null -> Loading()
                entries.isEmpty() -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    hints()
                    EmptyState(Icons.Outlined.Delete, stringResource(R.string.trash_empty_title), stringResource(R.string.trash_empty_text), Modifier.padding(vertical = 48.dp))
                }
                else -> PhotoGrid(
                    trash.photos, vm::thumbUrl, onOpen, Modifier.fillMaxSize(),
                    // with the buttons below, the space for Android's own bar is already in there
                    contentPadding = PaddingValues(bottom = if (picked == null) LocalBottomSpace.current else 0.dp),
                    selected = picked.orEmpty(),
                    onSelect = { vm.trashPicked = it },
                    header = hints,
                    dates = false,
                    columnsState = columns,
                    selecting = picked != null,
                    marks = { p -> trash.byKey[p.key]?.let { TrashMarks(it, now, picked != null, columns.intValue) } },
                )
            }
            // over the pictures, so that nothing moves
            if (vm.trashBusy || (vm.trashNas == NasTrashState.LOADING && trash != null)) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    asking?.let { list ->
        PurgeDialog(vm, list.ifEmpty { entries }, all = list.isEmpty(), onDismiss = { asking = null })
    }
}

@Composable
private fun BarLabel(icon: ImageVector, text: String) {
    // with a very large font the words need the room
    val icons = LocalDensity.current.fontScale <= 1.3f
    if (icons) Icon(icon, null, Modifier.size(20.dp))
    FitText(text, MaterialTheme.typography.labelLarge, Modifier.padding(start = if (icons) 8.dp else 0.dp))
}

/** Above the pictures: how long they stay, and what is missing and why. */
@Composable
private fun TrashHints(vm: MainViewModel, access: Boolean, empty: Boolean, offer: Boolean, onAccess: () -> Unit) {
    val openManage = rememberManageMedia()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!empty) Text(stringResource(R.string.trash_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when (vm.trashNas) {
            NasTrashState.AWAY -> Hint(Icons.Outlined.CloudOff, stringResource(R.string.trash_nas_away))
            NasTrashState.LOCKED -> Hint(Icons.Outlined.CloudOff, stringResource(R.string.trash_nas_locked))
            else -> {}
        }
        if (!vm.phone.keeps) Hint(Icons.Outlined.Smartphone, stringResource(R.string.trash_old_android))
        else if (!access) Card(stringResource(R.string.permission_title), stringResource(if (LocalNas.current) R.string.permission_text else R.string.permission_text_phone)) {
            FilledTonalButton(onClick = onAccess) { Text(stringResource(R.string.permission_button)) }
        }
        if (offer) Card(stringResource(R.string.manage_title), stringResource(R.string.manage_text)) {
            FilledTonalButton(onClick = { vm.manageOffered(); openManage() }) { Text(stringResource(R.string.manage_allow)) }
            TextButton(onClick = vm::manageOffered) { Text(stringResource(R.string.manage_no)) }
        }
    }
}

@Composable
private fun Hint(icon: ImageVector, text: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Card(title: String, text: String, buttons: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
        }
    }
}

/** Where it was deleted (top left), length of a video (top right), days left (bottom left). Tiny tiles stay free of it. */
@Composable
private fun BoxScope.TrashMarks(e: TrashEntry, now: Long, selecting: Boolean, columns: Int) {
    if (columns > 5) return
    val pill = Modifier.padding(4.dp).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50)).padding(horizontal = 6.dp, vertical = 2.dp)
    // grows with the font size of the phone, but only as far as a tile has room
    val density = LocalDensity.current
    val size = with(density) { (11.dp * density.fontScale.coerceIn(0.9f, 1.3f)).toSp() }
    val style = MaterialTheme.typography.labelSmall.copy(fontSize = size, lineHeight = size)
    val mark = @Composable { icon: ImageVector, text: Int -> Icon(icon, stringResource(text), Modifier.size(14.dp), tint = Color.White) }
    val time = e.duration?.takeIf { e.photo.video }?.let(::videoTime)
    Beside(
        left = {
            // while picking, the tick is here
            if (!selecting) Row(pill.padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (e.phone.isNotEmpty()) mark(Icons.Outlined.Smartphone, R.string.trash_on_phone)
                if (e.nas.isNotEmpty()) mark(Icons.Outlined.Cloud, R.string.trash_on_nas)
                else if (e.kept) mark(Icons.Outlined.CloudDone, R.string.trash_kept)
            }
        },
        // from the longest to the shortest: arrow and length, length, arrow
        right = if (!e.photo.video) emptyList() else listOf(true to true, false to true, true to false).filter { !it.second || time != null }.map { (arrow, length) ->
            @Composable {
                Row(pill, verticalAlignment = Alignment.CenterVertically) {
                    if (arrow) mark(Icons.Filled.PlayArrow, R.string.video)
                    if (length && time != null) Text(time, color = Color.White, style = style, maxLines = 1, softWrap = false)
                }
            }
        },
    )
    e.daysLeft(now)?.let { d ->
        val spoken = pluralStringResource(R.plurals.days_left, d, d)
        Text(
            pluralStringResource(R.plurals.days_short, d, d), Modifier.align(Alignment.BottomStart).then(pill).semantics { contentDescription = spoken },
            color = Color.White, style = style, maxLines = 1, softWrap = false,
        )
    }
}

/** Two things at the upper edge of a tile; of [right] the first one that fits next to [left]. */
@Composable
private fun Beside(left: @Composable () -> Unit, right: List<@Composable () -> Unit>) =
    Layout({ Box { left() }; right.forEach { it() } }, Modifier.fillMaxWidth()) { all, c ->
        val free = c.copy(minWidth = 0, minHeight = 0)
        val l = all.first().measure(free)
        val sizes = all.drop(1).map { it.measure(free) }
        val r = sizes.firstOrNull { l.width + it.width <= c.maxWidth } ?: sizes.lastOrNull()
        layout(c.maxWidth, maxOf(l.height, r?.height ?: 0)) {
            l.place(0, 0)
            r?.place(c.maxWidth - r.width, 0)
        }
    }

/** "30 days left · phone and server", for the large view. */
@Composable
fun trashState(e: TrashEntry): String {
    val where = stringResource(
        when {
            e.phone.isEmpty() -> R.string.trash_where_nas
            e.nas.isNotEmpty() -> R.string.trash_where_both
            e.kept -> R.string.trash_where_kept
            else -> R.string.trash_where_phone
        },
    )
    val days = e.daysLeft(remember(e) { System.currentTimeMillis() / 1000 }) ?: return where
    return pluralStringResource(R.plurals.days_left, days, days) + " · " + where
}

/** The one question before something is gone for good: how many, where, and what stays. */
@Composable
fun PurgeDialog(vm: MainViewModel, list: List<TrashEntry>, all: Boolean, onDismiss: () -> Unit) {
    val phone = list.count { it.phone.isNotEmpty() }
    val nas = list.count { it.nas.isNotEmpty() }
    val kept = list.count { it.kept }
    val family = list.count { e -> e.nas.any { it.media.space == SPACE_FAMILY } }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.DeleteForever, null) },
        title = { Text(stringResource(if (all) R.string.trash_empty_confirm_title else R.string.trash_purge_confirm_title), textAlign = TextAlign.Center) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (phone > 0) Counted(Icons.Outlined.Smartphone, pluralStringResource(R.plurals.purge_on_phone_n, phone, phone))
                if (nas > 0) Counted(Icons.Outlined.Cloud, pluralStringResource(R.plurals.purge_on_nas_n, nas, nas))
                Text(stringResource(R.string.purge_final))
                if (kept > 0) Text(pluralStringResource(if (kept == list.size) R.plurals.purge_kept_all_n else R.plurals.purge_kept_n, kept, kept))
                if (family > 0) Text(pluralStringResource(R.plurals.purge_family_n, family, family), color = MaterialTheme.colorScheme.error)
                if (all && vm.trashNas == NasTrashState.AWAY) Text(stringResource(R.string.purge_nas_stays))
                if (phone > 0 && vm.phone.asks) Text(stringResource(R.string.purge_android_asks), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(
                onClick = { onDismiss(); vm.purgeTrash(list) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            ) { Text(stringResource(R.string.delete_forever)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Counted(icon: ImageVector, text: String) = Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
    Text(text, style = MaterialTheme.typography.titleSmall)
}

/** Opens Android's page for "Medienverwaltung" of this app (there is one since Android 12). */
@Composable
fun rememberManageMedia(): () -> Unit {
    val context = LocalContext.current
    return remember(context) { { openManageMedia(context) } }
}

fun openManageMedia(context: android.content.Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val page = android.content.Intent(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA, android.net.Uri.fromParts("package", context.packageName, null))
    // some phones only know the list of all apps
    runCatching { context.startActivity(page) }.onFailure {
        runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA)) }
    }
}

/** Offered once, at the first deletion on the phone. Whatever the answer is, the deletion goes on afterwards. */
@Composable
fun ManageMediaDialog(onAllow: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNo,
        icon = { Icon(Icons.Outlined.Delete, null) },
        title = { Text(stringResource(R.string.manage_title), textAlign = TextAlign.Center) },
        text = { Text(stringResource(R.string.manage_text)) },
        confirmButton = { Button(onClick = onAllow) { Text(stringResource(R.string.manage_allow)) } },
        dismissButton = { TextButton(onClick = onNo) { Text(stringResource(R.string.manage_no)) } },
    )
}

/** The question before photos go into the trash. [keeps] = this Android has one for the phone's own photos. */
@Composable
fun DeleteDialog(list: List<Photo>, keeps: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val n = list.size
    val nas = list.count { it.nas != null }
    /** Copies whose original stays on the NAS (page of a phone folder). */
    val copies = list.count { it.nas == null && it.saved }
    val onPhone = list.any { it.onPhone != null }
    val forever = !keeps && nas == 0
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(if (forever) Icons.Outlined.DeleteForever else Icons.Outlined.Delete, null) },
        title = { Text(pluralStringResource(if (forever) R.plurals.delete_forever_title_n else R.plurals.delete_title_n, n, n), textAlign = TextAlign.Center) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (copies == n) Text(pluralStringResource(R.plurals.delete_copy_n, n, n))
                else if (copies > 0) Text(pluralStringResource(R.plurals.delete_copy_part_n, copies, copies))
                if (!forever) Text(pluralStringResource(R.plurals.delete_keeps_n, n, n))
                if (nas > 0 && list.any { it.nas != null && it.twin != null }) Text(stringResource(R.string.delete_both))
                // also for a copy that only turns up while deleting
                if (!keeps && (onPhone || nas > 0)) Text(stringResource(R.string.delete_android10), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(
                onClick = { onDismiss(); onConfirm() },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            ) { Text(stringResource(if (forever) R.string.delete_forever else R.string.move_to_trash)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
