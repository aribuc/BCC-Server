package de.bcc.fotos.ui

import android.app.WallpaperManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.newFolderPath
import de.bcc.fotos.data.toPhoto

/** "Als Hintergrund festlegen": for which screen, or another app that can do more. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WallpaperSheet(onSet: (Int) -> Unit, onOther: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        SheetTitle(stringResource(R.string.wallpaper))
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            SettingRow(stringResource(R.string.wallpaper_home), icon = Icons.Outlined.Home, onClick = { onSet(WallpaperManager.FLAG_SYSTEM) })
            SettingRow(stringResource(R.string.wallpaper_lock), icon = Icons.Outlined.Lock, onClick = { onSet(WallpaperManager.FLAG_LOCK) })
            SettingRow(stringResource(R.string.wallpaper_both), icon = Icons.Outlined.Smartphone, onClick = { onSet(WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK) })
            SettingRow(stringResource(R.string.wallpaper_other), icon = Icons.AutoMirrored.Outlined.OpenInNew, onClick = onOther)
        }
    }
}

/** Which folder of the phone photos are moved to. [folders] = path → photos in it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderSheet(folders: List<Pair<String, List<LocalMedia>>>, onPick: (path: String) -> Unit, onDismiss: () -> Unit) {
    var naming by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        SheetTitle(stringResource(R.string.move_folder))
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 16.dp)) {
            item { SettingRow(stringResource(R.string.new_folder), icon = Icons.Outlined.CreateNewFolder, onClick = { naming = true }) }
            items(folders, key = { it.first }) { (path, list) ->
                val name = path.trimEnd('/').substringAfterLast('/')
                val count = pluralStringResource(R.plurals.album_count, list.size, list.size)
                // two folders may have the same name: then the path tells them apart
                val twice = folders.count { it.first.trimEnd('/').substringAfterLast('/').equals(name, ignoreCase = true) } > 1
                SettingRow(
                    name, if (twice) "$count · ${path.trimEnd('/')}" else count,
                    leading = {
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.size(48.dp)) {
                            Thumb(list.maxBy { it.modified }.toPhoto(), 256, { _, _ -> "" }, Modifier.fillMaxSize())
                        }
                    },
                    onClick = { onPick(path) },
                )
            }
        }
    }
    if (naming) NameDialog(stringResource(R.string.new_folder), "", stringResource(R.string.folder_name), Icons.Outlined.Folder, onDismiss = { naming = false }) { name ->
        newFolderPath(name)?.let(onPick)
    }
}

@Composable
private fun SheetTitle(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp))
