package de.bccfamilie.kalender

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Server.init(this)
        Store.init(this)
        Notify.channels(this)
        SyncWorker.schedule(this)
        SystemCal.watch(this)
    }
}

/** Every 15 minutes (Android's shortest), plus soon after a change on this phone. Only works at home or with the VPN. */
class SyncWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        Store.init(applicationContext)
        if (!Store.state.value.loaded) Store.load()
        Store.sync()
        return Result.success()
    }

    companion object {
        private val NET = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(c: Context) {
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(NET).build())
        }

        fun soon(c: Context) {
            WorkManager.getInstance(c).enqueueUniqueWork("sync-now", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(NET).build())
        }
    }
}

object Notify {
    const val REMINDERS = "reminders"
    const val CHANGES = "changes"
    private const val CHANGES_ID = 1

    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(REMINDERS, "Erinnerungen", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Erinnerungen an Termine"
        })
        nm.createNotificationChannel(NotificationChannel(CHANGES, "Änderungen von anderen", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Wenn jemand in einem geteilten Kalender etwas einträgt, ändert oder löscht"
        })
    }

    fun allowed(c: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Would a reminder be seen? The person can switch off the app's notifications or only the reminders. */
    fun reminds(c: Context) = NotificationManagerCompat.from(c).areNotificationsEnabled() &&
        c.getSystemService(NotificationManager::class.java).getNotificationChannel(REMINDERS)?.importance != NotificationManager.IMPORTANCE_NONE

    fun open(c: Context, eventId: String? = null, day: Long? = null, req: Int = 0): PendingIntent = PendingIntent.getActivity(
        c, req,
        Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .apply { eventId?.let { putExtra("event", it) }; day?.let { putExtra("day", it) } },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @Suppress("MissingPermission")
    fun changes(c: Context, lines: List<String>) {
        if (lines.isEmpty() || !allowed(c)) return
        val title = if (lines.size == 1) "Kalender geändert" else "${lines.size} Änderungen im Kalender"
        val style = NotificationCompat.InboxStyle().also { s -> lines.take(7).forEach { s.addLine(it) } }
        NotificationManagerCompat.from(c).notify(CHANGES_ID, NotificationCompat.Builder(c, CHANGES)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(lines.first()).setStyle(style)
            .setContentIntent(open(c)).setAutoCancel(true).build())
    }

    @Suppress("MissingPermission")
    fun reminder(c: Context, key: String, eventId: String, title: String, text: String, start: Long) {
        if (!allowed(c)) return
        val id = key.hashCode()
        val snooze = PendingIntent.getBroadcast(c, id,
            Intent(c, AlarmReceiver::class.java).setAction(AlarmReceiver.SNOOZE)
                .putExtra("key", key).putExtra("event", eventId).putExtra("start", start),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        NotificationManagerCompat.from(c).notify(id, NotificationCompat.Builder(c, REMINDERS)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_EVENT).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setWhen(start).setShowWhen(true)
            .setContentIntent(open(c, eventId, start, id)).setAutoCancel(true)
            .addAction(0, "In 10 Min. erinnern", snooze)
            .build())
    }
}

/** Reminders: one exact alarm at the next due time; when it rings, everything due until then is shown. */
object Reminders {
    private const val LOOKAHEAD = 35L * 24 * 3600_000
    private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMAN)
    private val DAY = DateTimeFormatter.ofPattern("EEE, d. MMM", Locale.GERMAN)

    private fun pending(c: Context) = PendingIntent.getBroadcast(c, 0, Intent(c, AlarmReceiver::class.java).setAction(AlarmReceiver.FIRE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** [at] = when it rings, [exp] = when it is pointless. */
    data class Ring(val i: Inst, val minutes: Int, val at: Long, val exp: Long)

    /** What rings after [from] until [to], in this order. Same rules as on the website (cal/remind.ts, checked with the same vectors):
     *  reminders of whole days follow the clock on the wall ("am Vortag um 17:00" also when the clocks change in the night), the
     *  others ring a fixed time before the event. */
    fun due(s: Shown, from: Long, to: Long): List<Ring> =
        s.instances(from - 24 * 3600_000L, to + LOOKAHEAD).filter { it.ev.calendar != Store.HOLIDAYS }.flatMap { i ->
            i.ev.reminders.distinct().map { m ->
                val at = if (i.allDay) i.startDay(s.zone).atStartOfDay().minusMinutes(m.toLong()).atZone(s.zone).toInstant().toEpochMilli()
                    else i.start - m * 60_000L
                Ring(i, m, at, maxOf(i.end, at + 600_000))
            }
        }.filter { it.at > from && it.at <= to }.sortedWith(compareBy({ it.at }, { it.i.start }, { it.i.ev.id }))

    /** Up to when everything was shown. In the future only if the clock was set back since: then it counts from now on. */
    internal fun since(last: Long, now: Long) = if (last > now + 60_000) now else last

    private fun last(c: Context): Long {
        val p = Store.prefs()
        val now = System.currentTimeMillis()
        val v = since(p.getLong("remLast", 0), now)
        if (v != 0L) return v
        p.edit().putLong("remLast", now).apply()
        return now
    }

    fun schedule(c: Context) {
        val s = Store.state.value
        val am = c.getSystemService(AlarmManager::class.java)
        if (!s.loaded || Secure.identity(c) == null) return
        val from = maxOf(last(c), System.currentTimeMillis() - 60_000)
        val next = due(s.shown, from, from + LOOKAHEAD).firstOrNull()?.at
        if (next == null) { am.cancel(pending(c)); return }
        alarm(c, next, pending(c))
    }

    private fun alarm(c: Context, at: Long, what: PendingIntent) {
        val am = c.getSystemService(AlarmManager::class.java)
        try { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, what) } catch (e: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, what) }
    }

    fun cancel(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        am.cancel(pending(c))
        later().forEach { am.cancel(again(c, it)) }
    }

    fun text(i: Inst, zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis()): String {
        val s = Instant.ofEpochMilli(i.start).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val day = when (s.toLocalDate()) { today -> "Heute"; today.plusDays(1) -> "Morgen"; else -> s.format(DAY) }
        val time = if (i.allDay) "ganztägig" else s.format(TIME) + " – " + Instant.ofEpochMilli(i.end).atZone(zone).format(TIME)
        return listOf("$day, $time", i.ev.loc.trim()).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** Show everything due up to now (+30 s) and set the next alarm. */
    suspend fun fire(c: Context) {
        if (!Store.state.value.loaded) Store.load()
        val s = Store.state.value
        val now = System.currentTimeMillis()
        val from = last(c)
        for ((i, _, _, exp) in due(s.shown, from, now + 30_000)) {
            if (exp < now) continue          // phone was off: don't show what is already over
            Notify.reminder(c, i.key, i.ev.id, i.ev.title.ifBlank { "(Ohne Titel)" }, text(i), i.start)
        }
        Store.prefs().edit().putLong("remLast", now + 30_000).apply()
        schedule(c)
    }

    // ---- "In 10 Min. erinnern"
    private const val LATER = "remLater"
    private const val TEN_MINUTES = 10 * 60_000L

    /** Written down until it rang, because a restart of the phone forgets every alarm. Only which event: its title stays encrypted. */
    internal data class Later(val event: String, val start: Long, val at: Long) {
        override fun toString() = "$at|$start|$event"

        companion object {
            fun of(s: String): Later? {
                val p = s.split('|', limit = 3)
                return if (p.size < 3) null else Later(p[2], p[1].toLongOrNull() ?: return null, p[0].toLongOrNull() ?: return null)
            }
        }
    }

    private fun later(): List<Later> = Store.prefs().getStringSet(LATER, emptySet())!!.mapNotNull { Later.of(it) }

    @Synchronized private fun write(l: Later, keep: Boolean) {
        val rest = later().filterNot { it.event == l.event && it.start == l.start }
        Store.prefs().edit().putStringSet(LATER, (if (keep) rest + l else rest).map { it.toString() }.toSet()).apply()
    }

    private fun again(c: Context, l: Later) = PendingIntent.getBroadcast(c, "${l.event}@${l.start}".hashCode(),
        Intent(c, AlarmReceiver::class.java).setAction(AlarmReceiver.AGAIN).putExtra("event", l.event).putExtra("start", l.start),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun snooze(c: Context, i: Intent) {
        NotificationManagerCompat.from(c).cancel((i.getStringExtra("key") ?: return).hashCode())
        val l = Later(i.getStringExtra("event") ?: return, i.getLongExtra("start", 0), System.currentTimeMillis() + TEN_MINUTES)
        write(l, keep = true)
        alarm(c, l.at, again(c, l))
    }

    /** Ten minutes later. */
    suspend fun again(c: Context, i: Intent) {
        if (!Store.state.value.loaded) Store.load()
        ring(c, Later(i.getStringExtra("event") ?: return, i.getLongExtra("start", 0), System.currentTimeMillis()))
    }

    /** After a restart or a changed clock: what is still to come gets its alarm back, what should have rung meanwhile rings now. */
    fun putOff(c: Context) {
        val now = System.currentTimeMillis()
        for (l in later()) if (l.at <= now + 30_000) ring(c, l) else alarm(c, minOf(l.at, now + TEN_MINUTES), again(c, l))
    }

    /** Unless the event was deleted or moved to another day, is over since, or the person signed out in between. */
    private fun ring(c: Context, l: Later) {
        write(l, keep = false)
        val i = Store.state.value.shown.occurrence(l.event, l.start) ?: return
        if (maxOf(i.end, l.at + TEN_MINUTES) < System.currentTimeMillis()) return
        Notify.reminder(c, i.key, i.ev.id, i.ev.title.ifBlank { "(Ohne Titel)" }, text(i), i.start)
    }
}

private val bg = CoroutineScope(SupervisorJob() + Dispatchers.IO)

class AlarmReceiver : BroadcastReceiver() {
    companion object {
        const val FIRE = "de.bccfamilie.kalender.FIRE"
        const val SNOOZE = "de.bccfamilie.kalender.SNOOZE"
        const val AGAIN = "de.bccfamilie.kalender.AGAIN"
    }

    override fun onReceive(c: Context, i: Intent) {
        Store.init(c)
        when (i.action) {
            SNOOZE -> Reminders.snooze(c, i)
            else -> {
                val done = goAsync()
                bg.launch { try { if (i.action == AGAIN) Reminders.again(c, i) else Reminders.fire(c) } finally { done.finish() } }
            }
        }
    }
}

private val SYSTEM_EVENTS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED)

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action !in SYSTEM_EVENTS) return       // exported for the system only: ignore anything another app sends
        Store.init(c)
        val done = goAsync()
        bg.launch {
            try {
                Store.load()
                Reminders.fire(c)
                Reminders.putOff(c)
            } finally { done.finish() }
        }
    }
}
