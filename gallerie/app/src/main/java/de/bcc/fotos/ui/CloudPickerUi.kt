package de.bcc.fotos.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.bcc.fotos.R
import de.bcc.fotos.cloud.CloudLibrary

/** Ist die Gallerie in der Android-Fotoauswahl (statt Google Fotos)? */
enum class PickerState { CURRENT, ALLOWED, BLOCKED }

fun pickerState(c: Context): PickerState {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return PickerState.BLOCKED
    val a = CloudLibrary.authority(c)
    return runCatching {
        when {
            MediaStore.isCurrentCloudMediaProviderAuthority(c.contentResolver, a) -> PickerState.CURRENT
            MediaStore.isSupportedCloudMediaProviderAuthority(c.contentResolver, a) -> PickerState.ALLOWED
            else -> PickerState.BLOCKED
        }
    }.getOrDefault(PickerState.BLOCKED)
}

fun pickerStateText(s: PickerState) = when (s) {
    PickerState.CURRENT -> R.string.cloud_current
    PickerState.ALLOWED -> R.string.cloud_allowed
    PickerState.BLOCKED -> R.string.cloud_blocked
}

/**
 * Android lässt nur Apps auf seiner Freigabeliste in die Fotoauswahl. Die Liste ändert nur adb vom PC aus (einmal);
 * Google Fotos steht bewusst nicht mit drauf.
 */
fun adbCommands(c: Context): String {
    // manche Android-Versionen führen Paketnamen, andere den Anbieter-Namen: beide aufnehmen
    val p = c.packageName + "," + CloudLibrary.authority(c)
    return listOf(
        "adb shell device_config override mediaprovider allowed_cloud_providers $p",
        "adb shell device_config override mediaprovider cloud_media_feature_enabled true",
        "adb shell device_config override storage_native_boot allowed_cloud_providers $p",
        "adb shell device_config override storage_native_boot cloud_media_feature_enabled true",
        "adb reboot",
        "adb shell content call --uri content://media --method set_cloud_provider --extra cloud_provider:s:${CloudLibrary.authority(c)}",
    ).joinToString("\n")
}

@Composable
fun CloudPickerDialog(state: PickerState, onClose: () -> Unit) {
    val c = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        icon = { Icon(Icons.Outlined.PhotoLibrary, null) },
        title = { Text(stringResource(R.string.cloud_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.cloud_text))
                Text(stringResource(pickerStateText(state)), style = MaterialTheme.typography.titleSmall)
                if (state == PickerState.BLOCKED) {
                    Text(stringResource(R.string.cloud_adb), style = MaterialTheme.typography.bodyMedium)
                    SelectionContainer {
                        Text(adbCommands(c), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                    Text(stringResource(R.string.cloud_adb_old), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(stringResource(R.string.cloud_other_way), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            if (state == PickerState.BLOCKED) TextButton(onClick = {
                c.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("adb", adbCommands(c)))
            }) { Text(stringResource(R.string.cloud_copy)) }
            else TextButton(onClick = {
                runCatching { c.startActivity(Intent("android.provider.action.PICK_IMAGES_SETTINGS")) }
                onClose()
            }) { Text(stringResource(R.string.cloud_open_settings)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.close)) } },
    )
}

