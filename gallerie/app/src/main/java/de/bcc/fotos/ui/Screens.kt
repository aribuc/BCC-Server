package de.bcc.fotos.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.PersonRemove
import androidx.compose.material.icons.automirrored.outlined.ExitToApp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.backup.Backup
import de.bcc.fotos.data.Album
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.toPhoto

/** Oben und seitlich frei, unten bis an den Rand: dort halten die Listen selbst Platz ([LocalBottomSpace]). */
@Composable
internal fun pageInsets() = WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)

@Composable
private fun OfflineBanner(visible: Boolean) {
    AnimatedVisibility(visible) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.CloudOff, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    stringResource(R.string.offline),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}

/** Zeitleiste mit Rückblicken oben; lange drücken wählt aus. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotosScreen(
    photos: List<Photo>,
    memories: List<MemoryCard>,
    user: String,
    loading: Boolean,
    offline: Boolean,
    thumbUrl: (Long, Int) -> String,
    actions: PhotoActions,
    onOpen: (List<Photo>, Int) -> Unit,
    onSettings: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    fun granted() = Backup.hasPermission(context)
    var hasPermission by remember { mutableStateOf(granted()) }
    val allowPhotos = rememberPhotoAccess {
        hasPermission = granted()
        if (hasPermission) onRefresh()
    }
    val selection = rememberSelection(photos)
    val selected = remember(photos, selection.value) { photos.filter { it.key in selection.value } }
    var showing by remember { mutableStateOf<MemoryCard?>(null) }
    showing?.let { card -> MemorySlideshow(card, thumbUrl) { showing = null } }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        contentWindowInsets = pageInsets(),
        topBar = {
            androidx.compose.animation.AnimatedContent(selected.isNotEmpty(), label = "auswahl") { selecting ->
            if (selecting) {
                SelectionTopBar(selected, actions, onClear = { selection.value = emptySet() })
            } else {
                LargeTopAppBar(
                    title = { Text(stringResource(R.string.tab_photos)) },
                    actions = { IconButton(onClick = onSettings) { Avatar(user) } },
                    scrollBehavior = scroll,
                )
            }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OfflineBanner(offline && photos.isNotEmpty())
            if (!hasPermission) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.permission_title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(if (LocalNas.current) R.string.permission_text else R.string.permission_text_phone), style = MaterialTheme.typography.bodyMedium)
                        FilledTonalButton(onClick = allowPhotos, modifier = Modifier.padding(top = 8.dp)) {
                            Text(stringResource(R.string.permission_button))
                        }
                    }
                }
            }
            when {
                photos.isNotEmpty() -> PhotoGrid(
                    photos, thumbUrl, { onOpen(photos, it) }, Modifier.fillMaxSize(),
                    selected = selection.value,
                    onSelect = { selection.value = it },
                    header = {
                        androidx.compose.foundation.layout.Column {
                            GreetingHeader(photos, thumbUrl) { onOpen(photos, it) }
                            if (memories.isNotEmpty()) MemoriesRow(memories, thumbUrl) { showing = it }
                        }
                    },
                )
                loading -> Loading()
                offline -> EmptyState(Icons.Outlined.CloudOff, stringResource(R.string.offline_title), stringResource(R.string.offline)) {
                    FilledTonalButton(onClick = onRefresh) { Text(stringResource(R.string.retry)) }
                }
                else -> EmptyState(
                    Icons.Outlined.PhotoLibrary, stringResource(R.string.empty_photos_title),
                    stringResource(if (LocalNas.current) R.string.empty_photos_text else R.string.empty_photos_phone),
                )
            }
        }
    }
}

/** Was in „Sammlungen“ geöffnet werden kann. */
sealed interface Collection {
    data object Favorites : Collection
    data object Videos : Collection
    data object Archive : Collection
    data object Trash : Collection
    data object Duplicates : Collection
    data object Import : Collection
    data object Locked : Collection
    data object Cleanup : Collection
    data class OfAlbum(val album: Album) : Collection
    data class Folder(val name: String) : Collection
}

