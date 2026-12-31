package de.bcc.fotos.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.data.Album
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.toPhoto

/** (Name, öffentlicher Schlüssel) eines Familienmitglieds. */
typealias Person = Pair<String, String>

/**
 * „Teilen“ wie in Google Fotos: oben die Familienmitglieder (nur sie – Ende-zu-Ende verschlüsselt), darunter die
 * bestehenden geteilten Alben, unten „Mit anderer App senden“ (Androids Teilen-Menü).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareSheet(
    count: Int,
    suggestedName: String,
    loadPersons: suspend () -> List<Person>?,
    albums: List<Album>,
    thumbUrl: (Long, Int) -> String,
    busy: Boolean,
    onShare: (people: List<Person>, name: String) -> Unit,
    onAddTo: (Album) -> Unit,
    onOtherApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    var persons by remember { mutableStateOf<List<Person>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { persons = loadPersons(); failed = persons == null }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var name by remember { mutableStateOf(suggestedName) }
    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(stringResource(R.string.share), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, bottom = 4.dp))
            Text(
                pluralStringResource(R.plurals.share_hint, count, count), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp),
            )
            val ps = persons
            when {
                ps == null && !failed -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                ps.isNullOrEmpty() -> Text(
                    stringResource(if (failed) R.string.share_persons_failed else R.string.share_nobody), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(24.dp),
                )
                else -> LazyRow(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(ps, key = { it.first }) { (who, _) ->
                        val on = who in chosen
                        Column(
                            Modifier.width(72.dp).clickable(enabled = !busy) { chosen = if (on) chosen - who else chosen + who },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box {
                                Box(Modifier.size(60.dp).then(if (on) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier),
                                    contentAlignment = Alignment.Center) { Avatar(who, 52) }
                                if (on) Icon(Icons.Filled.CheckCircle, null, tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.align(Alignment.BottomEnd).size(20.dp))
                            }
                            Text(who, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
            if (chosen.isNotEmpty()) {
                OutlinedTextField(
                    name, { name = it }, label = { Text(stringResource(R.string.share_album_name)) }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                )
                Button(
                    onClick = { onShare(persons.orEmpty().filter { it.first in chosen }, name.trim().ifEmpty { suggestedName }) },
                    enabled = !busy, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.share))
                }
            }
            if (albums.isNotEmpty()) {
                Text(stringResource(R.string.share_existing), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 24.dp, top = 12.dp, bottom = 4.dp))
                albums.forEach { album ->
                    SettingRow(
                        album.name, sharedSub(album),
                        leading = {
                            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.size(48.dp)) {
                                Box(contentAlignment = Alignment.Center) {
                                    val cover = album.cover
                                    if (cover != null) Thumb(NasMedia(id = cover).toPhoto(), 256, thumbUrl, Modifier.fillMaxSize())
                                    else Icon(Icons.Outlined.Groups, null)
                                }
                            }
                        },
                        onClick = { if (!busy) onAddTo(album) },
                    )
                }
            }
            SettingRow(stringResource(R.string.share_other_app), icon = Icons.Outlined.Share, onClick = { if (!busy) onOtherApp() })
        }
    }
}

/** Untertitel eines geteilten Albums: „von anna“ oder „mit ben, carl“. */
@Composable
fun sharedSub(album: Album): String =
    if (!album.mine) stringResource(R.string.shared_by_owner, album.owner)
    else if (album.members.isEmpty()) stringResource(R.string.shared_nobody_left)
    else stringResource(R.string.shared_with, album.members.joinToString(", "))

/** Familienmitglieder auswählen (Album: „Personen hinzufügen“ / „Person entfernen“). */
@Composable
fun PersonPickerDialog(
    title: String,
    confirm: String,
    load: suspend () -> List<String>?,
    danger: Boolean = false,
    single: Boolean = false,
    onDismiss: () -> Unit,
    onPick: (List<String>) -> Unit,
) {
    var names by remember { mutableStateOf<List<String>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { names = load(); loaded = true }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.PersonAdd, null) },
        title = { Text(title) },
        text = {
            val l = names
            when {
                !loaded -> CircularProgressIndicator()
                l.isNullOrEmpty() -> Text(stringResource(R.string.share_nobody_more))
                else -> Column {
                    l.forEach { n ->
                        Row(Modifier.fillMaxWidth().clickable { chosen = if (single) setOf(n) else if (n in chosen) chosen - n else chosen + n },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(n in chosen, null, modifier = Modifier.padding(12.dp))
                            Avatar(n, 28)
                            Text(n, modifier = Modifier.padding(start = 12.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onPick(chosen.toList()) }, enabled = chosen.isNotEmpty(),
                colors = if (danger) androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError,
                ) else androidx.compose.material3.ButtonDefaults.buttonColors(),
            ) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
