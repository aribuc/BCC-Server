package de.bcc.fotos.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.bcc.fotos.MainViewModel
import de.bcc.fotos.R
import de.bcc.fotos.data.Cleanup
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.toPhoto
import de.bcc.fotos.errorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Aufräumen: Screenshots, unscharfe Fotos und Serienbilder vorschlagen. Es wird nichts automatisch gelöscht:
 * Auswahl -> „Behalten“ (nicht mehr vorschlagen), „Archivieren“ oder „In den Papierkorb“ (der übliche Weg, 30 Tage wiederherstellbar).
 * Gesperrte Fotos kommen hier nie vor (sie sind nicht in der Bibliothek).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CleanupScreen(
    vm: MainViewModel,
    actions: PhotoActions,
    onOpen: (List<Photo>, Int) -> Unit,
    onBack: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var kept by remember { mutableStateOf<Set<Long>?>(null) }
    var keptError by remember { mutableStateOf<String?>(null) }
    var tries by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }

    // Ein Lesefehler sieht NIE aus wie „nichts gemerkt“: Fehlermeldung mit „Erneut versuchen“, nichts wird gespeichert.
    LaunchedEffect(tries) {
        keptError = null
        try {
            kept = vm.cleanupKept()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            keptError = errorMessage(context, e)
        }
    }
    LaunchedEffect(vm.photos, kept != null) { if (kept != null) vm.startCleanupScoring() }

    val candidates = remember(vm.photos) { vm.cleanupCandidates() }
    val s = remember(candidates, vm.cleanupScores, kept) { kept?.let { Cleanup.suggestions(candidates, vm.cleanupScores, it) } }
    val screens = remember(s) { s?.screens.orEmpty().map { it.toPhoto() } }
    val blurry = remember(s) { s?.blurry.orEmpty().map { it.toPhoto() } }
    val bursts = remember(s) { s?.bursts.orEmpty().map { g -> g.map { it.toPhoto() } } }
    val current: List<Photo> = when (tab) { 0 -> screens; 1 -> blurry; else -> bursts.flatten() }
    val selection = rememberSelection(current)
    val selected = remember(current, selection.value) { current.filter { it.key in selection.value } }
    val clear = { selection.value = emptySet() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (selected.isNotEmpty()) stringResource(R.string.cleanup_selected, selected.size) else stringResource(R.string.cleanup_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
        bottomBar = {
            if (selected.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                // Erst nach erfolgreichem Speichern: Liste und Anzeige aktualisieren (bei Fehler bleibt alles wie es war)
                                val next = vm.cleanupKeep(selected)
                                if (next != null) { kept = next; clear(); vm.notice(context.getString(R.string.cleanup_kept_done)) }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.cleanup_keep)) }
                    OutlinedButton(onClick = { actions.archive(selected, true); clear() }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.archive))
                    }
                    Button(
                        onClick = { actions.delete(selected, clear) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.cleanup_trash)) }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            val shown = s
            when {
                keptError != null -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.cleanup_kept_failed, keptError.orEmpty()), color = MaterialTheme.colorScheme.error)
                    Button(onClick = { tries++ }) { Text(stringResource(R.string.retry)) }
                }
                shown == null -> Loading()
                else -> {
                    PrimaryTabRow(selectedTabIndex = tab) {
                        Tab(tab == 0, { tab = 0; clear() }, text = { Text(stringResource(R.string.cleanup_tab_screens, screens.size)) })
                        Tab(tab == 1, { tab = 1; clear() }, text = { Text(stringResource(R.string.cleanup_tab_blurry, blurry.size)) })
                        Tab(tab == 2, { tab = 2; clear() }, text = { Text(stringResource(R.string.cleanup_tab_bursts, bursts.size)) })
                    }
                    Text(
                        stringResource(R.string.cleanup_hint) +
                            if (vm.cleanupOpen > 0) " " + stringResource(R.string.cleanup_checking, vm.cleanupOpen) else "",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    val none = screens.isEmpty() && blurry.isEmpty() && bursts.isEmpty() && vm.cleanupOpen == 0
                    if (none) {
                        EmptyState(Icons.Outlined.AutoAwesome, stringResource(R.string.cleanup_empty_title), stringResource(R.string.cleanup_empty_text))
                    } else {
                        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (tab < 2) {
                                val list = if (tab == 0) screens else blurry
                                items(list.chunked(COLUMNS), key = { row -> row.first().key }) { row ->
                                    PhotoRow(row, selection.value, vm::thumbUrl, onToggle = { toggle(selection, it) }) { p ->
                                        onOpen(list, list.indexOf(p))
                                    }
                                }
                            } else {
                                bursts.take(MAX_BURSTS).forEach { g ->
                                    item(key = "h" + g.first().key) {
                                        Text(
                                            stringResource(R.string.cleanup_burst_n, g.size),
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                        )
                                    }
                                    items(g.chunked(COLUMNS), key = { row -> "r" + row.first().key }) { row ->
                                        PhotoRow(row, selection.value, vm::thumbUrl, onToggle = { toggle(selection, it) }) { p -> onOpen(g, g.indexOf(p)) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val COLUMNS = 4
private const val MAX_BURSTS = 40

private fun toggle(sel: androidx.compose.runtime.MutableState<Set<String>>, p: Photo) {
    sel.value = if (p.key in sel.value) sel.value - p.key else sel.value + p.key
}

/** Eine Reihe Vorschaubilder; Tippen wählt aus, langes Drücken öffnet das Foto groß. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoRow(
    row: List<Photo>,
    selected: Set<String>,
    thumbUrl: (Long, Int) -> String,
    onToggle: (Photo) -> Unit,
    onView: (Photo) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        row.forEach { p ->
            val on = p.key in selected
            Box(
                Modifier.weight(1f).aspectRatio(1f).clip(MaterialTheme.shapes.extraSmall)
                    .combinedClickable(onClick = { onToggle(p) }, onLongClick = { onView(p) })
                    .then(if (on) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall) else Modifier),
            ) {
                Thumb(p, 256, thumbUrl, Modifier.fillMaxSize())
                if (on) {
                    Icon(
                        Icons.Filled.CheckCircle, null, tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp).clip(CircleShape).background(Color.White),
                    )
                }
            }
        }
        repeat(COLUMNS - row.size) { Box(Modifier.weight(1f)) }
    }
}
