package de.bccfamilie.kalender

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object Reminder {
    val TIMED = listOf(0, 5, 10, 15, 30, 60, 120, 1440, 2880, 10080)
    val ALLDAY = listOf(-540, 420, 900, 2340, 9540)

    fun label(m: Int, allDay: Boolean): String = if (allDay) {
        // minutes before midnight of the first day; negative = on the day
        val dayBefore = Math.floorDiv(m + 1439, 1440)    // 0 = same day
        val t = LocalTime.MIDNIGHT.minusMinutes(m.toLong()).format(Fmt.time)
        when (dayBefore) { 0 -> "Am Tag um $t"; 1 -> "Am Vortag um $t"; 7 -> "1 Woche vorher um $t"; else -> "$dayBefore Tage vorher um $t" }
    } else when {
        m == 0 -> "Zum Terminbeginn"
        m % 10080 == 0 -> (m / 10080).let { if (it == 1) "1 Woche vorher" else "$it Wochen vorher" }
        m % 1440 == 0 -> (m / 1440).let { if (it == 1) "1 Tag vorher" else "$it Tage vorher" }
        m % 60 == 0 -> (m / 60).let { if (it == 1) "1 Stunde vorher" else "$it Stunden vorher" }
        m == 1 -> "1 Minute vorher"
        else -> "$m Minuten vorher"
    }

    /** Default reminders for new events (Einstellungen). NONE = keine. */
    const val NONE = Int.MIN_VALUE
    fun defaults(allDay: Boolean): List<Int> {
        val v = Store.prefs().getInt(if (allDay) "remAllDay" else "remTimed", if (allDay) 420 else 30)
        return if (v == NONE) emptyList() else listOf(v)
    }
}

private val ZONES = listOf("Europe/Berlin", "Europe/London", "Europe/Lisbon", "Europe/Paris", "Europe/Athens", "Europe/Istanbul", "Asia/Dubai",
    "Asia/Bangkok", "Asia/Tokyo", "Australia/Sydney", "America/New_York", "America/Chicago", "America/Los_Angeles", "UTC")

private fun zoneLabel(z: String): String {
    val off = runCatching { ZoneId.of(z).rules.getOffset(Instant.now()) }.getOrDefault(ZoneOffset.UTC)
    return "${z.substringAfterLast('/').replace('_', ' ')} (GMT${if (off.totalSeconds == 0) "" else off.id})"
}

