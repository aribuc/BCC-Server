package de.bcc.fotos.ui

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import de.bcc.fotos.MainViewModel
import de.bcc.fotos.R
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.oldEnough

/**
 * „Speicher freigeben“: Handy-Fotos, die vollständig und verschlüsselt auf dem NAS liegen (siehe `freeable`).
 * Gelöscht wird erst nach „Löschen“ (ab Android 11 in den Papierkorb des Handys, auf Android 10 sofort endgültig).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FreeSpaceScreen(vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val state = vm.freeState
    var older by remember { mutableStateOf(vm.prefs.freeOlder) }
    /** Abgewählte Fotos (ids); alles andere ist ausgewählt. */
    var off by remember { mutableStateOf(emptySet<Long>()) }
    var confirm by remember { mutableStateOf(false) }
    val now = remember(state) { System.currentTimeMillis() }

    LaunchedEffect(Unit) { vm.loadFreeable() }

    val shown = (state as? MainViewModel.FreeState.Ready)?.items.orEmpty().filter { oldEnough(it, if (older) 30 else null, now) }
    val chosen = shown.filter { it.id !in off }
    val bytes = chosen.sumOf { it.size }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.free_up_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                actions = {
                    if (shown.isNotEmpty()) {
                        TextButton(onClick = { off = if (chosen.isEmpty()) emptySet() else shown.mapTo(HashSet()) { it.id } }) {
                            Text(stringResource(if (chosen.isEmpty()) R.string.free_up_select_all else R.string.free_up_select_none))
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (shown.isNotEmpty()) {
                Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).navigationBarsPadding().padding(16.dp)) {
                    Button(onClick = { confirm = true }, enabled = chosen.isNotEmpty() && !vm.freeing, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Text(stringResource(R.string.free_up_delete, chosen.size, Formatter.formatShortFileSize(context, bytes)))
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (state) {
                null, MainViewModel.FreeState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                is MainViewModel.FreeState.Failed -> Text(state.message, Modifier.align(Alignment.Center).padding(24.dp), color = MaterialTheme.colorScheme.error)
                is MainViewModel.FreeState.Ready -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    contentPadding = PaddingValues(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text(stringResource(R.string.free_up_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(
                                Modifier.fillMaxWidth().clickable { older = !older; vm.prefs.freeOlder = older }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.free_up_older), style = MaterialTheme.typography.titleMedium)
                                    Text(stringResource(R.string.free_up_older_sub), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(older, { older = it; vm.prefs.freeOlder = it })
                            }
                            if (shown.isNotEmpty()) {
                                Text(
                                    pluralStringResource(R.plurals.free_up_summary, shown.size, chosen.size, shown.size, Formatter.formatShortFileSize(context, bytes)),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                    }
                    if (shown.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        EmptyState(Icons.Outlined.CleaningServices, stringResource(R.string.free_up_empty_title), stringResource(R.string.free_up_empty_text), Modifier.height(320.dp))
                    }
                    items(shown, key = { it.id }) { m -> Box(Modifier.animateItem()) { FreeTile(m, selected = m.id !in off, onToggle = { off = if (m.id in off) off - m.id else off + m.id }) } }
                }
            }
        }
    }
    if (confirm) {
        val size = Formatter.formatShortFileSize(context, bytes)
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.free_up_confirm_title)) },
            text = {
                Column {
                    Text(pluralStringResource(R.plurals.free_up_confirm_text, chosen.size, chosen.size, size))
                    Spacer(Modifier.height(10.dp))
                    if (vm.phone.keeps) Text(stringResource(R.string.free_up_confirm_trash))
                    else Text(stringResource(R.string.free_up_confirm_permanent), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(onClick = { confirm = false; vm.freeUp(chosen, onBack) }, enabled = chosen.isNotEmpty() && !vm.freeing) {
                    Text(stringResource(R.string.free_up_delete, chosen.size, size))
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun FreeTile(m: LocalMedia, selected: Boolean, onToggle: () -> Unit) {
    Box(Modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(onClick = onToggle)) {
        AsyncImage(m.uri, m.name, Modifier.fillMaxSize().alpha(if (selected) 1f else .45f), contentScale = ContentScale.Crop)
        if (m.video) Icon(Icons.Outlined.PlayCircle, null, Modifier.align(Alignment.Center).size(32.dp), tint = Color.White)
        Icon(
            if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
            Modifier.align(Alignment.TopStart).padding(6.dp),
            tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
        )
    }
}
