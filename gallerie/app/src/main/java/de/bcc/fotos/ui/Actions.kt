package de.bcc.fotos.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.AutoAwesomeMosaic
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.outlined.PhoneAndroid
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.data.Album
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.toPhoto

/** Was man mit Fotos tun kann („Bearbeiten“ öffnet den eigenen Editor, editExternal eine andere App). */
class PhotoActions(
    /** „Teilen“: Familienmitglieder (geteiltes Album) oder eine andere App. */
    val share: (List<Photo>) -> Unit,
    val edit: (Photo) -> Unit,
    val favorite: (List<Photo>, Boolean) -> Unit,
    val archive: (List<Photo>, Boolean) -> Unit,
    /** Fragt nach und verschiebt in den Papierkorb (NAS) bzw. lässt Android nachfragen (nur auf dem Handy). */
    val delete: (List<Photo>, () -> Unit) -> Unit,
    val addToAlbum: (List<Photo>, () -> Unit) -> Unit,
    val saveToDevice: (Photo) -> Unit,
    /** Lädt NAS-Fotos aufs Handy und legt sie auf dem NAS in den Papierkorb (fragt vorher nach). */
    val moveToDevice: (List<Photo>, () -> Unit) -> Unit,
    /** Eigene NAS-Fotos in den gesperrten Ordner (null = gibt es hier nicht, z. B. ohne verschlüsselten Speicher). */
    val moveToLocked: ((List<Photo>, () -> Unit) -> Unit)? = null,
    /** Mit einer anderen App bearbeiten (Kopie). */
    val editExternal: ((Photo) -> Unit)? = null,
    /** Bearbeitete Fassung: Original wiederherstellen (fragt vorher nach). */
    val revert: ((Photo) -> Unit)? = null,
    /** Infos bearbeiten (Datum in UTC-Sekunden oder null, Ort, Beschreibung). */
    val editInfo: ((Photo, Long?, String, String) -> Unit)? = null,
    /** Bearbeitete Fassung: Ton, Farbe und Filter für „Bearbeitung einfügen“ merken. */
    val copyEdit: ((Photo) -> Unit)? = null,
    /** Auswahl: gemerkte Bearbeitung (Ton, Farbe, Filter) auf diese Fotos legen (fragt Ersetzen/Kopie). */
    val pasteEdit: ((List<Photo>, () -> Unit) -> Unit)? = null,
    /** Gibt es eine gemerkte Bearbeitung? (liest Compose-Zustand) */
    val hasCopiedEdit: () -> Boolean = { false },
    /** Auswahl von 2 bis 9 Bildern als Collage. */
    val collage: ((List<Photo>, () -> Unit) -> Unit)? = null,
    /** Androids Teilen-Menü (andere App). */
    val sendToApp: (List<Photo>) -> Unit = {},
    /** "Als Hintergrund festlegen" (asks for which screen). */
    val wallpaper: ((Photo) -> Unit)? = null,
    /** Puts the files on the phone into another folder there (asks which one). */
    val moveFolder: ((List<Photo>, () -> Unit) -> Unit)? = null,
) {
    companion object {
        /** For pages where pictures are only looked at. */
        val NONE = PhotoActions(
            share = {}, edit = {}, favorite = { _, _ -> }, archive = { _, _ -> }, delete = { _, _ -> },
            addToAlbum = { _, _ -> }, saveToDevice = {}, moveToDevice = { _, _ -> },
        )
    }
}

/** Auswahl einer Liste: Schlüssel der gewählten Fotos. Zurück-Taste hebt die Auswahl auf. */
@Composable
fun rememberSelection(photos: List<Photo>): androidx.compose.runtime.MutableState<Set<String>> {
    val state = rememberSaveable { mutableStateOf(emptySet<String>()) }
    BackHandler(state.value.isNotEmpty()) { state.value = emptySet() }
    // Nothing of it is left (deleted while the phone was turned): the list must open photos again instead of selecting them.
    LaunchedEffect(photos) { if (photos.isNotEmpty() && state.value.isNotEmpty() && photos.none { it.key in state.value }) state.value = emptySet() }
    return state
}