/** The common choices for a start day, like Google. (rule or null, label) */
fun repeatChoices(d: LocalDate): List<Pair<String?, String>> {
    val dow = d.dayOfWeek
    val n = (d.dayOfMonth - 1) / 7 + 1
    val last = d.plusWeeks(1).month != d.month
    return buildList {
        add(null to "Einmalig")
        add(Rule("DAILY").format() to "Täglich")
        add(Rule("WEEKLY", byDay = listOf(0 to dow)).format() to "Wöchentlich am ${Recurrence.dayName(dow)}")
        add(Rule("WEEKLY", byDay = DayOfWeek.entries.take(5).map { 0 to it }).format() to "Jeden Werktag (Mo – Fr)")
        add(Rule("MONTHLY", byDay = listOf(n to dow)).format() to "Monatlich am ${Recurrence.ordinal(n)} ${Recurrence.dayName(dow)}")
        if (last) add(Rule("MONTHLY", byDay = listOf(-1 to dow)).format() to "Monatlich am letzten ${Recurrence.dayName(dow)}")
        add(Rule("MONTHLY", byMonthDay = listOf(d.dayOfMonth)).format() to "Monatlich am ${d.dayOfMonth}.")
        add(Rule("YEARLY").format() to "Jährlich am ${d.format(DateTimeFormatter.ofPattern("d. MMMM", DE))}")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(s: State, initial: Ev, isNew: Boolean, onCancel: () -> Unit, onSave: (Ev) -> Unit) {
    val z0 = initial.zone
    var title by remember { mutableStateOf(initial.title) }
    var allDay by remember { mutableStateOf(initial.allDay) }
    var tz by remember { mutableStateOf(initial.tz) }
    val zone = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneId.systemDefault())
    var sd by remember { mutableStateOf(if (initial.allDay) LocalDate.ofEpochDay(initial.start) else Instant.ofEpochMilli(initial.start).atZone(z0).toLocalDate()) }
    var ed by remember { mutableStateOf(if (initial.allDay) LocalDate.ofEpochDay(initial.end - 1) else Instant.ofEpochMilli(initial.end).atZone(z0).toLocalDate()) }
    var st by remember { mutableStateOf(if (initial.allDay) LocalTime.of(9, 0) else Instant.ofEpochMilli(initial.start).atZone(z0).toLocalTime()) }
    var et by remember { mutableStateOf(if (initial.allDay) LocalTime.of(10, 0) else Instant.ofEpochMilli(initial.end).atZone(z0).toLocalTime()) }
    var rrule by remember { mutableStateOf(initial.rrule) }
    var cal by remember { mutableStateOf(initial.calendar) }
    var color by remember { mutableStateOf(initial.color) }
    var reminders by remember { mutableStateOf(initial.reminders) }
    var loc by remember { mutableStateOf(initial.loc) }
    var desc by remember { mutableStateOf(initial.desc) }
    var quick by remember { mutableStateOf("") }
    // the same number of minutes means something else for whole days, so both kinds have their own list (as on the website); none stays none
    var other by remember { mutableStateOf(if (!isNew && initial.reminders.isEmpty()) emptyList() else Reminder.defaults(!initial.allDay)) }
    fun whole(v: Boolean) { if (v != allDay) { val r = reminders; reminders = other; other = r; allDay = v } }
    var pick by remember { mutableStateOf<String?>(null) }   // which picker is open
    var confirmClose by remember { mutableStateOf(false) }

    fun build(): Ev {
        var e = ed
        if (e.isBefore(sd)) e = sd
        return if (allDay) initial.copy(title = title.trim(), allDay = true, start = sd.toEpochDay(), end = e.toEpochDay() + 1, tz = tz, rrule = rrule,
            calendar = cal, color = color, reminders = reminders.sorted(), loc = loc.trim(), desc = desc.trim(), exdates = if (initial.allDay) initial.exdates else emptyList())
        else {
            val a = sd.atTime(st).atZone(zone).toInstant().toEpochMilli()
            var b = e.atTime(et).atZone(zone).toInstant().toEpochMilli()
            if (b < a) b = a + 3_600_000
            initial.copy(title = title.trim(), allDay = false, start = a, end = b, tz = tz, rrule = rrule, calendar = cal, color = color,
                reminders = reminders.sorted(), loc = loc.trim(), desc = desc.trim(), exdates = if (!initial.allDay) initial.exdates else emptyList())
        }
    }

    val changed = build().let { it.copy(updated = 0) != initial.copy(updated = 0) }
    BackHandler { if (changed) confirmClose = true else onCancel() }

    fun applyQuick() {
        if (quick.isBlank()) return
        val r = QuickParse.parse(quick)
        title = r.title
        sd = r.date
        if (r.start == null) {
            whole(true); ed = r.date.plusDays(r.days.toLong() - 1)
        } else {
            whole(false); st = r.start; et = r.end ?: r.start.plusHours(1); ed = if ((r.end ?: r.start.plusHours(1)) < r.start) r.date.plusDays(1) else r.date
        }
        rrule = r.weekly?.let { Rule("WEEKLY", byDay = listOf(0 to it)).format() }
        quick = ""
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (changed) confirmClose = true else onCancel() }) { Icon(Icons.Filled.Close, "Schließen") }
                Spacer(Modifier.weight(1f))
                Button(onClick = { onSave(build()) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.padding(end = 8.dp)) { Text("Speichern") }
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
                if (isNew) {
                    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp)) {
                            Icon(Icons.Filled.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                            TextField(quick, { quick = it }, placeholder = { Text("Schnell: „Zahnarzt morgen 15 Uhr“") }, singleLine = true,
                                modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { applyQuick() }),
                                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
                            if (quick.isNotBlank()) IconButton(onClick = { applyQuick() }) { Icon(Icons.AutoMirrored.Filled.Send, "Übernehmen") }
                        }
                    }
                }
                TextField(title, { title = it }, placeholder = { Text("Titel hinzufügen", fontSize = 26.sp) }, textStyle = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, top = 8.dp),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent))
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Line(Icons.Filled.AccessTime, "Ganztägig") { Switch(allDay, { whole(it) }) }
                Row(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp)) {
                    Text(sd.format(Fmt.dayShort), Modifier.weight(1f).clickable { pick = "sd" }.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
                    if (!allDay) Text(st.format(Fmt.time), Modifier.clickable { pick = "st" }.padding(12.dp), style = MaterialTheme.typography.bodyLarge)
                }
                Row(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp)) {
                    Text(ed.format(Fmt.dayShort), Modifier.weight(1f).clickable { pick = "ed" }.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
                    if (!allDay) Text(et.format(Fmt.time), Modifier.clickable { pick = "et" }.padding(12.dp), style = MaterialTheme.typography.bodyLarge)
                }
                if (!allDay) Line(Icons.Filled.Public, zoneLabel(tz), onClick = { pick = "tz" })
                Line(Icons.Filled.Repeat, repeatChoices(sd).firstOrNull { it.first == rrule }?.second ?: Recurrence.describe(rrule, sd), onClick = { pick = "rr" })
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                val c = s.cal(cal)
                Line(Icons.Filled.Event, c?.name ?: "Kalender wählen", onClick = { pick = "cal" }) { c?.let { Dot(s.colorOf(it.id)) } }
                Line(Icons.Filled.Palette, color?.let { v -> PALETTE.firstOrNull { it.second == v }?.first } ?: "Kalenderfarbe", onClick = { pick = "color" }) {
                    Dot(color ?: s.colorOf(cal))
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Icon(Icons.Filled.Notifications, null, Modifier.padding(top = 10.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(1f)) {
                        for (m in reminders.sorted()) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(Reminder.label(m, allDay), Modifier.weight(1f))
                            IconButton(onClick = { reminders = reminders - m }) { Icon(Icons.Filled.Close, "Entfernen", Modifier.size(18.dp)) }
                        }
                        Text("Erinnerung hinzufügen", Modifier.clickable { pick = "rem" }.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.primary)
                        if (reminders.isNotEmpty()) RemindersOff()
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Field(Icons.Filled.LocationOn, loc, { loc = it }, "Ort hinzufügen")
                Field(Icons.AutoMirrored.Filled.Notes, desc, { desc = it }, "Beschreibung hinzufügen", single = false)
            }
        }
    }

    when (pick) {
        "sd", "ed" -> DateDialog(if (pick == "sd") sd else ed, { pick = null }) { d ->
            if (pick == "sd") { val len = ed.toEpochDay() - sd.toEpochDay(); sd = d; ed = d.plusDays(len) } else ed = d
            pick = null
        }
        "st", "et" -> TimeDialog(if (pick == "st") st else et, { pick = null }) { t ->
            if (pick == "st") {
                val a = sd.atTime(st); val b = ed.atTime(et)
                val dur = java.time.Duration.between(a, b)
                st = t
                val nb = sd.atTime(t).plus(dur)
                ed = nb.toLocalDate(); et = nb.toLocalTime()
            } else {
                et = t
                if (sd == ed && t < st) ed = sd.plusDays(1)
            }
            pick = null
        }
        "tz" -> ListDialog("Zeitzone", (listOf(ZoneId.systemDefault().id, tz) + ZONES).distinct().map { it to zoneLabel(it) }, tz, { pick = null }) { tz = it; pick = null }
        "rr" -> RepeatDialog(sd, rrule, { pick = null }) { rrule = it; pick = null }
        "cal" -> ListDialog("Kalender", s.writable.map { it.id to it.name }, cal, { pick = null }) { cal = it; pick = null }
        "color" -> AlertDialog(onDismissRequest = { pick = null }, title = { Text("Farbe") }, text = {
            Column {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { color = null; pick = null }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(s.colorOf(cal), 24.dp); Spacer(Modifier.width(12.dp)); Text("Kalenderfarbe")
                }
                Spacer(Modifier.size(8.dp))
                ColorPicker(color) { color = it; pick = null }
            }
        }, confirmButton = { TextButton(onClick = { pick = null }) { Text("Fertig") } })
        "rem" -> ListDialog("Erinnerung", (if (allDay) Reminder.ALLDAY else Reminder.TIMED).filter { it !in reminders }.map { it.toString() to Reminder.label(it, allDay) }
            + ("custom" to "Benutzerdefiniert …"), null, { pick = null }) { v ->
            if (v == "custom") pick = "remc" else { reminders = reminders + v.toInt(); pick = null }
        }
        "remc" -> TextDialog("Minuten vorher", "", "Hinzufügen", { pick = null }, label = "Minuten") { v ->
            val m = v.toIntOrNull()?.takeIf { it in 0..40320 } ?: throw Exception("Bitte eine Zahl zwischen 0 und 40320.")
            reminders = (reminders + m).distinct()
        }
    }
    if (confirmClose) ConfirmDialog("Änderungen verwerfen?", "Was du eingegeben hast, wird nicht gespeichert.", "Verwerfen", { confirmClose = false }) { onCancel() }
}

