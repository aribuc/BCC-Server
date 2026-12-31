package net.bcc.app

import com.wireguard.config.Config
import com.wireguard.config.Interface
import java.net.InetAddress

/**
 * DNS inside the travel VPN: first the server's ad/tracker filter (dnsmasq + HaGeZi lists), then the FRITZ!Box
 * as fallback - the server sleeps at night, and without a working DNS the phone would have no internet.
 */
object VpnDns {
    val SERVERS: List<String> get() = listOf(Server.host, Server.router)

    fun withDns(c: Config): Config {
        val old = c.`interface`
        val b = Interface.Builder().setKeyPair(old.keyPair).addAddresses(old.addresses)
        old.mtu.ifPresent { b.setMtu(it) }
        old.listenPort.ifPresent { b.setListenPort(it) }
        SERVERS.forEach { b.addDnsServer(InetAddress.getByName(it)) }
        return Config.Builder().setInterface(b.build()).addPeers(c.peers).build()
    }
}
