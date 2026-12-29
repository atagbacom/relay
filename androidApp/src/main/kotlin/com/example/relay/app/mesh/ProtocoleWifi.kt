package com.relay.app.mesh

import com.relay.app.model.PacketCodec
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Ce que les téléphones s'échangent sur un Wi-Fi local (routeur sans internet,
 * partage de connexion) : des balises pour se trouver (UDP), et les mêmes
 * paquets qu'en Bluetooth, déjà chiffrés et signés (TCP).
 *
 * Sans dépendance à Android, pour être testé hors téléphone.
 *
 * Balise, version 1 : "RLW" · version (1 octet) · identifiant (ASCII hexadécimal).
 */
object ProtocoleWifi {

    /** Même numéro pour les balises (UDP) et les paquets (TCP). */
    const val PORT = 47474
    /** Accusé d'un paquet lu en entier. */
    const val RECU = 0x06

    const val PREFIXE = "wifi:"
    private val MAGIQUE = byteArrayOf(0x52, 0x4C, 0x57) // "RLW"
    private const val VERSION: Byte = 1
    private val IDENTIFIANT = Regex("[0-9a-fA-F]{8,32}")

    fun estWifi(adresse: String) = adresse.startsWith(PREFIXE)
    fun adresse(ip: InetAddress) = PREFIXE + ip.hostAddress
    /** L'adresse IP, sans jamais interroger de DNS (null si ce n'est pas une IPv4). */
    fun ip(adresse: String): InetAddress? {
        val octets = adresse.removePrefix(PREFIXE).split('.').map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        return InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
    }

    fun encoderBalise(shortId: String): ByteArray = MAGIQUE + VERSION + shortId.toByteArray(Charsets.US_ASCII)

    /** L'identifiant annoncé, ou null si ce n'est pas une balise Relay valide. */
    fun decoderBalise(octets: ByteArray, taille: Int = octets.size): String? {
        if (taille !in 5..64 || taille > octets.size) return null
        if (MAGIQUE.indices.any { octets[it] != MAGIQUE[it] } || octets[3] != VERSION) return null
        return String(octets, 4, taille - 4, Charsets.US_ASCII).takeIf { IDENTIFIANT.matches(it) }
    }

    /** Écrit un paquet et attend l'accusé : vrai seulement si l'autre l'a lu en entier. */
    fun ecrirePaquet(sortie: OutputStream, entree: InputStream, paquet: ByteArray): Boolean {
        sortie.write(paquet)
        sortie.flush()
        return entree.read() == RECU
    }

    /**
     * Lit un paquet : l'en-tête donne la taille, refusée au-delà du maximum
     * avant de réserver la mémoire. Null si l'autre envoie autre chose.
     */
    fun lirePaquet(entree: InputStream): ByteArray? = try {
        val flux = DataInputStream(entree)
        val enTete = ByteArray(PacketCodec.TAILLE_EN_TETE)
        flux.readFully(enTete)
        val taille = ((enTete[3].toInt() and 0xFF) shl 24) or ((enTete[4].toInt() and 0xFF) shl 16) or
            ((enTete[5].toInt() and 0xFF) shl 8) or (enTete[6].toInt() and 0xFF)
        if (enTete[0] != MAGIQUE[0] || enTete[1] != MAGIQUE[1] ||
            taille <= PacketCodec.TAILLE_EN_TETE || taille > PacketCodec.MAX_TAILLE) null
        else {
            val corps = ByteArray(taille - PacketCodec.TAILLE_EN_TETE)
            flux.readFully(corps)
            ByteArrayOutputStream(taille).apply { write(enTete); write(corps) }.toByteArray()
        }
    } catch (_: EOFException) { null }

    /** Un réseau local auquel ce téléphone participe (client Wi-Fi ou point d'accès). */
    data class ReseauLocal(val nom: String, val ip: InetAddress, val diffusion: InetAddress, val prefixe: Int) {
        fun contient(autre: InetAddress): Boolean {
            val a = ip.address; val b = autre.address
            if (a.size != b.size) return false
            return (0 until prefixe).all { bit ->
                val masque = 0x80 shr (bit % 8)
                (a[bit / 8].toInt() and masque) == (b[bit / 8].toInt() and masque)
            }
        }
    }

    /** Données mobiles, VPN et boucle locale : jamais de Relay par là. */
    private val EXCLUES = Regex("^(rmnet|ccmni|pdp|wwan|tun|ppp|ipsec|dummy|lo).*")
    fun interfaceAcceptee(nom: String) = !EXCLUES.matches(nom)

    fun reseauxLocaux(): List<ReseauLocal> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && interfaceAcceptee(it.name) }
            .flatMap { i ->
                i.interfaceAddresses.mapNotNull { a ->
                    val diffusion = a.broadcast ?: return@mapNotNull null
                    if (a.address !is Inet4Address || !a.address.isSiteLocalAddress) return@mapNotNull null
                    ReseauLocal(i.name, a.address, diffusion, a.networkPrefixLength.toInt())
                }
            }
    }.getOrDefault(emptyList())
}
