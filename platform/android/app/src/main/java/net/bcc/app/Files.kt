@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class SortKey(val label: String) { NAME("Name"), MTIME("Zuletzt geändert"), SIZE("Größe") }

private val FILTERS = listOf(
    "Ordner" to setOf(Kind.FOLDER), "Bilder" to setOf(Kind.IMAGE), "Videos" to setOf(Kind.VIDEO),
    "Dokumente" to setOf(Kind.PDF, Kind.OFFICE, Kind.TABLE, Kind.TEXT), "Audio" to setOf(Kind.AUDIO), "Archive" to setOf(Kind.ARCHIVE),
)

/** View settings that survive app restarts. */
class UiPrefs(c: Context) {
    private val p = c.getSharedPreferences("ui", Context.MODE_PRIVATE)
    var grid: Boolean get() = p.getBoolean("grid", false); set(v) = p.edit().putBoolean("grid", v).apply()
    var sort: SortKey get() = SortKey.valueOf(p.getString("sort", "NAME")!!); set(v) = p.edit().putString("sort", v.name).apply()
    var desc: Boolean get() = p.getBoolean("desc", false); set(v) = p.edit().putBoolean("desc", v).apply()
}

/** One open action for a file (used by the file list, search and backups). */
suspend fun openItem(c: Context, api: NasApi, item: Item, path: String, url: String = api.fileUrl(path), onImage: (() -> Unit)?) {
    val k = kindOf(item)
    if (opensInApp(k) && onImage != null) { onImage(); return }                 // picture, video, audio, table: inside the app
    toast(c, "Öffne „${item.name}“ …")
    try { openWithApp(c, api.toCache(url, item.name), item.mime) } catch (e: Exception) { toastError(c, e, "Öffnen fehlgeschlagen: ") }
}

/**
 * Drive-like file view for "Meine Dateien" (root "") and "Familie" (root "Familie").
 * Reloads every 3 s while visible, so changes from other devices appear by themselves.
 */
