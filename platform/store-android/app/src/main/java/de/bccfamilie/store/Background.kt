package de.bccfamilie.store

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Server.init(this)
        Catalog.app = this
        Notify.channel(this)
        UpdateWorker.schedule(this)
    }
}

class Prefs(c: Context) {
    private val p = c.getSharedPreferences("store", Context.MODE_PRIVATE)
    /** Install updates in the background (when Android allows it without asking). */
    var auto: Boolean
        get() = p.getBoolean("auto", true)
        set(v) = p.edit { putBoolean("auto", v) }
    /** Notification when updates are there. */
    var notify: Boolean
        get() = p.getBoolean("notify", true)
        set(v) = p.edit { putBoolean("notify", v) }
    var askedNotifications: Boolean
        get() = p.getBoolean("asked_notifications", false)
        set(v) = p.edit { putBoolean("asked_notifications", v) }
}

/** Looks for updates about twice a day (only works at home or with the VPN; otherwise next time). */
class UpdateWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        val apps = try { Catalog.load() } catch (e: Exception) { return Result.success() }
        val prefs = Prefs(c)
        val updates = apps.mapNotNull { a -> Catalog.installed(c, a)?.takeIf { Catalog.hasUpdate(a, it) }?.let { a to it } }
        if (updates.isEmpty()) return Result.success()
        if (prefs.auto && Installer.canInstall(c)) {
            // the store itself last: installing it ends this process
            for ((a, _) in updates.sortedBy { it.first.self }) Installer.install(c, a, quiet = true)
        } else if (prefs.notify) {
            // small changes ("minor") don't announce themselves
            val shown = updates.filter { (a, i) -> a.popupFrom > i.code || i.pkg != a.pkg }.map { it.first }
            if (shown.isNotEmpty()) Notify.updates(c, shown)
        }
        return Result.success()
    }

    companion object {
        fun schedule(c: Context) {
            val req = PeriodicWorkRequestBuilder<UpdateWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("updates", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}

object Notify {
    private const val CHANNEL = "updates"
    private const val UPDATES_ID = 1

    fun channel(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "App-Updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Neue Versionen der BCC-Apps"
        })
    }

    private fun allowed(c: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openStore(c: Context) = PendingIntent.getActivity(
        c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @Suppress("MissingPermission")
    fun updates(c: Context, apps: List<StoreApp>) {
        if (!allowed(c)) return
        val title = if (apps.size == 1) "Update für ${apps[0].name}" else "${apps.size} Updates verfügbar"
        val text = if (apps.size == 1) "Version ${apps[0].version} ist da. Tippen zum Aktualisieren." else apps.joinToString(", ") { it.name }
        NotificationManagerCompat.from(c).notify(UPDATES_ID, NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text)
            .setContentIntent(openStore(c)).setAutoCancel(true).build())
    }

    /** Android needs a tap before it installs (e.g. the app was installed from somewhere else before). */
    @Suppress("MissingPermission")
    fun confirm(c: Context, id: String, name: String, confirm: Intent) {
        if (!allowed(c)) return
        val pi = PendingIntent.getActivity(c, id.hashCode(), confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        NotificationManagerCompat.from(c).notify(id.hashCode(), NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle("$name ist bereit")
            .setContentText("Tippen, um das Update zu installieren.")
            .setContentIntent(pi).setAutoCancel(true).build())
    }

    fun cancel(c: Context, id: String) {
        NotificationManagerCompat.from(c).cancel(id.hashCode())
        NotificationManagerCompat.from(c).cancel(UPDATES_ID)
    }
}
