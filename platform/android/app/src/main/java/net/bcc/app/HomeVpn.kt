package net.bcc.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import java.io.BufferedReader
import java.io.StringReader

/**
 * "Unterwegs-Zugang": the FRITZ!Box WireGuard VPN, run by the BCC app itself (no separate VPN app).
 *
 * - Set up once by scanning the FRITZ!Box QR code. Only the home network (192.168.178.0/24) goes through the
 *   tunnel, everything else stays direct (faster, saves battery, internet keeps working if home is offline).
 * - Automatic: on only while the phone uses mobile data; on any Wi-Fi it is off. Whether the server answers
 *   plays no role (it sleeps at night).
 * - By hand: the "BCC VPN" tile in the quick settings (VpnTile) switches it on/off until the network changes.
 * - Repair: WireGuard looks up the MyFRITZ address only when connecting. After the nightly IP change of the
 *   provider a running tunnel would keep sending to the old address - so when no handshake happened for a few
 *   minutes, the tunnel is reconnected, which looks the address up again.
 * Runs inside the existing background service of the app (AlertService), no extra process.
 */
object HomeVpn {
    private const val PREFS = "homevpn"
    private val HOME_NET: String get() = Server.homeNet
    private const val STALE_MS = 3 * 60_000L          // no handshake for 3 min -> reconnect
    @Volatile var status: String = "off"
        private set
    @Volatile private var upSince = 0L
    @Volatile private var lastRestart = 0L

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun configured(c: Context) = p(c).getString("config", null) != null
    fun auto(c: Context) = configured(c) && p(c).getBoolean("auto", true)
    fun setAuto(c: Context, on: Boolean) = p(c).edit().putBoolean("auto", on).apply()
    fun endpoint(c: Context): String? = config(c)?.peers?.firstOrNull()?.endpoint?.orElse(null)?.toString()

    private fun config(c: Context): Config? = p(c).getString("config", null)?.let {
        try { Config.parse(BufferedReader(StringReader(it))) } catch (e: Exception) { null }
    }

    private val tunnel = object : Tunnel {
        override fun getName() = "bcc-heim"
        override fun onStateChange(newState: Tunnel.State) {}
    }
    @Volatile private var backend: GoBackend? = null
    private fun backend(c: Context) = backend ?: synchronized(this) { backend ?: GoBackend(c.applicationContext).also { backend = it } }

    /** QR code text of the FRITZ!Box -> stored (only the home network through the tunnel; DNS is set in up(), see VpnDns). */
    fun import(c: Context, text: String): String? {
        val parsed = try { Config.parse(BufferedReader(StringReader(text))) } catch (e: Exception) {
            return "This is not a WireGuard QR code of the FRITZ!Box."
        }
        val peer = parsed.peers.firstOrNull() ?: return "The other end is missing in the QR code."
        val ep = peer.endpoint.orElse(null) ?: return "The address of the FRITZ!Box is missing in the QR code."
        val iface = Interface.Builder().setKeyPair(parsed.`interface`.keyPair).addAddresses(parsed.`interface`.addresses)
        parsed.`interface`.mtu.ifPresent { iface.setMtu(it) }
        val pb = Peer.Builder().setPublicKey(peer.publicKey).setEndpoint(ep)
            .addAllowedIp(InetNetwork.parse(HOME_NET)).setPersistentKeepalive(peer.persistentKeepalive.orElse(25))
        peer.preSharedKey.ifPresent { pb.setPreSharedKey(it) }
        val clean = Config.Builder().setInterface(iface.build()).addPeer(pb.build()).build()
        p(c).edit().putString("config", clean.toWgQuickString()).putBoolean("auto", true).apply()
        val host = ep.host
        return if (host.isNotEmpty() && host.all { it.isDigit() || it == '.' })
            "Careful: the QR code has a fixed IP ($host) instead of the MyFRITZ address – after the nightly change of the IP that stops working. " +
                "Please set up MyFRITZ in the FRITZ!Box and make the QR code again."
        else null
    }

    fun remove(c: Context) {
        try { backend(c).setState(tunnel, Tunnel.State.DOWN, null) } catch (e: Exception) { }
        p(c).edit().clear().apply()
        status = "off"
    }

    /** Android asks once whether the app may run a VPN; null = allowed. */
    fun consentIntent(c: Context) = VpnService.prepare(c)

    private fun isUp(c: Context) = try { backend(c).getState(tunnel) == Tunnel.State.UP } catch (e: Exception) { false }

    private fun up(c: Context) {
        val cfg = config(c)?.let { VpnDns.withDns(it) } ?: return
        backend(c).setState(tunnel, Tunnel.State.UP, cfg)
        upSince = System.currentTimeMillis()
    }