/**
 * Obere Leiste während der Auswahl: „3 ausgewählt“, Teilen, Zum Album, Löschen und ⋮ (Favorit, Archiv).
 * [onRemove] = „Aus Album entfernen“ (nur in Alben). [archiveMode] = Liste ist das Archiv.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionTopBar(
    selection: List<Photo>,
    actions: PhotoActions,
    onClear: () -> Unit,
    archiveMode: Boolean = false,
    onRemove: (() -> Unit)? = null,
    onImport: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    val onNas = selection.filter { de.bcc.fotos.data.photoTools(it.nas) }
    val canDelete = selection.any { it.nas == null || de.bcc.fotos.data.photoTools(it.nas) }
    val allFav = onNas.isNotEmpty() && onNas.all { it.nas?.favorite == true }
    val pasteTargets = onNas.filter { de.bcc.fotos.data.canEditHere(it.nas) }
    val canPaste = actions.pasteEdit != null && pasteTargets.isNotEmpty() && actions.hasCopiedEdit()
    val canCollage = actions.collage != null && selection.size in 2..9 && selection.none { it.video }
    val canMove = actions.moveFolder != null && selection.isNotEmpty() && selection.all { it.onPhone != null }
    TopAppBar(
        title = { FitText(pluralStringResource(R.plurals.selected_n, selection.size, selection.size), androidx.compose.material3.LocalTextStyle.current) },
        navigationIcon = { IconButton(onClick = onClear) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        actions = {
            if (onImport != null) {
                IconButton(onClick = onImport) { Icon(Icons.Outlined.AddPhotoAlternate, stringResource(R.string.import_action)) }
            }
            // Auswählen für eine andere App: nur ✓, kein Löschen/Album/Menü
            if (de.bcc.fotos.LocalPick.current != null) {
                IconButton(onClick = { actions.share(selection) }) { Icon(Icons.Filled.Check, stringResource(R.string.pick)) }
                return@TopAppBar
            }
            IconButton(onClick = { actions.share(selection) }) { Icon(Icons.Outlined.Share, stringResource(R.string.share)) }
            if (onNas.isNotEmpty()) {
                IconButton(onClick = { actions.addToAlbum(selection, onClear) }) {
                    Icon(Icons.Outlined.LibraryAdd, stringResource(R.string.add_to_album))
                }
            }
            if (canDelete) IconButton(onClick = { actions.delete(selection, onClear) }) { Icon(Icons.Outlined.Delete, stringResource(R.string.delete)) }
            if (onNas.isNotEmpty() || onRemove != null || canPaste || canCollage || canMove) {
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.more)) }
                    DropdownMenu(menu, { menu = false }, shape = MaterialTheme.shapes.large) {
                        if (canPaste) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.paste_edit)) },
                                leadingIcon = { Icon(Icons.Outlined.ContentPaste, null) },
                                onClick = { menu = false; actions.pasteEdit(pasteTargets, onClear) },
                            )
                        }
                        if (canCollage) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.collage)) },
                                leadingIcon = { Icon(Icons.Outlined.AutoAwesomeMosaic, null) },
                                onClick = { menu = false; actions.collage(selection, onClear) },
                            )
                        }
                        if (canMove) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.move_folder)) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null) },
                                onClick = { menu = false; actions.moveFolder(selection, onClear) },
                            )
                        }
                        if (onNas.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { Text(stringResource(if (allFav) R.string.remove_favorite else R.string.add_favorite)) },
                                leadingIcon = { Icon(if (allFav) Icons.Filled.Star else Icons.Outlined.StarBorder, null) },
                                onClick = { menu = false; actions.favorite(onNas, !allFav); onClear() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (archiveMode) R.string.unarchive else R.string.archive)) },
                                leadingIcon = { Icon(if (archiveMode) Icons.Outlined.Unarchive else Icons.Outlined.Archive, null) },
                                onClick = { menu = false; actions.archive(onNas, !archiveMode); onClear() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.move_to_phone)) },
                                leadingIcon = { Icon(Icons.Outlined.PhoneAndroid, null) },
                                onClick = { menu = false; actions.moveToDevice(onNas, onClear) },
                            )
                            actions.moveToLocked?.let { lockIt ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.locked_move)) },
                                    leadingIcon = { Icon(Icons.Outlined.Lock, null) },
                                    onClick = { menu = false; lockIt(onNas, onClear) },
                                )
                            }
                        }
                        if (onRemove != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.remove_from_album)) },
                                leadingIcon = { Icon(Icons.Outlined.RemoveCircleOutline, null) },
                                onClick = { menu = false; onRemove() },
                            )
                        }
                    }
                }
            }
        },
    )
}

/** „Hinzufügen zu …“: neues Album oder ein vorhandenes (wie in Google Fotos). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToAlbumSheet(
    albums: List<Album>,
    thumbUrl: (Long, Int) -> String,
    onPick: (Album) -> Unit,
    onNew: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var naming by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text(
            stringResource(R.string.add_to_album),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(start = 24.dp, bottom = 8.dp),
        )
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                SettingRow(stringResource(R.string.new_album), icon = Icons.Outlined.Add, onClick = { naming = true })
            }
            items(albums.filter { it.mine || it.shared }, key = { it.id }) { album ->
                SettingRow(
                    album.name,
                    pluralStringResource(R.plurals.album_count, album.count.toInt(), album.count.toInt()) +
                        if (album.shared) " · " + stringResource(R.string.album_shared_short) else "",
                    leading = {
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.size(48.dp)) {
                            Box(contentAlignment = Alignment.Center) {
                                val cover = album.cover
                                if (cover != null) {
                                    Thumb(NasMedia(id = cover).toPhoto(), 256, thumbUrl, Modifier.fillMaxSize())
                                } else {
                                    Icon(if (album.shared) Icons.Outlined.Groups else Icons.Outlined.PhotoAlbum, null)
                                }
                            }
                        }
                    },
                    onClick = { onPick(album) },
                )
            }
        }
    }
    if (naming) {
        NameDialog(stringResource(R.string.new_album), "", onDismiss = { naming = false }) { onNew(it) }
    }
}

/** Kleiner Dialog für einen Namen (neues Album, umbenennen). */
@Composable
fun NameDialog(title: String, initial: String, label: String = stringResource(R.string.album_name), icon: ImageVector = Icons.Outlined.PhotoAlbum, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(icon, null) },
        title = { Text(title) },
        text = {
            OutlinedTextField(
                name,
                { name = it.take(60) },
                label = { Text(label) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(onClick = { onDismiss(); onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