/** „Sammlungen“: Favoriten, Videos, Archiv, Papierkorb, Alben und Ordner auf dem Handy. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CollectionsScreen(
    albums: List<Album>,
    favorites: List<Photo>,
    videos: List<Photo>,
    folders: List<Pair<String, List<Photo>>>,
    offline: Boolean,
    thumbUrl: (Long, Int) -> String,
    onOpen: (Collection) -> Unit,
    onNewAlbum: (String) -> Unit,
    /** „Gesperrt“ zeigen (nur mit dem verschlüsselten Speicher). */
    locked: Boolean = false,
    /** Partnerfreigabe starten (null = gibt es hier nicht). */
    onPartner: (() -> Unit)? = null,
) {
    var naming by rememberSaveable { mutableStateOf(false) }
    val nas = LocalNas.current
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        contentWindowInsets = pageInsets(),
        topBar = { LargeTopAppBar(title = { Text(stringResource(R.string.tab_collections)) }, scrollBehavior = scroll) },
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(160.dp),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + LocalBottomSpace.current),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            if (offline) item(span = { GridItemSpan(maxLineSpan) }) { OfflineBanner(true) }
            // stars, archive, duplicates and albums are on the NAS
            if (nas) item { ShortcutTile(stringResource(R.string.favorites), Icons.Filled.Star) { onOpen(Collection.Favorites) } }
            item { ShortcutTile(stringResource(R.string.videos), Icons.Outlined.VideoLibrary) { onOpen(Collection.Videos) } }
            if (nas) item { ShortcutTile(stringResource(R.string.archive_title), Icons.Outlined.Archive) { onOpen(Collection.Archive) } }
            item { ShortcutTile(stringResource(R.string.trash_title), Icons.Outlined.Delete) { onOpen(Collection.Trash) } }
            if (nas) item { ShortcutTile(stringResource(R.string.duplicates_title), Icons.Outlined.ContentCopy) { onOpen(Collection.Duplicates) } }
            if (nas) item { ShortcutTile(stringResource(R.string.import_tile), Icons.Outlined.AddPhotoAlternate) { onOpen(Collection.Import) } }
            if (locked) item { ShortcutTile(stringResource(R.string.locked_title), Icons.Outlined.Lock) { onOpen(Collection.Locked) } }
            if (locked) item { ShortcutTile(stringResource(R.string.cleanup_title), Icons.Outlined.AutoAwesome) { onOpen(Collection.Cleanup) } }
            if (onPartner != null) item { ShortcutTile(stringResource(R.string.partner_title), Icons.Outlined.Groups) { onPartner() } }

            val people = albums.filter { it.people }
            if (people.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle(stringResource(R.string.shared_title)) }
                items(people, key = { "s" + it.id }) { album ->
                    val cover = album.cover?.let { NasMedia(id = it).toPhoto() }
                    Box(Modifier.animateItem()) {
                        AlbumCard(album.name, sharedSub(album), cover, thumbUrl, Icons.Outlined.Groups, true) { onOpen(Collection.OfAlbum(album)) }
                    }
                }
            }
            if (nas) {
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle(stringResource(R.string.tab_albums)) }
                item { NewAlbumCard { naming = true } }
            }
            items(albums.filter { !it.people }, key = { "a" + it.id }) { album ->
                val cover = album.cover?.let { NasMedia(id = it).toPhoto() }
                val sub = pluralStringResource(R.plurals.album_count, album.count.toInt(), album.count.toInt()) +
                    if (!album.mine && album.owner.isNotBlank()) " · " + album.owner else ""
                Box(Modifier.animateItem()) {
                    AlbumCard(album.name, sub, cover, thumbUrl, if (album.shared) Icons.Outlined.Groups else Icons.Outlined.PhotoAlbum, album.shared) {
                        onOpen(Collection.OfAlbum(album))
                    }
                }
            }

            if (folders.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle(stringResource(R.string.on_this_phone)) }
                items(folders.size, key = { "f$it" }) { i ->
                    val (name, list) = folders[i]
                    AlbumCard(
                        name,
                        pluralStringResource(R.plurals.album_count, list.size, list.size),
                        list.firstOrNull(),
                        thumbUrl,
                        Icons.Outlined.Folder,
                        false,
                    ) { onOpen(Collection.Folder(name)) }
                }
            }
            // Favoriten/Videos werden über die Kacheln oben geöffnet; Größen nur zur Info nicht nötig.
            if (nas && favorites.isEmpty() && videos.isEmpty() && albums.isEmpty() && folders.isEmpty() && !offline) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    EmptyState(Icons.Outlined.PhotoAlbum, stringResource(R.string.empty_albums_title), stringResource(R.string.empty_albums_text))
                }
            }
        }
    }
    if (naming) NameDialog(stringResource(R.string.new_album), "", onDismiss = { naming = false }, onConfirm = onNewAlbum)
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp, bottom = 0.dp))
}

