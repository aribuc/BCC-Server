package de.bccfamilie.kalender

import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ViewWeek
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
private fun InfoLine(icon: ImageVector, text: String, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(20.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
}

/** Shows one event (tap in a view). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailSheet(s: State, i: Inst, onDismiss: () -> Unit, onEdit: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit) {
    val c = LocalContext.current
    val cal = s.cal(i.ev.calendar)
    val series = Series.seriesOf(i, s.events)
    val canEdit = cal?.writable == true && cal.local.not()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 10.dp)) { Dot(s.colorOf(i.ev), 16.dp) }
                Spacer(Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(i.ev.title.ifBlank { "(Ohne Titel)" }, style = MaterialTheme.typography.headlineSmall)
                    Text(Fmt.span(i), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!i.allDay && i.ev.zone.id != Fmt.zone.id) Text("Zeitzone: ${i.ev.zone.id}", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(12.dp))
            if (series != null) InfoLine(Icons.Filled.Repeat, Recurrence.describe(series.rrule, i.startDay()))
            if (i.ev.loc.isNotBlank()) InfoLine(Icons.Filled.LocationOn, i.ev.loc) {
                runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(i.ev.loc)))) }
            }
            if (i.ev.desc.isNotBlank()) InfoLine(Icons.AutoMirrored.Filled.Notes, i.ev.desc)
            for (m in i.ev.reminders.sorted()) InfoLine(Icons.Filled.Notifications, Reminder.label(m, i.allDay))
            InfoLine(Icons.Filled.CalendarMonth, (cal?.name ?: "") + if (cal?.local == true) "" else if (i.ev.by.isNotBlank()) " · zuletzt von ${cap(i.ev.by)}" else "")
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canEdit) FilledTonalButton(onClick = onEdit, shapes = ButtonDefaults.shapes()) { Icon(Icons.Filled.Edit, null); Spacer(Modifier.width(6.dp)); Text("Bearbeiten") }
                if (cal?.local != true) IconButton(onClick = onDuplicate) { Icon(Icons.Filled.ContentCopy, "Duplizieren") }
                IconButton(onClick = {
                    val text = listOf(i.ev.title, Fmt.span(i).replace("\n", ", "), i.ev.loc, i.ev.desc).filter { it.isNotBlank() }.joinToString("\n")
                    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Termin teilen"))
                }) { Icon(Icons.Filled.Share, "Teilen") }
                if (canEdit) IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Löschen") }
            }
        }
    }
}

/** "Nur dieser Termin / Dieser und alle folgenden / Alle Termine". */
@Composable
fun ScopeDialog(title: String, allowThis: Boolean = true, onDismiss: () -> Unit, onPick: (Scope) -> Unit) {
    var sel by remember { mutableStateOf(if (allowThis) Scope.THIS else Scope.ALL) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column {
            for ((sc, label) in listOf(Scope.THIS to "Dieser Termin", Scope.FOLLOWING to "Dieser und alle folgenden Termine", Scope.ALL to "Alle Termine")) {
                if (sc == Scope.THIS && !allowThis) continue
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { sel = sc }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(sel == sc, { sel = sc }); Text(label)
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { onPick(sel) }) { Text("OK") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

/** Settings of one calendar: name, color, people, export, delete/leave. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarSheet(s: State, calId: String, onDismiss: () -> Unit, onExport: (Cal) -> Unit, onImport: (Cal) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val cal = s.cal(calId) ?: run { onDismiss(); return }
    val me = Secure.user(c)
    val owner = cal.owner == me
    var rename by remember { mutableStateOf(false) }
    var color by remember { mutableStateOf(false) }
    var add by remember { mutableStateOf(false) }
    var del by remember { mutableStateOf(false) }
    fun act(block: suspend () -> Unit) = scope.launch { try { block() } catch (e: Exception) { toast(c, e.message ?: "Fehler") } }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.padding(start = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Dot(s.colorOf(cal.id), 20.dp)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(cal.name, style = MaterialTheme.typography.headlineSmall)
                    Text(when {
                        cal.local -> "Nur auf diesem Handy"
                        cal.family -> "Für die ganze Familie"
                        owner -> if (cal.shared) "Dein Kalender, geteilt" else "Dein Kalender"
                        else -> "Von ${cap(cal.owner)} · du kannst ${if (cal.writable) "eintragen" else "nur lesen"}"
                    }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (cal.local) {
                HolidayChooser()
                return@Column
            }
            val rows = buildList<Triple<ImageVector, String, () -> Unit>> {
                if (owner) add(Triple(Icons.Filled.Edit, "Umbenennen") { rename = true })
                add(Triple(Icons.Filled.CalendarMonth, "Farbe (nur für dich)") { color = true })
                add(Triple(Icons.Filled.Download, "Exportieren (.ics)") { onExport(cal) })
                if (cal.writable) add(Triple(Icons.Filled.Upload, "Termine importieren (.ics)") { onImport(cal) })
            }
            rows.forEachIndexed { k, (icon, t, f) -> SettingRow(k, rows.size, icon, t, onClick = f) { Icon(Icons.Filled.ChevronRight, null) } }

            GroupTitle("Personen")
            val members = cal.members.sortedWith(compareBy({ it.role != "owner" }, { it.user }))
            members.forEachIndexed { k, m ->
                Segment(k, members.size + if (owner && !cal.family) 1 else 0) {
                    Avatar(m.user, 36)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(cap(m.user) + if (m.user == me) " (du)" else "", style = MaterialTheme.typography.titleMedium)
                        Text(when (m.role) { "owner" -> "Besitzer"; "editor" -> "Kann eintragen"; else -> "Kann nur lesen" },
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (owner && m.role != "owner") {
                        TextButton(onClick = { act { Store.share(cal, m.user, if (m.role == "editor") "reader" else "editor")?.let { toast(c, it) } } }) {
                            Text(if (m.role == "editor") "Nur lesen" else "Eintragen")
                        }
                        IconButton(onClick = { act { Store.unshare(cal, m.user) } }) { Icon(Icons.Filled.PersonRemove, "Entfernen") }
                    }
                }
            }
            if (owner && !cal.family) Segment(members.size, members.size + 1, onClick = { add = true }) {
                Icon(Icons.Filled.PersonAdd, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(14.dp))
                Text("Person hinzufügen", color = MaterialTheme.colorScheme.primary)
            }
            if (cal.family) Text("Jede Person der Familie bekommt diesen Kalender automatisch, sobald sie den Kalender eingerichtet hat.",
                Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Alles ist Ende-zu-Ende verschlüsselt: Nur die Personen hier können die Termine lesen, der Server nicht.",
                Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { del = true }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(if (owner) "Kalender löschen" else "Kalender verlassen")
            }
        }
    }
    if (rename) TextDialog("Kalender umbenennen", cal.name, "Speichern", { rename = false }) { Store.renameCalendar(cal, it, cal.color) }
    if (color) AlertDialog(onDismissRequest = { color = false }, title = { Text("Farbe") }, text = {
        ColorPicker(s.colorOf(cal.id)) { v -> color = false; act { if (owner) Store.renameCalendar(cal, cal.name, v); Store.setLocalColor(cal.id, v) } }
    }, confirmButton = { TextButton(onClick = { color = false }) { Text("Fertig") } })
    if (add) AddPersonDialog(cal, { add = false })
    if (del) ConfirmDialog(if (owner) "„${cal.name}“ löschen?" else "„${cal.name}“ verlassen?",
        if (owner) "Der Kalender und alle Termine darin werden für alle gelöscht." else "Du siehst die Termine dann nicht mehr. ${cap(cal.owner)} kann dich wieder einladen.",
        if (owner) "Löschen" else "Verlassen", { del = false }) { act { Store.deleteCalendar(cal); onDismiss() } }
}

@Composable
private fun AddPersonDialog(cal: Cal, onDismiss: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var people by remember { mutableStateOf<List<Store.Person>?>(null) }
    var role by remember { mutableStateOf("editor") }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { people = try { Store.people() } catch (e: Exception) { error = e.message; emptyList() } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Person hinzufügen") }, text = {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(role == "editor", { role = "editor" }); Text("Kann eintragen")
                Spacer(Modifier.width(8.dp))
                RadioButton(role == "reader", { role = "reader" }); Text("Nur lesen")
            }
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                val list = people.orEmpty().filter { p -> !p.me && cal.members.none { it.user == p.name } }
                items(list, key = { it.name }) { p ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = p.pub != null) {
                        scope.launch {
                            try { val why = Store.share(cal, p.name, role); if (why == null) onDismiss() else error = why } catch (e: Exception) { error = e.message }
                        }
                    }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(p.name, 32); Spacer(Modifier.width(12.dp))
                        Column {
                            Text(cap(p.name))
                            if (p.pub == null) Text("Hat den Kalender noch nicht eingerichtet", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (people != null && list.isEmpty()) item { Text("Niemand weiter da.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Schließen") } })
}

@Composable
private fun HolidayChooser() {
    val scope = rememberCoroutineScope()
    var cur by remember { mutableStateOf(Store.prefs().getString("holidays", "") ?: "") }
    var open by remember { mutableStateOf(false) }
    SettingRow(0, 1, Icons.Filled.Flag, "Bundesland", if (cur == "off") "Aus" else Holidays.STATES[cur] ?: "Nur bundesweite Feiertage", onClick = { open = true })
    if (open) ListDialog("Feiertage", listOf("" to "Nur bundesweite") + Holidays.STATES.entries.map { it.key to it.value } + ("off" to "Keine Feiertage"),
        cur, { open = false }) { v -> cur = v; open = false; scope.launch { Store.setHolidays(v) } }
}

/** Einstellungen (only on this phone). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(onDismiss: () -> Unit, onChanged: () -> Unit, onImport: () -> Unit, onExportAll: () -> Unit) {
    val p = Store.prefs()
    var weekNo by remember { mutableStateOf(p.getBoolean("weekNumbers", false)) }
    var hideWe by remember { mutableStateOf(p.getBoolean("hideWeekend", false)) }
    var notify by remember { mutableStateOf(p.getBoolean("notifyChanges", true)) }
    var remT by remember { mutableStateOf(p.getInt("remTimed", 30)) }
    var remA by remember { mutableStateOf(p.getInt("remAllDay", 420)) }
    var pick by remember { mutableStateOf<String?>(null) }
    fun set(k: String, v: Boolean) { p.edit().putBoolean(k, v).apply(); onChanged() }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Einstellungen", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
            GroupTitle("Ansicht")
            SettingRow(0, 4, Icons.Filled.DarkMode, "Design", ThemeMode.LABELS.first { it.first == ThemeMode.mode.value }.second, onClick = { pick = "theme" })
            SettingRow(1, 4, Icons.Filled.Tag, "Kalenderwochen anzeigen", onClick = { weekNo = !weekNo; set("weekNumbers", weekNo) }) {
                Switch(weekNo, { weekNo = it; set("weekNumbers", it) })
            }
            SettingRow(2, 4, Icons.Filled.ViewWeek, "Wochenende ausblenden", "In Monat und Woche nur Mo – Fr", onClick = { hideWe = !hideWe; set("hideWeekend", hideWe) }) {
                Switch(hideWe, { hideWe = it; set("hideWeekend", it) })
            }
            Box { HolidayRow(3, 4) }
            GroupTitle("Erinnerungen")
            RemindersOff(Modifier.padding(horizontal = 16.dp))
            SettingRow(0, 3, Icons.Filled.Notifications, "Standard für Termine", if (remT == Reminder.NONE) "Keine" else Reminder.label(remT, false), onClick = { pick = "t" })
            SettingRow(1, 3, Icons.Filled.Event, "Standard für ganztägige", if (remA == Reminder.NONE) "Keine" else Reminder.label(remA, true), onClick = { pick = "a" })
            SettingRow(2, 3, Icons.Filled.NotificationsActive, "Änderungen von anderen melden", "Wenn jemand in geteilten Kalendern etwas ändert",
                onClick = { notify = !notify; set("notifyChanges", notify) }) { Switch(notify, { notify = it; set("notifyChanges", it) }) }
            GroupTitle("Daten")
            SettingRow(0, 3, Icons.Filled.Upload, "Importieren", "Aus Google: .ics- oder .zip-Datei", onClick = onImport)
            SettingRow(1, 3, Icons.Filled.Download, "Alles exportieren", "Alle Kalender als .zip", onClick = onExportAll)
            Box { SystemCalRow(2, 3) }
        }
    }
    when (pick) {
        "theme" -> ListDialog("Design", ThemeMode.LABELS, ThemeMode.mode.value, { pick = null }) { ThemeMode.set(p, it); pick = null }
        "t" -> ListDialog("Standard-Erinnerung", listOf(Reminder.NONE.toString() to "Keine") + Reminder.TIMED.map { it.toString() to Reminder.label(it, false) },
            remT.toString(), { pick = null }) { remT = it.toInt(); p.edit().putInt("remTimed", remT).apply(); pick = null }
        "a" -> ListDialog("Standard-Erinnerung (ganztägig)", listOf(Reminder.NONE.toString() to "Keine") + Reminder.ALLDAY.map { it.toString() to Reminder.label(it, true) },
            remA.toString(), { pick = null }) { remA = it.toInt(); p.edit().putInt("remAllDay", remA).apply(); pick = null }
    }
}

@Composable
private fun HolidayRow(index: Int, count: Int) {
    val scope = rememberCoroutineScope()
    var cur by remember { mutableStateOf(Store.prefs().getString("holidays", "") ?: "") }
    var open by remember { mutableStateOf(false) }
    SettingRow(index, count, Icons.Filled.Flag, "Feiertage", if (cur == "off") "Aus" else Holidays.STATES[cur] ?: "Bundesweit", onClick = { open = true })
    if (open) ListDialog("Feiertage", listOf("" to "Nur bundesweite") + Holidays.STATES.entries.map { it.key to it.value } + ("off" to "Keine Feiertage"),
        cur, { open = false }) { v -> cur = v; open = false; scope.launch { Store.setHolidays(v) } }
}

/** Mirror into Android's calendar, so other apps (e.g. Führerschein.live) can add events. */
@Composable
private fun SystemCalRow(index: Int, count: Int) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(SystemCal.enabled(c)) }
    var ask by remember { mutableStateOf(false) }
    fun enable() { Store.prefs().edit().putBoolean(SystemCal.PREF, true).apply(); on = true; SystemCal.soon(c) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) enable() else toast(c, "Ohne Zugriff auf den Kalender geht das nicht.")
    }
    fun toggle(v: Boolean) {
        if (v) ask = true
        else {
            on = false
            Store.prefs().edit().putBoolean(SystemCal.PREF, false).apply()
            scope.launch { SystemCal.remove(c) }
        }
    }
    SettingRow(index, count, Icons.Filled.CalendarMonth, "Im Android-Kalender anzeigen", "Damit andere Apps Termine eintragen können, z. B. Führerschein.live",
        onClick = { toggle(!on) }) { Switch(on, { toggle(it) }) }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text("Im Android-Kalender anzeigen?") },
        text = {
            Text("Deine Kalender erscheinen dann auch im Kalender von Android. Andere Apps können dort Termine eintragen – " +
                "die übernimmt BCC Kalender, verschlüsselt sie und gleicht sie ab.\n\n" +
                "Achtung: Apps mit Kalender-Berechtigung können deine Termine auf diesem Handy dann lesen. " +
                "Auf dem Server bleibt alles verschlüsselt.")
        },
        confirmButton = {
            TextButton({
                ask = false
                if (SystemCal.permitted(c)) enable()
                else perm.launch(arrayOf(android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR))
            }) { Text("Einschalten") }
        },
        dismissButton = { TextButton({ ask = false }) { Text("Abbrechen") } },
    )
}

