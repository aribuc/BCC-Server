package de.bcc.fotos.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.data.Photo
import de.bcc.fotos.e2e.PhotoInfo
import java.time.ZoneId

/** Infos bearbeiten: Datum, Ort, Beschreibung (wie auf der Website). [onSave]: Datum (null = unverändert), Ort, Beschreibung. */
@Composable
fun InfoEditDialog(photo: Photo, onDismiss: () -> Unit, onSave: (Long?, String, String) -> Unit) {
    val zone = ZoneId.systemDefault()
    val start = remember(photo) { PhotoInfo.formatDate(photo.time, zone) }
    var date by remember(photo) { mutableStateOf(start) }
    var place by remember(photo) { mutableStateOf(photo.nas?.place.orEmpty()) }
    var desc by remember(photo) { mutableStateOf(photo.nas?.desc.orEmpty()) }
    var bad by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.info_edit)) },
        text = {
            Column {
                OutlinedTextField(date, { date = it; bad = false }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.info_taken)) }, isError = bad)
                if (bad) Text(stringResource(R.string.info_bad_date), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(place, { place = it.take(200) }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true,
                    label = { Text(stringResource(R.string.info_place)) })
                OutlinedTextField(desc, { desc = it.take(2000) }, Modifier.fillMaxWidth().padding(top = 8.dp), minLines = 3,
                    label = { Text(stringResource(R.string.info_desc)) })
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val changed = date.trim() != start
                val t = if (changed) PhotoInfo.parseDate(date, zone) else null
                if (changed && t == null) { bad = true; return@TextButton }
                onSave(t, place, desc); onDismiss()
            }) { Text(stringResource(R.string.info_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