/** Breite, flache Kachel mit Symbol (Favoriten, Videos, Archiv, Papierkorb). */
@Composable
private fun ShortcutTile(label: String, icon: ImageVector, onClick: () -> Unit) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        interactionSource = press,
        modifier = Modifier.fillMaxWidth().enterAnim().pressScale(press),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun NewAlbumCard(onClick: () -> Unit) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Column(Modifier.enterAnim().pressScale(press).clickable(interactionSource = press, indication = null, onClick = onClick)) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.fillMaxWidth().aspectRatio(1f),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Add, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
        Text(stringResource(R.string.new_album), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun AlbumCard(name: String, sub: String, cover: Photo?, thumbUrl: (Long, Int) -> String, icon: ImageVector, shared: Boolean, onClick: () -> Unit) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Column(Modifier.enterAnim().pressScale(press).clickable(interactionSource = press, indication = null, onClick = onClick)) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().aspectRatio(1f),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (cover != null) {
                    Thumb(cover, 512, thumbUrl, Modifier.fillMaxSize())
                } else {
                    Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (shared && cover != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    ) { Icon(Icons.Outlined.Groups, stringResource(R.string.album_shared_short), Modifier.padding(4.dp).size(16.dp)) }
                }
            }
        }
        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Raster einer Sammlung (Favoriten, Videos, Archiv, Ordner, Album) mit Auswahl.
 * `photos == null` → lädt noch. [menu] = zusätzliche Knöpfe oben (z. B. Album umbenennen).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoListScreen(
    title: String,
    photos: List<Photo>?,
    thumbUrl: (Long, Int) -> String,
    actions: PhotoActions,
    onOpen: (List<Photo>, Int) -> Unit,
    onBack: () -> Unit,
    emptyIcon: ImageVector,
    emptyTitle: String,
    emptyText: String,
    archiveMode: Boolean = false,
    onRemove: ((List<Photo>, () -> Unit) -> Unit)? = null,
    onImport: ((List<Photo>, () -> Unit) -> Unit)? = null,
    /** Über der Liste (z. B. Reiter), bleibt auch bei leerer Liste sichtbar. */
    tabs: (@Composable () -> Unit)? = null,
    dates: Boolean = true,
    menu: @Composable RowScope.() -> Unit = {},
) {
    val list = photos.orEmpty()
    val selection = rememberSelection(list)
    val selected = remember(list, selection.value) { list.filter { it.key in selection.value } }
    val clear = { selection.value = emptySet() }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        contentWindowInsets = pageInsets(),
        topBar = {
            androidx.compose.animation.AnimatedContent(selected.isNotEmpty(), label = "auswahl") { selecting ->
            if (selecting) {
                SelectionTopBar(
                    selected, actions, clear, archiveMode, onRemove?.let { remove -> { remove(selected, clear) } },
                    onImport?.let { f -> { f(selected, clear) } },
                )
            } else {
                LargeTopAppBar(
                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                    actions = menu,
                    scrollBehavior = scroll,
                )
            }
            }
        },
    ) { padding ->
        androidx.compose.foundation.layout.Column(Modifier.padding(padding).fillMaxSize()) {
            tabs?.invoke()
            when {
                photos == null -> Loading()
                photos.isEmpty() -> EmptyState(emptyIcon, emptyTitle, emptyText)
                else -> PhotoGrid(
                    photos, thumbUrl, { onOpen(photos, it) }, Modifier.fillMaxSize(),
                    selected = selection.value,
                    onSelect = { selection.value = it },
                    dates = dates,
                )
            }
        }
    }
}

