package de.bcc.fotos.ui

import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Key
import de.bcc.fotos.e2e.GalleryKeys
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.bcc.fotos.BuildConfig
import de.bcc.fotos.R
import de.bcc.fotos.data.Usage

/** Zustand der Sicherung für die Anzeige. */
sealed interface BackupStatus {
    data object Idle : BackupStatus
    data object Waiting : BackupStatus
    data class Running(val done: Int, val total: Int) : BackupStatus
    data object Done : BackupStatus
    data object Failed : BackupStatus
}

/**
 * Text unter der Sicherungs-Zeile. "Alles gesichert" nur, wenn wirklich nichts mehr wartet, und "sichert neue Fotos" nur,
 * wenn die Sicherung [on] ist (nach dem Anmelden einer anderen Person ist sie aus).
 */
fun backupStatusText(status: BackupStatus, notBackedUp: Int, on: Boolean): Int = when {
    status == BackupStatus.Waiting -> R.string.backup_waiting
    status == BackupStatus.Failed -> R.string.backup_failed
    status == BackupStatus.Done && notBackedUp == 0 -> R.string.backup_done
    on -> R.string.backup_idle
    else -> R.string.backup_off
}

/** Was das Konto-Blatt anzeigt (aus dem ViewModel). */
class AccountState(
    val user: String,
    val usage: Usage?,
    val backup: Boolean,
    val wifiOnly: Boolean,
    val status: BackupStatus,
    val notBackedUp: Int,
    val partialAccess: Boolean,
    val lowStorage: Boolean,
    val autoDelete: Boolean,
    val showFamily: Boolean,
    val keys: GalleryKeys.State = GalleryKeys.State.OFF,
    val showMemories: Boolean = true,
    /** Android asks at every deletion; "Medienverwaltung" would end that. */
    val canStopAsking: Boolean = false,
    /** The app may not see any photo of this phone: nothing can be said about what is saved. */
    val noAccess: Boolean = false,
)

/** Der Schlüssel des gesperrten Ordners auf diesem Handy, für den Abmelden-Dialog. */
enum class LockedOnPhone {
    /** keiner hier */
    NONE,
    /** da, darf vergessen werden */
    OK,
    /** letztes freigegebenes Gerät ohne Notfallkopie: darf nicht vergessen werden */
    ONLY,
    /** ließ sich nicht prüfen: bleibt */
    UNKNOWN,
}

class AccountActions(
    val onBackup: (Boolean) -> Unit,
    val onWifiOnly: (Boolean) -> Unit,
    val onBackupNow: () -> Unit,
    val onFreeUp: () -> Unit,
    val onAutoDelete: (Boolean) -> Unit,
    val onShowFamily: (Boolean) -> Unit,
    val onAllowAll: () -> Unit,
    /** true = „Dieses Gerät vergessen“: auch den Schlüssel des gesperrten Ordners löschen. */
    val onLogout: (forgetLocked: Boolean) -> Unit,
    val onKeys: () -> Unit = {},
    val lockedOnPhone: suspend () -> LockedOnPhone = { LockedOnPhone.NONE },
    val onShowMemories: (Boolean) -> Unit = {},
    /** Opens Android's page for "Medienverwaltung". */
    val onStopAsking: () -> Unit = {},
)

