package net.bcc.app

import com.wireguard.config.Config
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class VpnDnsTest {
    private val base = """
        [Interface]
        PrivateKey = yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=
        Address = 192.168.178.201/24
        DNS = 8.8.8.8

        [Peer]
        PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
        AllowedIPs = 192.168.178.0/24
        Endpoint = example.myfritz.net:51820
    """.trimIndent()

    private fun parse(t: String) = Config.parse(BufferedReader(StringReader(t)))

    @Test fun filterServerFirstThenRouter() {
        Server.host = "192.168.178.89"
        val dns = VpnDns.withDns(parse(base)).`interface`.dnsServers.map { it.hostAddress }
        assertEquals(listOf("192.168.178.89", "192.168.178.1"), dns)
    }

    @Test fun keysAddressesAndPeerStay() {
        val c = VpnDns.withDns(parse(base))
        assertEquals(parse(base).`interface`.keyPair.publicKey.toBase64(), c.`interface`.keyPair.publicKey.toBase64())
        assertEquals(listOf("192.168.178.0/24"), c.peers.single().allowedIps.map { it.toString() })
        assertEquals("192.168.178.201/24", c.`interface`.addresses.single().toString())
    }
}
