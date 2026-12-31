package de.bcc.fotos.ui

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import de.bcc.fotos.backup.Backup

/** Nobody answers a question faster than that: Android did not show one. */
private const val NO_QUESTION_MS = 1000L

/**
 * Asks for the photos of the phone; [onAnswer] comes after every answer. After two refusals Android shows no question any more
 * and says no at once. Then the page of this app in the settings opens: there it can still be allowed.
 */
@Composable
fun rememberPhotoAccess(onAnswer: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val answer by rememberUpdatedState(onAnswer)
    var inSettings by rememberSaveable { mutableStateOf(false) }
    val asked = remember { longArrayOf(0L) }
    val explains = { Backup.MEDIA_PERMISSIONS.any { activity?.shouldShowRequestPermissionRationale(it) == true } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!Backup.hasPermission(context) && !explains() && SystemClock.elapsedRealtime() - asked[0] < NO_QUESTION_MS) {
            inSettings = true
            runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
        }
        answer()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (inSettings) { inSettings = false; answer() } }
    return { asked[0] = SystemClock.elapsedRealtime(); launcher.launch(Backup.MEDIA_PERMISSIONS) }
}