/** The account button at the top: like in the BCC app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountSheet(me: String, pending: Int, onDismiss: () -> Unit, onSettings: () -> Unit, onLogout: () -> Unit) {
    val c = LocalContext.current
    var newCode by remember { mutableStateOf<String?>(null) }
    var askCode by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.padding(start = 8.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(me, 56)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(cap(me), style = MaterialTheme.typography.headlineSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(4.dp))
                        Text("Ende-zu-Ende verschlüsselt", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            SettingRow(0, 2, Icons.Filled.Key, "Neuer Wiederherstellungs-Code", "Für deinen BCC-Schlüssel – der alte Code gilt dann nicht mehr", onClick = { askCode = true }) {
                Icon(Icons.Filled.ChevronRight, null)
            }
            SettingRow(1, 2, Icons.Filled.Settings, "Einstellungen", onClick = { onDismiss(); onSettings() }) { Icon(Icons.Filled.ChevronRight, null) }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { confirm = true }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.AutoMirrored.Filled.Logout, null); Spacer(Modifier.width(8.dp)); Text("Abmelden")
            }
        }
    }
    if (askCode) ConfirmDialog("Neuen Code erstellen?", "Der bisherige Wiederherstellungs-Code funktioniert danach nicht mehr.", "Neuer Code", { askCode = false }) {
        scope.launch { try { newCode = Store.newRecoveryCode() } catch (e: Exception) { toast(c, e.message ?: "Fehler") } }
    }
    newCode?.let { code ->
        AlertDialog(onDismissRequest = {}, title = { Text("Neuer Wiederherstellungs-Code") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Schreib ihn auf und leg ihn sicher weg.")
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(code.chunked(15).joinToString("\n"), Modifier.fillMaxWidth().padding(18.dp), fontFamily = FontFamily.Monospace, fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                }
            }
        }, confirmButton = { TextButton(onClick = { newCode = null }) { Text("Aufgeschrieben") } })
    }
    if (confirm) ConfirmDialog("Abmelden?", (if (pending == 0) "" else "Achtung: ${if (pending == 1) "1 Änderung ist" else "$pending Änderungen sind"} " +
        "noch nicht auf dem Server und ${if (pending == 1) "geht" else "gehen"} verloren.\n\n") + "Auf dem Server bleibt alles. Zum Wiederkommen meldest du dich mit der PIN an und koppelst das Handy wieder (oder es übernimmt den Schlüssel aus der BCC-App).", "Abmelden",
        { confirm = false }) { onDismiss(); onLogout() }
}

/** Papierkorb: deleted in the last 30 days, can be restored. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashSheet(s: State, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val list = s.events.filter { it.deleted && s.cal(it.calendar)?.writable == true && it.parent == null }.sortedByDescending { it.updated }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text("Papierkorb", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 24.dp))
        Text("Gelöschte Termine bleiben 30 Tage hier.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 24.dp, bottom = 8.dp))
        LazyColumn(Modifier.heightIn(max = 520.dp).padding(horizontal = 16.dp)) {
            if (list.isEmpty()) item { Text("Leer", Modifier.fillMaxWidth().padding(32.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(list, key = { it.id }) { e ->
                Row(Modifier.animateItem().fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(s.colorOf(e)); Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.title.ifBlank { "(Ohne Titel)" }, style = MaterialTheme.typography.titleMedium)
                        Text(Fmt.relDay(if (e.allDay) java.time.LocalDate.ofEpochDay(e.start) else Fmt.day(e.start)) + " · " + (s.cal(e.calendar)?.name ?: ""),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { scope.launch { Store.put(e.copy(deleted = false)) } }) {
                        Icon(Icons.Filled.Restore, null); Spacer(Modifier.width(4.dp)); Text("Zurück")
                    }
                }
                HorizontalDivider()
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Someone's key changed (they reset their calendar - or something is wrong). */
@Composable
fun KeyChangeDialog(k: KeyChange, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = onDismiss, icon = { Icon(Icons.Filled.Warning, null) }, title = { Text("Neuer Schlüssel von ${cap(k.user)}") }, text = {
        Text("${cap(k.user)} hat den Kalender neu eingerichtet (Passwort und Code verloren?). Frag kurz nach, ob das stimmt – " +
            "nur dann wieder teilen.\n\nAlt: ${if (k.old.isBlank()) "–" else Crypto.fingerprint(Crypto.unb64(k.old))}\nNeu: ${Crypto.fingerprint(Crypto.unb64(k.pub))}")
    }, confirmButton = { TextButton(onClick = { scope.launch { Store.acceptKey(k.user, k.pub) }; onDismiss() }) { Text("Stimmt, wieder teilen") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Später") } })
}
