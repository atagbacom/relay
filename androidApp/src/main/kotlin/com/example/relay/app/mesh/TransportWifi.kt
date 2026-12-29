package com.relay.app.mesh

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * Second transport du mesh, à côté du Bluetooth : le réseau Wi-Fi local, même
 * sans internet (routeur sur batterie, partage de connexion d'un téléphone).
 *
 * Il n'allume ni ne rejoint aucun Wi-Fi : Android le réserve à l'utilisateur.
 * Il se sert de celui auquel le téléphone est déjà relié, ou qu'il partage.
 */
class TransportWifi(private val context: Context, private val shortId: String, private val parent: CoroutineScope) {

    companion object {
        private const val TAG = "RelayWifi"
        private const val BALISE_MS = 10_000L
        private const val DELAI_CONNEXION_MS = 4_000
        private const val DELAI_LECTURE_MS = 5_000
        /** Réceptions simultanées : au-delà, la connexion est fermée. */
        private const val RECEPTIONS_MAX = 8
        /** Un pair muet depuis ce délai ne reçoit plus de balise directe. */
        private const val OUBLI_MS = 300_000L
    }

    /** Un appareil Relay répond sur le réseau local : identifiant, adresse « wifi:… ». */
    var onPair: ((String, String) -> Unit)? = null
    var onPaquet: ((ByteArray) -> Unit)? = null

    private val gestionnaire = context.getSystemService(ConnectivityManager::class.java)
    /** Réseaux Wi-Fi d'Android, par nom d'interface. */
    private val reseaux = ConcurrentHashMap<String, Network>()
    private val pairs = ConcurrentHashMap<InetAddress, Long>()

    private var travail: Job? = null
    private var serveur: ServerSocket? = null
    private var ecoute: DatagramSocket? = null
    private var verrou: WifiManager.MulticastLock? = null
    private var suivi: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun demarrer() {
        if (travail != null) return
        try {
            val s = ServerSocket().also { serveur = it }
            s.reuseAddress = true
            s.bind(InetSocketAddress(ProtocoleWifi.PORT))
            val u = DatagramSocket(null).also { ecoute = it }
            u.reuseAddress = true
            u.bind(InetSocketAddress(ProtocoleWifi.PORT))
            // Sans ce verrou, le Wi-Fi jette les diffusions pour économiser la batterie
            verrou = context.applicationContext.getSystemService(WifiManager::class.java)
                .createMulticastLock("relay:balises").apply { setReferenceCounted(false); acquire() }
            suivreReseaux()
            val job = SupervisorJob(parent.coroutineContext[Job])
            travail = job
            val portee = CoroutineScope(parent.coroutineContext + job + Dispatchers.IO)
            portee.launch { recevoirPaquets(s, portee) }
            portee.launch { recevoirBalises(u) }
            portee.launch { while (isActive) { annoncer(); delay(BALISE_MS) } }
            EtatMesh.wifiLocal.value = "actif"
            EtatMesh.noter("Wi-Fi local actif")
        } catch (e: Exception) {
            arreter()
            EtatMesh.wifiLocal.value = "impossible (${e.javaClass.simpleName})"
            EtatMesh.noter("Wi-Fi local impossible : ${e.javaClass.simpleName} ${e.message.orEmpty()}")
        }
    }

    @Synchronized
    fun arreter() {
        travail?.cancel(); travail = null
        // Fermer les sockets débloque les lectures en cours
        runCatching { serveur?.close() }; serveur = null
        runCatching { ecoute?.close() }; ecoute = null
        runCatching { verrou?.release() }; verrou = null
        suivi?.let { runCatching { gestionnaire.unregisterNetworkCallback(it) } }; suivi = null
        reseaux.clear(); pairs.clear()
        EtatMesh.wifiLocal.value = "arrêté"
    }

    /**
     * Demande à Android de garder le Wi-Fi même « sans internet », et retient
     * chaque réseau : sans s'y lier, les envois partiraient par les données mobiles.
     */
    private fun suivreReseaux() {
        val rappel = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, proprietes: LinkProperties) {
                proprietes.interfaceName?.let { reseaux[it] = network }
            }
            override fun onLost(network: Network) { reseaux.values.removeAll { it == network } }
        }
        val demande = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        gestionnaire.requestNetwork(demande, rappel)
        suivi = rappel
    }

    // ─── Se trouver ─────────────────────────────────────────

    private fun annoncer() {
        val balise = ProtocoleWifi.encoderBalise(shortId)
        val maintenant = System.currentTimeMillis()
        pairs.values.removeAll { maintenant - it > OUBLI_MS }
        ProtocoleWifi.reseauxLocaux().forEach { reseau ->
            // Diffusion, puis directement aux pairs déjà vus : écran éteint,
            // certains téléphones ne reçoivent plus les diffusions
            val cibles = listOf(reseau.diffusion) + pairs.keys.filter { reseau.contient(it) }
            envoyerBalise(balise, reseau, cibles)
        }
    }

    private fun envoyerBalise(balise: ByteArray, reseau: ProtocoleWifi.ReseauLocal, cibles: List<InetAddress>) {
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                reseaux[reseau.nom]?.bindSocket(s)
                cibles.forEach { c -> runCatching { s.send(DatagramPacket(balise, balise.size, c, ProtocoleWifi.PORT)) } }
            }
        }.onFailure { Log.w(TAG, "Balise impossible sur ${reseau.nom}", it) }
    }

    private suspend fun recevoirBalises(socket: DatagramSocket) {
        val tampon = ByteArray(128)
        while (currentCoroutineContext().isActive) {
            val recu = DatagramPacket(tampon, tampon.size)
            try {
                socket.receive(recu)
            } catch (e: Exception) {
                if (socket.isClosed) return
                delay(1_000); continue
            }
            val id = ProtocoleWifi.decoderBalise(recu.data, recu.length) ?: continue
            if (id == shortId) continue
            val reseau = ProtocoleWifi.reseauxLocaux().firstOrNull { it.contient(recu.address) } ?: continue
            val nouveau = pairs.put(recu.address, System.currentTimeMillis()) == null
            // Réponse immédiate : l'autre nous trouve sans attendre notre prochaine balise
            if (nouveau) envoyerBalise(ProtocoleWifi.encoderBalise(shortId), reseau, listOf(recu.address))
            onPair?.invoke(id, ProtocoleWifi.adresse(recu.address))
        }
    }

    // ─── Échanger des paquets ───────────────────────────────

    private suspend fun recevoirPaquets(ecouteur: ServerSocket, portee: CoroutineScope) {
        val places = Semaphore(RECEPTIONS_MAX)
        while (currentCoroutineContext().isActive) {
            val client = try {
                ecouteur.accept()
            } catch (e: Exception) {
                if (ecouteur.isClosed) return
                delay(1_000); continue
            }
            // Seulement depuis notre réseau local, jamais depuis les données mobiles
            val local = ProtocoleWifi.reseauxLocaux().any { it.contient(client.inetAddress) }
            if (!local || !places.tryAcquire()) { runCatching { client.close() }; continue }
            // ATOMIC : la place est rendue et la connexion fermée même si on s'arrête ici
            @OptIn(ExperimentalCoroutinesApi::class)
            portee.launch(start = CoroutineStart.ATOMIC) {
                try {
                    client.use { c ->
                        c.soTimeout = DELAI_LECTURE_MS
                        ProtocoleWifi.lirePaquet(c.getInputStream())?.let { octets ->
                            c.getOutputStream().apply { write(ProtocoleWifi.RECU); flush() }
                            onPaquet?.invoke(octets)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Réception interrompue", e)
                } finally {
                    places.release()
                }
            }
        }
    }

    /** Envoie un paquet ; vrai si l'autre téléphone confirme l'avoir lu. Bloquant. */
    fun envoyer(adresse: String, octets: ByteArray): Boolean = try {
        val ip = ProtocoleWifi.ip(adresse)
        val reseau = ip?.let { cible -> ProtocoleWifi.reseauxLocaux().firstOrNull { it.contient(cible) } }
        if (ip == null || reseau == null) false
        else Socket().use { s ->
            reseaux[reseau.nom]?.bindSocket(s)
            s.connect(InetSocketAddress(ip, ProtocoleWifi.PORT), DELAI_CONNEXION_MS)
            s.soTimeout = DELAI_LECTURE_MS
            ProtocoleWifi.ecrirePaquet(s.getOutputStream(), s.getInputStream(), octets)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Envoi impossible vers $adresse", e)
        false
    }
}