/** Album mit ⋮: umbenennen, mit Familie teilen, löschen; Auswahl → „Aus Album entfernen“. */
@Composable
fun AlbumScreen(
    album: Album,
    load: suspend () -> List<Photo>,
    reloadKey: Any,
    thumbUrl: (Long, Int) -> String,
    actions: PhotoActions,
    onOpen: (List<Photo>, Int) -> Unit,
    onBack: () -> Unit,
    onRename: (String) -> Unit,
    onShared: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onRemove: (List<Photo>, () -> Unit) -> Unit,
    /** Mit Personen geteilt: Familienmitglieder holen/entfernen (null bei anderen Alben). */
    people: SharedAlbumActions? = null,
) {
    if (album.people && people != null) return SharedAlbumScreen(album, load, reloadKey, thumbUrl, actions, onOpen, onBack, onRename, onDelete, onRemove, people)
    var photos by remember { mutableStateOf<List<Photo>?>(null) }
    LaunchedEffect(reloadKey) { photos = load() }
    var menu by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    PhotoListScreen(
        album.name, photos, thumbUrl, actions, onOpen, onBack,
        Icons.Outlined.PhotoAlbum, stringResource(R.string.empty_album_title), stringResource(R.string.empty_album_text),
        onRemove = if (album.mine) { list, done -> onRemove(list) { done(); photos = photos?.minus(list.toSet()) } } else null,
    ) {
        if (album.mine) {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(menu, { menu = false }, shape = MaterialTheme.shapes.large) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.rename)) },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = { menu = false; renaming = true },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.album_shared)) },
                        leadingIcon = { Icon(Icons.Outlined.Groups, null) },
                        trailingIcon = { Switch(album.shared, null) },
                        onClick = { menu = false; onShared(!album.shared) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delete_album)) },
                        leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                        onClick = { menu = false; deleting = true },
                    )
                }
            }
        }
    }
    if (renaming) NameDialog(stringResource(R.string.rename), album.name, onDismiss = { renaming = false }, onConfirm = onRename)
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            icon = { Icon(Icons.Outlined.Delete, null) },
            title = { Text(stringResource(R.string.delete_album_title, album.name)) },
            text = { Text(stringResource(R.string.delete_album_text)) },
            confirmButton = {
                Button(
                    onClick = { deleting = false; onDelete() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun CollectionsPreview() {
    BccTheme {
        CollectionsScreen(listOf(Album(id = 1, name = "Urlaub", count = 42)), emptyList(), emptyList(), emptyList(), offline = false, thumbUrl = { _, _ -> "" }, onOpen = {}, onNewAlbum = {})
    }
}

/** Was ein mit Personen geteiltes Album zusätzlich kann. */
class SharedAlbumActions(
    /** Familienmitglieder (Namen), die noch nicht drin sind; `null` = ließ sich nicht laden. */
    val candidates: suspend () -> List<String>?,
    val addPeople: (List<String>) -> Unit,
    val removePerson: (String) -> Unit,
    /** Darf ich diese Einträge herausnehmen? */
    val canRemove: (List<Photo>) -> Boolean,
)

/**
 * Geteiltes Album (nur Familie, wie Google Fotos): oben die Personen, ⋮ mit Personen hinzufügen / entfernen, Umbenennen
 * und Löschen (Besitzer) bzw. Verlassen; Auswahl → „Aus Album entfernen“ (eigene Fotos, als Besitzer alle).
 */
@Composable
private fun SharedAlbumScreen(
    album: Album,
    load: suspend () -> List<Photo>,
    reloadKey: Any,
    thumbUrl: (Long, Int) -> String,
    actions: PhotoActions,
    onOpen: (List<Photo>, Int) -> Unit,
    onBack: () -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onRemove: (List<Photo>, () -> Unit) -> Unit,
    people: SharedAlbumActions,
) {
    var photos by remember { mutableStateOf<List<Photo>?>(null) }
    LaunchedEffect(reloadKey, album) { photos = load() }
    var menu by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }
    PhotoListScreen(
        album.name, photos, thumbUrl, actions, onOpen, onBack,
        Icons.Outlined.Groups, stringResource(R.string.empty_album_title), stringResource(R.string.empty_album_text),
        onRemove = { list, done ->
            if (people.canRemove(list)) onRemove(list) { done(); photos = photos?.minus(list.toSet()) }
        },
        tabs = {
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                (listOf(album.owner) + album.members).take(6).forEach { n -> Box(Modifier.padding(end = 4.dp)) { Avatar(n, 28) } }
                Text(
                    sharedSub(album), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp),
                )
            }
        },
    ) {
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.more)) }
            DropdownMenu(menu, { menu = false }, shape = MaterialTheme.shapes.large) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.add_people)) },
                    leadingIcon = { Icon(Icons.Outlined.PersonAdd, null) },
                    onClick = { menu = false; adding = true },
                )
                if (album.mine) {
                    if (album.members.isNotEmpty()) DropdownMenuItem(
                        text = { Text(stringResource(R.string.remove_person)) },
                        leadingIcon = { Icon(Icons.Outlined.PersonRemove, null) },
                        onClick = { menu = false; removing = true },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.rename)) },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = { menu = false; renaming = true },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(if (album.mine) R.string.delete_album else R.string.leave_album)) },
                    leadingIcon = { Icon(if (album.mine) Icons.Outlined.Delete else Icons.AutoMirrored.Outlined.ExitToApp, null) },
                    onClick = { menu = false; deleting = true },
                )
            }
        }
    }
    if (renaming) NameDialog(stringResource(R.string.rename), album.name, onDismiss = { renaming = false }) { renaming = false; onRename(it) }
    if (adding) PersonPickerDialog(stringResource(R.string.add_people), stringResource(R.string.add), people.candidates,
        onDismiss = { adding = false }) { adding = false; people.addPeople(it) }
    if (removing) PersonPickerDialog(stringResource(R.string.remove_person), stringResource(R.string.remove), { album.members },
        danger = true, single = true, onDismiss = { removing = false }) { removing = false; it.firstOrNull()?.let(people.removePerson) }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            icon = { Icon(if (album.mine) Icons.Outlined.Delete else Icons.AutoMirrored.Outlined.ExitToApp, null) },
            title = { Text(stringResource(if (album.mine) R.string.delete_album_title else R.string.leave_album_title, album.name)) },
            text = { Text(stringResource(if (album.mine) R.string.delete_shared_text else R.string.leave_album_text)) },
            confirmButton = {
                Button(
                    onClick = { deleting = false; onDelete() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text(stringResource(if (album.mine) R.string.delete else R.string.leave_album)) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