    private fun down(c: Context) {
        try { backend(c).setState(tunnel, Tunnel.State.DOWN, null) } catch (e: Exception) { }
        upSince = 0
    }

    private fun handshakeAgeMs(c: Context): Long? = try {
        val st = backend(c).getStatistics(tunnel)
        val last = st.peers().mapNotNull { st.peer(it)?.latestHandshakeEpochMillis() }.maxOrNull() ?: 0L
        if (last > 0) System.currentTimeMillis() - last else null
    } catch (e: Exception) { null }

    /**
     * true = the phone is on mobile data (no Wi-Fi/LAN connected), false = on Wi-Fi/LAN, null = no network.
     * Only the kind of connection counts - never whether the server answers: the server sleeps at night, and a
     * "server unreachable -> VPN on" rule switched the VPN on at home exactly then.
     */
    private fun onMobileData(c: Context): Boolean? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") val nets = cm.allNetworks
        var cellular = false
        for (n in nets) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return false
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) cellular = true
        }
        return if (cellular) true else null
    }

    /** The network the phone uses right now: "wifi:<id>" (Wi-Fi/LAN), "mobile", or null (none). */
    private fun netKey(c: Context): String? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") val nets = cm.allNetworks
        var cellular = false
        for (n in nets) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "wifi:$n"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = true
        }
        return if (cellular) "mobile" else null
    }

    /**
     * Quick-settings tile ("BCC VPN"): a tap switches the VPN on or off by hand, also in a foreign Wi-Fi (hotel).
     * The choice holds only for the network the phone is on at that moment: as soon as it changes to another
     * network (home Wi-Fi, back to mobile data), the automatic rule applies again. null = no hand choice.
     */
    fun manual(c: Context): Boolean? {
        val pr = p(c)
        val mode = pr.getString("manual", null) ?: return null
        val net = netKey(c)
        if (net != null && net != pr.getString("manual_net", null)) { pr.edit().remove("manual").remove("manual_net").apply(); return null }
        return mode == "on"
    }

    /** Tile tapped: on when it is off now, off when it is on (or connecting). Returns the new hand choice. */
    fun toggle(c: Context): Boolean {
        val on = !tileActive(c)
        p(c).edit().putString("manual", if (on) "on" else "off").putString("manual_net", netKey(c) ?: "none").apply()
        status = if (on) "connecting …" else "off by hand"
        return on
    }

    /** What the tile shows as "on": a hand choice, else whether the tunnel runs or is being set up. */
    fun tileActive(c: Context): Boolean = manual(c) ?: (status == "connected" || status.startsWith("connecting") || status.startsWith("connected again"))

    /** Second line of the tile. */
    fun tileText(c: Context): String {
        if (!configured(c)) return "Set up"
        val m = manual(c)
        return when {
            m == false -> "Off (until the network changes)"
            status.startsWith("Permission") -> "Permission missing"
            status.startsWith("Error") -> "Error"
            status == "connected" || status.startsWith("connected again") -> if (m == true) "On (until the network changes)" else "Connected"
            m == true || status.startsWith("connecting") -> "Connecting …"
            !auto(c) -> "Automatic is off"
            else -> "Automatic"
        }
    }

    /** Called by the background service on every network change and once a minute. */
    @Synchronized
    fun tick(c: Context) {
        if (!configured(c)) { status = "off"; return }
        when (manual(c)) {
            false -> { if (isUp(c)) down(c); status = "off by hand"; return }
            true -> if (onMobileData(c) == null) { status = "no network"; return }
            null -> {
                if (!auto(c)) { if (isUp(c)) down(c); status = "switched off"; return }
                when (onMobileData(c)) {
                    null -> { status = "no network"; return }
                    false -> { if (isUp(c)) down(c); status = "Wi-Fi – not needed"; return }
                    true -> Unit
                }
            }
        }
        if (consentIntent(c) != null) { status = "Permission missing – open the BCC app"; return }
        try {
            if (!isUp(c)) {
                up(c); status = "connecting …"; return
            }
            val age = handshakeAgeMs(c)
            val now = System.currentTimeMillis()
            val stale = (age == null && now - upSince > 45_000) || (age != null && age > STALE_MS)
            if (stale && now - lastRestart > 60_000) {
                lastRestart = now
                down(c); up(c)                                    // looks up the MyFRITZ address again
                status = "connected again (new address?)"
            } else if (age != null && age <= STALE_MS) {
                status = "connected"
            }
        } catch (e: Exception) {
            status = "Error: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}
