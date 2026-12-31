package net.bcc.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Server messages (disk warnings, night mode, USB ...) directly in the BCC app.
 * Switched on once with the admin password; a small background service keeps one connection
 * to the server open (works at home and with the FRITZ!Box VPN) and shows every message.
 */
object Alerts {
    private const val PREFS = "alerts"
    const val CH_HIGH = "alerts_high"
    const val CH_NORMAL = "alerts"
    const val CH_SERVICE = "alerts_service"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun token(c: Context): String? = p(c).getString("token", null)
    fun enabled(c: Context) = token(c) != null
    fun lastId(c: Context): String? = p(c).getString("last", null)
    fun setLastId(c: Context, id: String) = p(c).edit().putString("last", id).apply()

    /** Admin password -> token for this phone. Throws Api.HttpError with the server's message. */
    fun enable(c: Context, password: String) {
        val r = Api(c, null).postJson("/api/alerts/login", JSONObject().put("password", password).put("device", "${Build.MANUFACTURER} ${Build.MODEL}"))
        p(c).edit().putString("token", r.getString("token")).remove("last").apply()
        start(c)
    }

    fun disable(c: Context) {
        val t = token(c)
        p(c).edit().clear().apply()
        if (HomeVpn.configured(c)) start(c) else c.stopService(Intent(c, AlertService::class.java))   // keeps running for the VPN
        if (t != null) Thread { try { Api(c, t).postJson("/api/alerts/logout", JSONObject()) } catch (e: Exception) { } }.start()
    }

    /** Background service: server messages and/or the travel VPN (one service, one notification). */
    fun start(c: Context) {
        if (!enabled(c) && !HomeVpn.configured(c)) return
        try { c.startForegroundService(Intent(c, AlertService::class.java)) } catch (e: Exception) { }   // not allowed from the background on some phones
    }