/** Konto wie in der BCC-App: Kopf mit Bild, Speicher-Balken, gruppierte Zeilen, „Abmelden“ unten. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AccountSheet(s: AccountState, a: AccountActions, onDismiss: () -> Unit) {
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(Modifier.padding(start = 8.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(s.user, 56)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(s.user, style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.signed_in), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            AnimatedVisibility(s.usage != null, enter = fadeIn() + expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()), exit = fadeOut()) {
                s.usage?.let { u ->
                    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(bottom = 14.dp)) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Meter(stringResource(R.string.storage_own), u.used, u.quota)
                            Meter(stringResource(R.string.storage_family), u.familyUsed, u.familyQuota)
                        }
                    }
                }
            }
            if (s.partialAccess || s.noAccess) {
                Surface(
                    onClick = a.onAllowAll,
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.padding(bottom = 14.dp),
                ) {
                    Text(
                        stringResource(if (s.noAccess) R.string.no_access else R.string.partial_access),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
            SegRow(0, 3, Icons.Outlined.Backup, stringResource(R.string.backup_title), stringResource(R.string.backup_sub), { a.onBackup(!s.backup) }) {
                Toggle(s.backup, a.onBackup)
            }
            SegRow(1, 3, Icons.Outlined.Wifi, stringResource(R.string.wifi_title), stringResource(R.string.wifi_sub), { a.onWifiOnly(!s.wifiOnly) }) {
                Toggle(s.wifiOnly, a.onWifiOnly)
            }
            Segment(2, 3) {
                // Sicherung fertig: Wolke mit Haken hüpft kurz
                val saved = s.notBackedUp == 0 && !s.noAccess
                val hop = rememberHop("backup", saved)
                Box(Modifier.graphicsLayer { scaleX = hop; scaleY = hop }) {
                    RowIcon(if (saved) Icons.Outlined.CloudDone else Icons.Outlined.CloudOff)
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (saved) stringResource(R.string.all_backed_up)
                        else if (s.noAccess) stringResource(R.string.no_access_title)
                        else pluralStringResource(R.plurals.not_backed_up, s.notBackedUp, s.notBackedUp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        when (val st = s.status) {
                            is BackupStatus.Running -> stringResource(R.string.backup_running, st.done, st.total)
                            else -> stringResource(backupStatusText(st, s.notBackedUp, s.backup))
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val st = s.status
                    if (st is BackupStatus.Running) {
                        val progress = if (st.total > 0) (st.done.toFloat() / st.total).coerceIn(0f, 1f) else 0f
                        LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = a.onBackupNow, enabled = s.status !is BackupStatus.Running, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.backup_now))
                }
            }
            Spacer(Modifier.height(12.dp))
            val space = if (s.canStopAsking) 3 else 2
            SegRow(
                0, space, Icons.Outlined.CleaningServices, stringResource(R.string.free_up_title),
                stringResource(if (s.lowStorage) R.string.free_up_low else R.string.free_up_row_sub),
                a.onFreeUp,
            )
            SegRow(1, space, Icons.Outlined.DeleteSweep, stringResource(R.string.auto_delete_title), stringResource(R.string.auto_delete_sub), { a.onAutoDelete(!s.autoDelete) }) {
                Toggle(s.autoDelete, a.onAutoDelete)
            }
            if (s.canStopAsking) SegRow(2, space, Icons.Outlined.TouchApp, stringResource(R.string.manage_title), stringResource(R.string.manage_sub), a.onStopAsking)
            Spacer(Modifier.height(12.dp))
            SegRow(0, 2, Icons.Outlined.Groups, stringResource(R.string.family_title), stringResource(R.string.family_sub), { a.onShowFamily(!s.showFamily) }) {
                Toggle(s.showFamily, a.onShowFamily)
            }
            SegRow(1, 2, Icons.Outlined.History, stringResource(R.string.memories_title), stringResource(R.string.memories_sub), { a.onShowMemories(!s.showMemories) }) {
                Toggle(s.showMemories, a.onShowMemories)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                var cloudHelp by remember { mutableStateOf(false) }
                val cloud = remember(cloudHelp) { pickerState(ctx) }
                Spacer(Modifier.height(12.dp))
                SegRow(0, 1, Icons.Outlined.PhotoLibrary, stringResource(R.string.cloud_title), stringResource(pickerStateText(cloud)), { cloudHelp = true })
                if (cloudHelp) CloudPickerDialog(cloud) { cloudHelp = false }
            }
            if (s.keys != GalleryKeys.State.OFF) {
                Spacer(Modifier.height(12.dp))
                SegRow(
                    0, 1, Icons.Outlined.Key, stringResource(R.string.keys_title),
                    stringResource(
                        when (s.keys) {
                            GalleryKeys.State.READY -> R.string.keys_ready
                            GalleryKeys.State.LOCKED -> R.string.keys_locked
                            GalleryKeys.State.LOADING -> R.string.keys_loading
                            else -> R.string.keys_error
                        },
                    ),
                    if (s.keys == GalleryKeys.State.READY || s.keys == GalleryKeys.State.LOCKED) a.onKeys else null,
                )
            }
            Spacer(Modifier.height(12.dp))
            SegRow(
                0, 1, Icons.Outlined.Info, stringResource(R.string.app_name),
                stringResource(R.string.about_version, BuildConfig.VERSION_NAME) + "\n" + stringResource(R.string.about_text) + "\n" + stringResource(R.string.geo_attribution),
            )
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { confirmLogout = true }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.AutoMirrored.Outlined.Logout, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.logout))
            }
        }
    }
    if (confirmLogout) {
        var locked by remember { mutableStateOf<LockedOnPhone?>(null) }      // null = wird geprüft
        var forget by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { locked = a.lockedOnPhone() }
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            icon = { Icon(Icons.AutoMirrored.Outlined.Logout, null) },
            title = { Text(stringResource(R.string.logout) + "?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.logout_text))
                    when (locked) {
                        null -> Text(stringResource(R.string.logout_locked_checking), style = MaterialTheme.typography.bodySmall)
                        LockedOnPhone.NONE -> {}
                        LockedOnPhone.UNKNOWN -> Text(stringResource(R.string.logout_locked_unknown), style = MaterialTheme.typography.bodySmall)
                        LockedOnPhone.OK, LockedOnPhone.ONLY -> {
                            Text(stringResource(R.string.logout_locked_keep), style = MaterialTheme.typography.bodySmall)
                            val can = locked == LockedOnPhone.OK
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = can) { forget = !forget },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(forget && can, { forget = it }, enabled = can)
                                Text(stringResource(R.string.logout_locked_forget), style = MaterialTheme.typography.bodyMedium)
                            }
                            if (!can) Text(stringResource(R.string.logout_locked_only), color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                Button(enabled = locked != null, onClick = {
                    confirmLogout = false
                    onDismiss()
                    a.onLogout(forget && locked == LockedOnPhone.OK)
                }) { Text(stringResource(R.string.logout)) }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** The account sheet without an account: what is missing and how to get it. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PhoneOnlySheet(canStopAsking: Boolean, onStopAsking: () -> Unit, onLogin: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.padding(start = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar("", 56)
                Spacer(Modifier.width(16.dp))
                Text(stringResource(R.string.phone_only_title), style = MaterialTheme.typography.headlineSmall)
            }
            Text(stringResource(R.string.phone_only_text), Modifier.padding(horizontal = 8.dp).padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            val rows = if (canStopAsking) 2 else 1
            if (canStopAsking) SegRow(0, rows, Icons.Outlined.TouchApp, stringResource(R.string.manage_title), stringResource(R.string.manage_sub), onStopAsking)
            SegRow(
                rows - 1, rows, Icons.Outlined.Info, stringResource(R.string.app_name),
                stringResource(R.string.about_version, BuildConfig.VERSION_NAME) + "\n" + stringResource(R.string.about_text),
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onLogin, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(stringResource(R.string.login_button)) }
        }
    }
}

@Composable
private fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onChange,
        thumbContent = if (checked) ({ Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null,
    )
}

/** Teil einer Gruppe: außen große, innen kleine Ecken (wie in der BCC-App), federt beim Drücken. */
@Composable
private fun Segment(index: Int, count: Int, onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    val top = if (index == 0) 24.dp else 6.dp
    val bottom = if (index == count - 1) 24.dp else 6.dp
    val bg by animateColorAsState(MaterialTheme.colorScheme.surfaceContainer, label = "bg")
    val source = remember { MutableInteractionSource() }
    val click = if (onClick != null) Modifier.clickable(interactionSource = source, indication = androidx.compose.material3.ripple(), onClick = onClick) else Modifier
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(source, 0.98f)
            .clip(RoundedCornerShape(top, top, bottom, bottom))
            .background(bg)
            .then(click)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun SegRow(
    index: Int,
    count: Int,
    icon: ImageVector,
    title: String,
    sub: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Segment(index, count, onClick) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            sub?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        trailing?.let {
            Spacer(Modifier.width(8.dp))
            it()
        }
    }
}

/** Speicher-Balken: dick und rund, füllt sich beim Öffnen weich (wie in der BCC-App). */
@Composable
private fun Meter(label: String, used: Long, quota: Long) {
    val context = LocalContext.current
    val pct = if (quota > 0) used.toFloat() / quota else 0f
    val fill = remember { Animatable(0f) }
    LaunchedEffect(pct) { fill.animateTo(pct.coerceIn(0f, 1f), spring(dampingRatio = 0.8f, stiffness = 60f)) }
    val bad = pct >= .9f
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    pct >= 1f -> stringResource(R.string.storage_full)
                    bad -> stringResource(R.string.storage_almost)
                    else -> "${(pct * 100).toInt()} %"
                },
                style = MaterialTheme.typography.labelLarge,
                color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LinearProgressIndicator(
            progress = { fill.value.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(10.dp),
            color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            strokeCap = StrokeCap.Round,
        )
        Text(
            stringResource(R.string.storage_of, Formatter.formatShortFileSize(context, used), Formatter.formatShortFileSize(context, quota)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

