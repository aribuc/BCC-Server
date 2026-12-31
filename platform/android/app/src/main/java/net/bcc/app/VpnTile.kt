package net.bcc.app

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * "BCC VPN" tile in the Android quick settings (swipe down from the top).
 * Tap = VPN on by hand (also in a foreign Wi-Fi), tap again = off. The hand choice holds until the phone changes
 * to another network; then the automatic rule (on only with mobile data) applies again. See HomeVpn.manual().
 * Not set up yet or VPN permission missing: the tap opens the BCC app instead.
 */
class VpnTile : TileService() {
    override fun onStartListening() { show() }

    override fun onClick() {
        val c = applicationContext
        if (!HomeVpn.configured(c) || HomeVpn.consentIntent(c) != null) { openApp(); return }
        HomeVpn.toggle(c)
        show()
        Alerts.start(c)                                     // wakes the background service, which switches the tunnel
    }

    private fun show() {
        val t = qsTile ?: return
        val c = applicationContext
        t.label = "BCC VPN"
        t.subtitle = HomeVpn.tileText(c)
        t.state = when {
            !HomeVpn.configured(c) -> Tile.STATE_INACTIVE
            HomeVpn.tileActive(c) -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        t.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }

    companion object {
        /** Asks Android to redraw the tile (after the VPN state changed in the background). */
        fun refresh(c: Context) {
            try { requestListeningState(c, ComponentName(c, VpnTile::class.java)) } catch (e: Exception) { }
        }
    }
}