@Composable
fun FilesScreen(api: NasApi, me: String, path: String, root: String, onNavigate: (String) -> Unit, onPreview: (Item, String) -> Unit) {
    val c = LocalContext.current
    val ui = remember { UiPrefs(c) }
    val scope = rememberCoroutineScope()
    var items by remember(path) { mutableStateOf<List<Item>?>(null) }
    var error by remember(path) { mutableStateOf<String?>(null) }
    var selected by remember(path) { mutableStateOf(setOf<String>()) }
    var grid by remember { mutableStateOf(ui.grid) }
    var sort by remember { mutableStateOf(ui.sort) }
    var desc by remember { mutableStateOf(ui.desc) }
    var filter by remember(path) { mutableStateOf<String?>(null) }
    var rename by remember { mutableStateOf<Item?>(null) }
    var moving by remember { mutableStateOf<List<String>?>(null) }
    var deleting by remember { mutableStateOf<List<String>?>(null) }
    var sortMenu by remember { mutableStateOf(false) }
    val version by Uploads.version.collectAsState()
    val lifecycle = LocalLifecycleOwner.current
    val family = path == "Familie" || path.startsWith("Familie/")

    suspend fun load() {
        try {
            val l = api.list(path).filter { !(path.isEmpty() && it.dir && it.name == "Familie") }
            if (l != items) items = l
            error = null
            val names = l.map { it.name }.toSet()
            if (selected.any { it !in names }) selected = selected.filter { it in names }.toSet()
        } catch (e: Exception) {
            // key still loading (app just started, VPN connecting): keep "loading" instead of a scary error
            val keyPending = e is ApiException && e.code == 423 && BccKeys.state.value.let { it == BccKeys.State.OFF || it == BccKeys.State.LOADING }
            if (items == null && !keyPending) error = errorText(e)
        }
    }
    val keyState by BccKeys.state.collectAsState()
    LaunchedEffect(path, version, keyState) { load() }
    LaunchedEffect(path) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { while (true) { load(); delay(3000) } }
    }

    fun act(ok: String, block: suspend () -> Unit) = action(c) { block(); toast(c, ok); selected = emptySet(); load() }

    val shown = remember(items, filter, sort, desc) {
        val kinds = FILTERS.firstOrNull { it.first == filter }?.second
        val xs = (items ?: emptyList()).filter { kinds == null || kindOf(it) in kinds }
        val cmp = compareBy<Item> { !it.dir }.then(
            when (sort) {
                SortKey.NAME -> Comparator { a, b -> val r = a.name.compareTo(b.name, ignoreCase = true); if (desc) -r else r }
                SortKey.MTIME -> Comparator { a, b -> val r = a.mtime.compareTo(b.mtime); if (desc) -r else r }
                SortKey.SIZE -> Comparator { a, b -> val r = a.size.compareTo(b.size); if (desc) -r else r }
            })
        xs.sortedWith(cmp)
    }
    val selecting = selected.isNotEmpty()

    fun onTap(it: Item) {
        val p = joinPath(path, it.name)
        when {
            selecting -> selected = if (it.name in selected) selected - it.name else selected + it.name
            it.dir -> onNavigate(p)
            else -> scope.launch { openItem(c, api, it, p) { onPreview(it, p) } }
        }
    }
    fun onLong(it: Item) { selected = if (it.name in selected) selected - it.name else selected + it.name }

    val menuFor: @Composable (Item) -> Unit = { it -> ItemMenu(api, it, joinPath(path, it.name), onOpen = { onTap(it) },
        onRename = { rename = it }, onMove = { moving = listOf(it.name) }, onDelete = { deleting = listOf(it.name) }) }

    Column(Modifier.fillMaxSize()) {
        AnimatedContent(targetState = selecting, label = "selbar",
            transitionSpec = { (fadeIn(tween(180)) + slideInVertically(spring(dampingRatio = 0.8f, stiffness = 500f)) { -it / 2 }) togetherWith fadeOut(tween(120)) }) { selectingNow ->
            Column {
                if (selectingNow) {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(28.dp), modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Filled.Close, "Auswahl aufheben") }
                            AnimatedContent(selected.size, label = "count", transitionSpec = {
                                (slideInVertically { if (targetState > initialState) it else -it } + fadeIn()) togetherWith fadeOut()
                            }, modifier = Modifier.weight(1f)) { n -> Text("$n ausgewählt", fontWeight = FontWeight.SemiBold) }
                            val files = shown.filter { !it.dir && it.name in selected }
                            if (files.isNotEmpty()) IconButton(onClick = {
                                scope.launch { var ok = 0; files.forEach { f -> try { api.download(api.fileUrl(joinPath(path, f.name)), f.name, f.mime); ok++ } catch (_: Exception) {} }; toast(c, if (ok < files.size) "${files.size - ok} von ${files.size} Dateien konnten nicht geladen werden." else "${files.size} Datei(en) in „Downloads“ gespeichert") }
                            }) { Icon(Icons.Filled.Download, "Herunterladen") }
                            IconButton(onClick = { moving = selected.toList() }) { Icon(Icons.AutoMirrored.Filled.DriveFileMove, "Verschieben") }
                            IconButton(onClick = { deleting = selected.toList() }) { Icon(Icons.Filled.Delete, "Löschen", tint = MaterialTheme.colorScheme.error) }
                        }
                    }
                } else {
                    Breadcrumbs(path, root, onNavigate)
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FILTERS.forEach { (label, _) ->
                                FilterChip(selected = filter == label, onClick = { filter = if (filter == label) null else label }, label = { Text(label) },
                                    shape = RoundedCornerShape(12.dp),
                                    leadingIcon = if (filter == label) ({ Icon(Icons.Filled.Check, null, Modifier.size(16.dp)) }) else null)
                            }
                        }
                        Box {
                            IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sortieren") }
                            DropdownMenu(sortMenu, { sortMenu = false }, shape = RoundedCornerShape(16.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                SortKey.entries.forEach { k ->
                                    DropdownMenuItem(text = { Text(k.label) }, onClick = {
                                        if (sort == k) desc = !desc else { sort = k; desc = k != SortKey.NAME }
                                        ui.sort = sort; ui.desc = desc; sortMenu = false
                                    }, trailingIcon = { if (sort == k) Icon(if (desc) Icons.Filled.ArrowDownward else Icons.Filled.ArrowUpward, null) })
                                }
                            }
                        }
                        IconButton(onClick = { grid = !grid; ui.grid = grid }) {
                            AnimatedContent(grid, label = "view", transitionSpec = { (scaleIn(spring(dampingRatio = 0.5f, stiffness = 600f)) + fadeIn()) togetherWith (scaleOut() + fadeOut()) }) { g ->
                                Icon(if (g) Icons.AutoMirrored.Filled.ViewList else Icons.Filled.GridView, if (g) "Liste" else "Kacheln")
                            }
                        }
                    }
                }
            }
        }

        val list = items
        val state = when {
            error != null -> "error"
            list == null -> "loading"
            shown.isEmpty() -> "empty"
            grid -> "grid"
            else -> "list"
        }
        // loading -> list and list <-> grid cross-fade softly instead of jumping
        AnimatedContent(state, label = "files", transitionSpec = {
            (fadeIn(tween(220, delayMillis = 60)) + scaleIn(tween(220, delayMillis = 60), initialScale = 0.97f)) togetherWith fadeOut(tween(90))
        }) { st ->
            when (st) {
                "error" -> ErrorState(error)
                "loading" -> Loading()
                "empty" -> EmptyState(Icons.Filled.FolderOpen, if (filter != null) "Nichts von diesem Typ" else "Dieser Ordner ist leer",
                    if (filter != null) null else "Mit + Dateien hochladen oder einen Ordner anlegen.")
                "list" -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp + LocalBottomSpace.current),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    itemsIndexed(shown, key = { _, it -> it.name }) { i, it ->
                        val sel = it.name in selected
                        Segment(i, shown.size, Modifier.animateItem(), selected = sel, onClick = { onTap(it) }, onLongClick = { onLong(it) },
                            padding = PaddingValues(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
                            // thumbnail flips to a check mark with a little bounce when selected
                            AnimatedContent(sel, label = "check", transitionSpec = {
                                (scaleIn(spring(dampingRatio = 0.45f, stiffness = 600f), initialScale = 0.4f) + fadeIn(tween(120))) togetherWith (scaleOut(targetScale = 0.4f) + fadeOut(tween(90)))
                            }) { s ->
                                if (s) Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.onPrimary)
                                } else FileThumb(api, it, joinPath(path, it.name))
                            }
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                val sub = buildString {
                                    append(relTime(it.mtime))
                                    if (!it.dir) append(" · ${bytes(it.size)}")
                                    if (family && it.by != null) append(" · von ${if (it.by == me) "mir" else it.by}")
                                }
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                            menuFor(it)
                        }
                    }
                }
                else -> LazyVerticalGrid(GridCells.Adaptive(160.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 96.dp + LocalBottomSpace.current),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val folders = shown.filter { it.dir }
                    val files = shown.filter { !it.dir }
                    if (folders.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { GroupTitle("Ordner") }
                    items(folders, key = { "d" + it.name }) { it ->
                        Tile(it.name in selected, Modifier.animateItem(), onClick = { onTap(it) }, onLongClick = { onLong(it) }) {
                            Row(Modifier.height(56.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                KindIcon(it, 22)
                                Spacer(Modifier.width(12.dp))
                                Text(it.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                menuFor(it)
                            }
                        }
                    }
                    if (files.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { GroupTitle("Dateien") }
                    items(files, key = { "f" + it.name }) { it ->
                        val item = it
                        val sel = it.name in selected
                        val p = joinPath(path, it.name)
                        Tile(sel, Modifier.animateItem(), onClick = { onTap(it) }, onLongClick = { onLong(it) }) {
                            Column(Modifier.padding(start = 12.dp, bottom = 10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    KindIcon(it, 18)
                                    Spacer(Modifier.width(8.dp))
                                    Text(it.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                    menuFor(it)
                                }
                                Box(Modifier.fillMaxWidth().padding(end = 10.dp).aspectRatio(1.2f).clip(RoundedCornerShape(16.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                                    if (kindOf(it) == Kind.IMAGE || kindOf(it) == Kind.VIDEO) SubcomposeAsyncImage(model = api.thumbUrl(p, 512), contentDescription = null,
                                        contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(), error = { KindIcon(item, 48) })
                                    else KindIcon(it, 56)
                                    androidx.compose.animation.AnimatedVisibility(sel, Modifier.align(Alignment.TopStart),
                                        enter = scaleIn(spring(dampingRatio = 0.45f, stiffness = 600f)) + fadeIn(), exit = scaleOut() + fadeOut()) {
                                        Box(Modifier.padding(8.dp).size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                                            contentAlignment = Alignment.Center) { Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimary) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    rename?.let { r ->
        TextDialog("Umbenennen", r.name, "Speichern", { rename = null }) { name ->
            api.rename(joinPath(path, r.name), name); toast(c, "Umbenannt."); load()
        }
    }
    moving?.let { names ->
        MoveDialog(api, names.size, names.map { joinPath(path, it) }, { moving = null }) { dest ->
            try { api.move(names.map { joinPath(path, it) }, dest); toast(c, "Verschoben."); selected = emptySet(); load() }
            catch (e: Exception) { toastError(c, e); throw e }
        }
    }
    deleting?.let { names ->
        ConfirmDialog("In den Papierkorb?", "${if (names.size == 1) "„${names[0]}“ wird" else "${names.size} Elemente werden"} in den Papierkorb verschoben und nach 30 Tagen endgültig gelöscht.",
            "Löschen", { deleting = null }) { act("In den Papierkorb verschoben.") { api.delete(names.map { joinPath(path, it) }) } }
    }
}

/** Grid tile: presses in softly; when selected it shrinks a little and its corners grow rounder (like Google Photos). */
@Composable
private fun Tile(selected: Boolean, modifier: Modifier, onClick: () -> Unit, onLongClick: () -> Unit, content: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val scale by animateFloatAsState(if (selected) 0.92f else 1f, spring(dampingRatio = 0.6f, stiffness = 500f), label = "tile")
    val corner by animateDpAsState(if (selected) 28.dp else 20.dp, spring(dampingRatio = 0.7f, stiffness = 500f), label = "corner")
    val bg by animateColorAsState(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer, label = "tilebg")
    Box(modifier.graphicsLayer { scaleX = scale; scaleY = scale }.pressScale(source, 0.97f).clip(RoundedCornerShape(corner.coerceAtLeast(0.dp))).background(bg)
        .combinedClickable(interactionSource = source, indication = LocalIndication.current, onClick = onClick, onLongClick = onLongClick)) { content() }
}

@Composable
private fun Breadcrumbs(path: String, root: String, onNavigate: (String) -> Unit) {
    val all = if (path.isEmpty()) emptyList() else path.split("/")
    val base = if (root.isEmpty()) 0 else 1
    val parts = all.drop(base)
    LazyRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        item {
            TextButton(onClick = { onNavigate(root) }) {
                Text(if (root.isEmpty()) "Meine Dateien" else "Familie", style = MaterialTheme.typography.titleLarge,
                    color = if (parts.isEmpty()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(parts.size) { i ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { onNavigate(all.take(base + i + 1).joinToString("/")) }) {
                    Text(parts[i], style = MaterialTheme.typography.titleLarge, maxLines = 1,
                        color = if (i == parts.size - 1) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ItemMenu(api: NasApi, item: Item, path: String, onOpen: () -> Unit, onRename: () -> Unit, onMove: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "Aktionen") }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(16.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
            DropdownMenuItem(text = { Text(if (item.dir) "Öffnen" else "Öffnen / Vorschau") }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) },
                onClick = { open = false; onOpen() })
            if (!item.dir) {
                DropdownMenuItem(text = { Text("Herunterladen") }, leadingIcon = { Icon(Icons.Filled.Download, null) }, onClick = {
                    open = false
                    action(c, "Download fehlgeschlagen: ") { api.download(api.fileUrl(path), item.name, item.mime); toast(c, "„${item.name}“ in „Downloads“ gespeichert") }
                })
                DropdownMenuItem(text = { Text("Teilen") }, leadingIcon = { Icon(Icons.Filled.Share, null) }, onClick = {
                    open = false
                    scope.launch { try { shareFile(c, api.toCache(api.fileUrl(path), item.name), item.mime) } catch (e: Exception) { toastError(c, e) } }
                })
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            DropdownMenuItem(text = { Text("Umbenennen") }, leadingIcon = { Icon(Icons.Filled.DriveFileRenameOutline, null) }, onClick = { open = false; onRename() })
            DropdownMenuItem(text = { Text("Verschieben") }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.DriveFileMove, null) }, onClick = { open = false; onMove() })
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            DropdownMenuItem(text = { Text("In den Papierkorb", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error) }, onClick = { open = false; onDelete() })
        }
    }
}