    fun canNotify(c: Context) = Build.VERSION.SDK_INT < 33 ||
        c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun channels(c: Context): NotificationManager {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_HIGH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH_HIGH, "Server: wichtig", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "Warnungen vom BCC-Server (Festplatte, Ausfälle, USB-Geräte)" })
            nm.createNotificationChannel(NotificationChannel(CH_NORMAL, "Server: Hinweise", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Hinweise vom BCC-Server (Nachtmodus, Updates, alles wieder ok)" })
            nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "Verbindung zum Server", NotificationManager.IMPORTANCE_MIN)
                .apply { description = "Dauerhafte Anzeige, solange die App auf Nachrichten wartet. Kann ausgeblendet werden."; setShowBadge(false) })
        }
        return nm
    }

    /** Extra on the app start of a tapped server message (its notification id). */
    const val EXTRA_ALERT = "net.bcc.app.ALERT"
    /** Service command: a server message was tapped or swiped away -> show "waiting for messages" again. */
    const val ACTION_RESTORE = "net.bcc.app.RESTORE_STATUS"
    const val STATUS_ID = 7

    fun openApp(c: Context): PendingIntent = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)

    fun alertId(m: JSONObject): Int = m.optString("id").hashCode().let { if (it == 0 || it == STATUS_ID) it + 101 else it }

    private fun restoreIntent(c: Context, id: Int) = Intent(c, AlertService::class.java).setAction(ACTION_RESTORE).putExtra(EXTRA_ALERT, id)

    fun build(c: Context, m: JSONObject, id: Int): Notification {
        val prio = m.optInt("priority", 3)
        val title = m.optString("title").ifBlank { "BCC" }
        val text = m.optString("message")
        val open = PendingIntent.getActivity(c, id, Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(EXTRA_ALERT, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // swiped away (possible from Android 14 on): bring the status back as well
        val gone = PendingIntent.getService(c, id, restoreIntent(c, id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(c, if (prio >= 4) CH_HIGH else CH_NORMAL)
            .setSmallIcon(if (prio >= 4) android.R.drawable.stat_sys_warning else android.R.drawable.ic_dialog_info)
            .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setWhen(m.optLong("time", System.currentTimeMillis() / 1000) * 1000).setShowWhen(true)
            .setColor(0xFF6231DD.toInt()).setContentIntent(open).setDeleteIntent(gone).setAutoCancel(true)
            .setOnlyAlertOnce(true)                     // re-shown while it stands in for the status: no second sound
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    /** Plain notification (used when the message service is about to stop). */
    fun show(c: Context, m: JSONObject) {
        if (!canNotify(c)) return
        val id = alertId(m)
        channels(c).notify(id, build(c, m, id))
    }

    /** The app was opened by tapping a server message: the "waiting for messages" notice comes back. */
    fun opened(c: Context, intent: Intent?) {
        val id = intent?.getIntExtra(EXTRA_ALERT, 0) ?: 0
        if (id == 0) return
        intent?.removeExtra(EXTRA_ALERT)
        if (enabled(c) || HomeVpn.configured(c)) try { c.startService(restoreIntent(c, id)) } catch (e: Exception) { }
        c.getSystemService(NotificationManager::class.java).cancel(id)
    }
}

/** Keeps the connection to the server open and turns every message into a notification. */
class AlertService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var vpnWorker: Thread? = null
    private val wake = Object()
    private val vpnWake = Object()
    @Volatile private var alertText = ""
    @Volatile private var vpnText = ""
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var allNetCallback: ConnectivityManager.NetworkCallback? = null
    /** Server message shown in place of the "waiting for messages" notice until it is tapped (id, notification). */
    @Volatile private var held: Pair<Int, Notification>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun status(text: String) { alertText = text; showStatus() }

    @Synchronized
    private fun showStatus() {
        held?.let { (id, n) -> foreground(id, n); return }      // a message is showing: it stays instead of the status
        // one short line; the normal state ("waiting for messages", VPN off on Wi-Fi) says nothing extra
        val msg = if (alertText.startsWith("Server nicht")) "Server offline" else null
        val vpn = when {
            vpnText.isEmpty() -> null
            vpnText.contains("verbunden") -> "VPN an"
            vpnText.startsWith("verbinde") -> "VPN verbindet …"
            vpnText.startsWith("Erlaubnis") -> "VPN: Erlaubnis fehlt"
            vpnText.startsWith("Fehler") -> "VPN-Fehler"
            else -> null
        }
        val text = listOfNotNull(msg, vpn).joinToString(" · ").ifEmpty { "BCC läuft" }
        val n = Notification.Builder(this, Alerts.CH_SERVICE)
            .setSmallIcon(android.R.drawable.ic_popup_sync).setContentTitle(text)
            .setContentIntent(Alerts.openApp(this)).setOngoing(true).build()
        foreground(Alerts.STATUS_ID, n)
    }

    private fun foreground(id: Int, n: Notification) {
        // a new id replaces the service's notification: Android removes the previous one by itself
        if (Build.VERSION.SDK_INT >= 34) startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(id, n)
    }

    /** New server message: it takes the place of the "waiting for messages" notice (further ones appear normally). */
    @Synchronized
    private fun hold(m: JSONObject) {
        if (!Alerts.canNotify(this)) return
        val id = Alerts.alertId(m)
        val n = Alerts.build(this, m, id)
        if (held == null || held?.first == id) { held = id to n; showStatus() }
        else Alerts.channels(this).notify(id, n)
    }

    /** Message [id] was tapped or swiped away: show the next open message, or the status again. */
    @Synchronized
    private fun release(id: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        if (held?.first == id || id == 0) {
            held = try {
                nm.activeNotifications.firstOrNull { it.id != id && it.id != Alerts.STATUS_ID &&
                    (it.notification.channelId == Alerts.CH_HIGH || it.notification.channelId == Alerts.CH_NORMAL) }?.let { it.id to it.notification }
            } catch (e: Exception) { null }
            showStatus()
        }
        if (id != 0) nm.cancel(id)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Alerts.channels(this)
        if (intent?.action == Alerts.ACTION_RESTORE) release(intent.getIntExtra(Alerts.EXTRA_ALERT, 0))
        showStatus()
        if (!Alerts.enabled(this) && !HomeVpn.configured(this)) { stopSelf(); return START_NOT_STICKY }
        if (!running) {
            running = true
            // new network (home Wi-Fi again, mobile data, VPN switched on): react at once instead of waiting
            netCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { wakeAll() }
                override fun onLost(network: Network) { wakeAll() }
            }.also { try { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(it) } catch (e: Exception) { } }
            // while the VPN is up it is the default network, so Wi-Fi coming or going underneath must be watched directly
            allNetCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { wakeAll() }
                override fun onLost(network: Network) { wakeAll() }
            }.also { try { getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), it) } catch (e: Exception) { } }
        }
        if (Alerts.enabled(this) && worker?.isAlive != true) worker = Thread({ loop() }, "bcc-alerts").also { it.start() }
        else if (!Alerts.enabled(this)) alertText = ""
        if (HomeVpn.configured(this) && vpnWorker?.isAlive != true) vpnWorker = Thread({ vpnLoop() }, "bcc-vpn").also { it.start() }
        else wakeAll()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        if (held != null) stopForeground(STOP_FOREGROUND_DETACH)    // an unread message stays visible when the service stops
        listOfNotNull(netCallback, allNetCallback).forEach { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (e: Exception) { } }
        worker?.interrupt()
        vpnWorker?.interrupt()
        super.onDestroy()
    }

    private fun wakeAll() {
        synchronized(wake) { wake.notifyAll() }
        synchronized(vpnWake) { vpnWake.notifyAll() }
    }

    private fun pause(ms: Long) = synchronized(wake) { try { wake.wait(ms) } catch (e: InterruptedException) { } }

    /** Travel VPN: decide on every network change and once a minute (see HomeVpn). */
    private fun vpnLoop() {
        while (running && HomeVpn.configured(this)) {
            synchronized(vpnWake) { try { vpnWake.wait(3_000) } catch (e: InterruptedException) { } }   // let the network settle
            if (!running) break
            HomeVpn.tick(this)
            if (vpnText != HomeVpn.status) { vpnText = HomeVpn.status; showStatus(); VpnTile.refresh(this) }
            synchronized(vpnWake) { try { vpnWake.wait(60_000) } catch (e: InterruptedException) { } }
        }
        vpnText = ""
        if (!Alerts.enabled(this)) stopSelf() else showStatus()
    }

    private fun loop() {
        var backoff = 5_000L
        while (running) {
            val token = Alerts.token(this) ?: break
            var conn: HttpsURLConnection? = null
            try {
                val since = Alerts.lastId(this)
                conn = URL(Api.BASE + "/api/alerts/stream" + (if (since != null) "?since=$since" else "")).openConnection() as HttpsURLConnection
                conn.sslSocketFactory = ServerTrust.context(this).socketFactory
                conn.connectTimeout = 10_000
                conn.readTimeout = 120_000                      // the server sends a keepalive about every 45 s
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("X-BCC-Request", "1")
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", userAgent(this))
                val code = conn.responseCode
                if (code == 401) {                              // admin password changed or ended in the Verwaltung
                    Alerts.disable(this)
                    Alerts.show(this, JSONObject().put("id", "bcc-off").put("priority", 3).put("title", "Server-Nachrichten aus")
                        .put("message", "Die Anmeldung ist abgelaufen. In der BCC-App unter Konto › Server-Nachrichten wieder einschalten."))
                    break
                }
                if (code != 200) throw java.io.IOException("Fehler $code")
                status("Verbunden – wartet auf Nachrichten")
                backoff = 5_000L
                conn.inputStream.bufferedReader().use { r ->
                    while (running) {
                        val line = r.readLine() ?: break
                        val m = try { JSONObject(line) } catch (e: Exception) { continue }
                        if (m.optString("event") == "message") {
                            hold(m)
                            Alerts.setLastId(this, m.optString("id"))
                        }
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                status("Server nicht erreichbar – neuer Versuch gleich")
                pause(backoff)
                backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
                continue
            } finally {
                conn?.disconnect()
            }
            pause(2_000)                                        // connection ended normally: reconnect shortly
        }
        alertText = ""
        if (!HomeVpn.configured(this)) stopSelf() else showStatus()
    }
}

/** Starts the message service after a phone restart and after an app update. */
class AlertBoot : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Alerts.start(c)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Migration.reportBridge(c)
    }
}