/** Only there while Android keeps the reminders back: says so and leads to the switch. */
@Composable
fun RemindersOff(modifier: Modifier = Modifier) {
    val c = LocalContext.current
    var on by remember { mutableStateOf(Notify.reminds(c)) }
    LifecycleResumeEffect(Unit) { on = Notify.reminds(c); onPauseOrDispose { } }
    if (!on) Text("Dein Handy zeigt keine Erinnerungen an, weil die Benachrichtigungen aus sind. Tippe hier, um sie einzuschalten.",
        modifier.clip(RoundedCornerShape(12.dp)).clickable {
            runCatching { c.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)) }
        }.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Line(icon: ImageVector, text: String, onClick: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(24.dp))
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        trailing?.invoke()
    }
}

@Composable
private fun Field(icon: ImageVector, value: String, onChange: (String) -> Unit, hint: String, single: Boolean = true) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.padding(top = 16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        TextField(value, onChange, placeholder = { Text(hint) }, singleLine = single, minLines = if (single) 1 else 2, modifier = Modifier.weight(1f),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateDialog(value: LocalDate, onDismiss: () -> Unit, onPick: (LocalDate) -> Unit) {
    val st = rememberDatePickerState(initialSelectedDateMillis = value.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = { st.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } ?: onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }) {
        DatePicker(st, showModeToggle = true)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeDialog(value: LocalTime, onDismiss: () -> Unit, onPick: (LocalTime) -> Unit) {
    val st = rememberTimePickerState(value.hour, value.minute, is24Hour = true)
    AlertDialog(onDismissRequest = onDismiss, text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { TimePicker(st) } },
        confirmButton = { TextButton(onClick = { onPick(LocalTime.of(st.hour, st.minute)) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

@Composable
fun ListDialog(title: String, options: List<Pair<String, String>>, selected: String?, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp)) {
            items(options, key = { it.first }) { (k, label) ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(k) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(k == selected, { onPick(k) })
                    Text(label)
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

@Composable
private fun RepeatDialog(start: LocalDate, current: String?, onDismiss: () -> Unit, onPick: (String?) -> Unit) {
    var custom by remember { mutableStateOf(false) }
    val choices = repeatChoices(start)
    if (custom) { CustomRepeatDialog(start, current, onDismiss, onPick); return }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Wiederholen") }, text = {
        Column {
            for ((r, label) in choices) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(r) }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(r == current, { onPick(r) }); Text(label)
            }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { custom = true }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(current != null && choices.none { it.first == current }, { custom = true })
                Text("Benutzerdefiniert …")
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

@Composable
private fun CustomRepeatDialog(start: LocalDate, current: String?, onDismiss: () -> Unit, onPick: (String?) -> Unit) {
    val r0 = Rule.parse(current) ?: Rule("WEEKLY", byDay = listOf(0 to start.dayOfWeek))
    var freq by remember { mutableStateOf(r0.freq) }
    var interval by remember { mutableStateOf(r0.interval.toString()) }
    var days by remember { mutableStateOf(r0.byDay.filter { it.first == 0 }.map { it.second }.toSet().ifEmpty { setOf(start.dayOfWeek) }) }
    var end by remember { mutableStateOf(if (r0.count != null) "count" else if (r0.until != null) "until" else "never") }
    var count by remember { mutableStateOf((r0.count ?: 10).toString()) }
    var until by remember { mutableStateOf(r0.until ?: start.plusMonths(3)) }
    var pickUntil by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Benutzerdefiniert") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Alle ")
                OutlinedTextField(interval, { interval = it.filter(Char::isDigit).take(3) }, Modifier.width(72.dp), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((f, l) in listOf("DAILY" to "Tage", "WEEKLY" to "Wochen", "MONTHLY" to "Monate", "YEARLY" to "Jahre"))
                    FilterChip(freq == f, { freq = f }, label = { Text(l) })
            }
            if (freq == "WEEKLY") Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (d in DayOfWeek.entries) {
                    val on = d in days
                    Box(Modifier.size(34.dp).clip(CircleShape).background(if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh)
                        .clickable { days = if (on && days.size > 1) days - d else days + d }, contentAlignment = Alignment.Center) {
                        Text(Fmt.weekday(d).take(2), fontSize = 12.sp, color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
            Text("Endet", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(end == "never", { end = "never" }); Text("Nie") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(end == "until", { end = "until" }); Text("Am ")
                Text(until.format(Fmt.dayShort), Modifier.clickable { end = "until"; pickUntil = true }.padding(8.dp), color = MaterialTheme.colorScheme.primary)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(end == "count", { end = "count" }); Text("Nach ")
                OutlinedTextField(count, { count = it.filter(Char::isDigit).take(4); end = "count" }, Modifier.width(80.dp), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Text(" Mal")
            }
        }
    }, confirmButton = {
        TextButton(onClick = {
            val r = Rule(freq, interval = interval.toIntOrNull()?.coerceIn(1, 999) ?: 1,
                count = if (end == "count") count.toIntOrNull()?.coerceIn(1, 9999) ?: 10 else null,
                until = if (end == "until") until else null,
                byDay = if (freq == "WEEKLY") days.sorted().map { 0 to it } else emptyList(),
                byMonthDay = if (freq == "MONTHLY") listOf(start.dayOfMonth) else emptyList())
            onPick(r.format())
        }) { Text("Fertig") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
    if (pickUntil) DateDialog(until, { pickUntil = false }) { until = it; pickUntil = false }
}

