package com.relay.app.mesh

import com.relay.app.model.PacketCodec
import com.relay.app.model.PacketType
import com.relay.app.model.RelayPacket
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class WifiLocalTest {

    private val ble = "11:11:11:11:11:11"
    private val wifi = "wifi:192.168.1.5"

    private fun paquet(taille: Int = 5_000) = PacketCodec.encode(
        RelayPacket(
            id = "m-1", type = PacketType.MESSAGE, senderId = "05aaaaaa", recipientId = "05bbbbbb",
            payload = ByteArray(taille) { it.toByte() }, signature = ByteArray(64), ttl = RelayPacket.MAX_HOPS
        )
    )

    @Test
    fun `une balise se relit, le reste est refusé`() {
        val id = "0123456789abcdef"
        assertEquals(id, ProtocoleWifi.decoderBalise(ProtocoleWifi.encoderBalise(id)))
        assertNull(ProtocoleWifi.decoderBalise("bonjour tout le monde".toByteArray()))
        assertNull(ProtocoleWifi.decoderBalise(ProtocoleWifi.encoderBalise("pas-un-identifiant")))
        assertNull(ProtocoleWifi.decoderBalise(ByteArray(0)))
    }

    @Test
    fun `une adresse ne passe jamais par un DNS`() {
        assertEquals(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 5)), ProtocoleWifi.ip(wifi))
        assertNull(ProtocoleWifi.ip("wifi:exemple.com"))
        assertNull(ProtocoleWifi.ip("wifi:1.2.3.400"))
    }

    @Test
    fun `un paquet traverse une vraie connexion et l'accusé revient`() {
        val envoye = paquet()
        var recu: ByteArray? = null
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { serveur ->
            val lecteur = thread {
                serveur.accept().use { c ->
                    c.soTimeout = 5_000
                    recu = ProtocoleWifi.lirePaquet(c.getInputStream())
                    c.getOutputStream().write(ProtocoleWifi.RECU)
                }
            }
            Socket(serveur.inetAddress, serveur.localPort).use { s ->
                s.soTimeout = 5_000
                assertTrue(ProtocoleWifi.ecrirePaquet(s.getOutputStream(), s.getInputStream(), envoye))
            }
            lecteur.join(5_000)
        }
        assertArrayEquals(envoye, recu)
    }

    @Test
    fun `un paquet coupé, trop grand ou étranger est refusé`() {
        val bon = paquet(100)
        assertNull(ProtocoleWifi.lirePaquet(ByteArrayInputStream(bon.copyOf(bon.size - 1))))
        assertNull(ProtocoleWifi.lirePaquet(ByteArrayInputStream(bon.clone().also { it[3] = 0x7F })))
        assertNull(ProtocoleWifi.lirePaquet(ByteArrayInputStream("GET / HTTP/1.1\r\n\r\n".toByteArray())))
    }

    @Test
    fun `seul le même réseau local est accepté`() {
        fun ip(a: Int, b: Int, c: Int, d: Int) = InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))
        val r = ProtocoleWifi.ReseauLocal("wlan0", ip(192, 168, 1, 2), ip(192, 168, 1, 255), 24)
        assertTrue(r.contient(ip(192, 168, 1, 77)))
        assertFalse(r.contient(ip(192, 168, 2, 77)))
        assertTrue(ProtocoleWifi.interfaceAcceptee("ap0"))
        assertFalse(ProtocoleWifi.interfaceAcceptee("rmnet_data0"))
        assertFalse(ProtocoleWifi.interfaceAcceptee("ccmni1"))
    }

    @Test
    fun `le Wi-Fi est préféré, un échec ramène au Bluetooth`() {
        val t = NodeTracker()
        t.seen("05dddddd", ble, -60)
        assertTrue("premier contact par ce chemin", t.vuWifi("05dddddd", wifi))
        assertFalse("déjà connu par ce chemin", t.vuWifi("05dddddd", wifi))
        assertEquals(wifi, t.adresseRecente("05dddddd"))

        assertEquals(ble, t.suspendreWifi(wifi))
        assertEquals(ble, t.adresseRecente("05dddddd"))
        t.vuWifi("05dddddd", wifi)
        assertEquals("pas de retour au Wi-Fi pendant la pause", ble, t.adresseRecente("05dddddd"))
    }

    @Test
    fun `sans Bluetooth, un pair Wi-Fi est à portée jusqu'à l'échec`() {
        val t = NodeTracker()
        t.vuWifi("05dddddd", wifi)
        assertEquals(wifi, t.adresseRecente("05dddddd"))
        assertNull(t.suspendreWifi(wifi))
        assertNull(t.adresseRecente("05dddddd"))
    }

    @Test
    fun `une adresse redonnée à un autre téléphone ne désigne plus l'ancien`() {
        val t = NodeTracker()
        t.vuWifi("05dddddd", wifi)
        t.vuWifi("05eeeeee", wifi)
        assertNull(t.adresseRecente("05dddddd"))
        assertEquals("05eeeeee", t.shortIdDe(wifi))
    }
}
