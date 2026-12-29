package com.relay.app.mesh

import android.util.Log

/**
 * Suit les nœuds connus du réseau mesh.
 *
 * Maintient pour chaque pair :
 * - Son adresse MAC BLE
 * - La dernière fois qu'on l'a vu
 * - Le nombre de messages qu'on lui a relayés
 * - Si on a déjà échangé des prekeys avec lui
 *
 * Ces métriques servent à Spray-and-Wait pour choisir
 * les N meilleurs relais pour chaque message.
 */
class NodeTracker {

    /**
     * Un appareil, joignable par Bluetooth, par le Wi-Fi local, ou les deux.
     * Chaque lien a sa propre fraîcheur : un pair entendu en Wi-Fi ne rend pas
     * valable une vieille adresse Bluetooth, et inversement.
     */
    class NodeInfo(val shortId: String) {
        /** Peut changer : Android fait tourner l'adresse Bluetooth (vie privée). */
        @Volatile var adresseBle: String = ""
        @Volatile var bleVuA: Long = 0L
        /** « wifi:192.168.1.5 », vide si jamais vu sur un réseau local. */
        @Volatile var adresseWifi: String = ""
        @Volatile var wifiVuA: Long = 0L
        /** Après un envoi Wi-Fi raté, on n'y revient pas avant cette heure. */
        @Volatile var wifiSuspenduJusqua: Long = 0L
        @Volatile var relayCount: Int = 0
        @Volatile var hasExchangedPreKeys: Boolean = false
        @Volatile var rssi: Int = -100   // Force du signal BLE — plus proche de 0 = mieux

        private fun wifiPermis() = System.currentTimeMillis() >= wifiSuspenduJusqua
        fun wifiUtilisable() = adresseWifi.isNotEmpty() && wifiPermis() &&
            System.currentTimeMillis() - wifiVuA < FRAICHEUR_MS

        /** Où lui écrire : le Wi-Fi local s'il répond, plus rapide, sinon le Bluetooth. */
        val macAddress: String
            get() = if (wifiUtilisable() || adresseBle.isEmpty()) adresseWifi else adresseBle

        val lastSeenAt: Long
            get() = if (adresseWifi.isNotEmpty() && wifiPermis()) maxOf(bleVuA, wifiVuA) else bleVuA
    }

    companion object {
        /** Au-delà, un lien n'est plus considéré comme à portée. */
        const val FRAICHEUR_MS = 30_000L
        /** Pause du Wi-Fi vers un pair après un envoi raté. */
        const val SUSPENSION_WIFI_MS = 60_000L
    }

    private val nodes = java.util.concurrent.ConcurrentHashMap<String, NodeInfo>()

    private fun noeud(shortId: String) = nodes.getOrPut(shortId) { NodeInfo(shortId) }

    /**
     * Enregistre ou met à jour un nœud découvert par le scan Bluetooth.
     */
    fun seen(shortId: String, macAddress: String, rssi: Int = -100) {
        noeud(shortId).apply {
            adresseBle = macAddress   // toujours la dernière adresse vue
            bleVuA = System.currentTimeMillis()
            this.rssi = rssi
        }
    }

    /**
     * Un pair répond sur le réseau local. Retourne vrai si ce lien n'était pas
     * utilisable juste avant : c'est alors une nouvelle rencontre par ce chemin.
     */
    fun vuWifi(shortId: String, adresse: String): Boolean {
        // Le routeur a pu redonner cette adresse à un autre téléphone
        nodes.values.filter { it.shortId != shortId && it.adresseWifi == adresse }
            .forEach { it.wifiVuA = 0L; it.adresseWifi = "" }
        val n = noeud(shortId)
        val avant = n.wifiUtilisable() && n.adresseWifi == adresse
        if (n.rssi == -100) n.rssi = -80   // pas de mesure Bluetooth : ni près ni loin
        n.adresseWifi = adresse
        n.wifiVuA = System.currentTimeMillis()
        return !avant && n.wifiUtilisable()
    }

    /**
     * L'envoi Wi-Fi vers cette adresse a échoué (réseau d'invités qui isole les
     * téléphones, pair parti) : pause, et retour de l'adresse Bluetooth du même
     * pair si elle est encore fraîche.
     */
    fun suspendreWifi(adresse: String): String? {
        val n = nodes.values.firstOrNull { it.adresseWifi == adresse } ?: return null
        val maintenant = System.currentTimeMillis()
        n.wifiSuspenduJusqua = maintenant + SUSPENSION_WIFI_MS
        return n.adresseBle.takeIf { it.isNotEmpty() && maintenant - n.bleVuA < FRAICHEUR_MS }
    }

    /** Wi-Fi local coupé : plus aucun pair n'est joignable par là. */
    fun oublierWifi() = nodes.values.forEach { it.wifiVuA = 0L; it.adresseWifi = "" }

    /**
     * Un paquet vient d'arriver directement de ce pair, par une connexion
     * Bluetooth : il est donc là, à cette adresse. Utile quand le scan ne l'a
     * pas encore reconnu (après un Bluetooth coupé, il a changé d'adresse et
     * certains téléphones remontent rarement l'identifiant).
     *
     * Retourne vrai si le pair n'était pas considéré à portée : c'est alors
     * une nouvelle rencontre. Si le scan l'a vu il y a moins de 30 s, on
     * garde son adresse de scan, la plus sûre.
     */
    fun vuParConnexion(shortId: String, macAddress: String): Boolean {
        val maintenant = System.currentTimeMillis()
        val n = noeud(shortId)
        if (maintenant - n.bleVuA < FRAICHEUR_MS) return false
        val etaitLa = maintenant - n.lastSeenAt < FRAICHEUR_MS
        if (n.rssi == -100) n.rssi = -80
        n.adresseBle = macAddress
        n.bleVuA = maintenant
        return !etaitLa
    }

    /**
     * Marque un nœud comme ayant échangé ses prekeys.
     * Ces nœuds sont préférés comme relais — plus fiables.
     */
    fun markPreKeyExchanged(shortId: String) {
        nodes[shortId]?.hasExchangedPreKeys = true
    }

    /**
     * Incrémente le compteur de relais pour un nœud.
     */
    fun recordRelay(shortId: String) {
        nodes[shortId]?.relayCount = (nodes[shortId]?.relayCount ?: 0) + 1
    }

    /**
     * Retourne les N meilleurs relais disponibles pour un message.
     *
     * Critères de sélection dans l'ordre :
     * 1. Nœuds actifs dans les 60 dernières secondes
     * 2. Préférence pour ceux qui ont échangé leurs prekeys
     * 3. Préférence pour le meilleur signal BLE (RSSI)
     * 4. Maximum N nœuds
     */
    fun getBestRelays(
        excludeShortId: String,
        count: Int = SprayAndWait.SPRAY_COPIES
    ): List<NodeInfo> {
        val cutoff = System.currentTimeMillis() - 30_000  // 30 secondes : au-delà l'adresse peut avoir changé

        return nodes.values
            .filter { it.shortId != excludeShortId }
            .filter { it.lastSeenAt > cutoff }
            .sortedWith(
                compareByDescending<NodeInfo> { it.hasExchangedPreKeys }
                    .thenByDescending { it.rssi }
            )
            .take(count)
    }

    /**
     * Retourne l'adresse MAC d'un pair par son shortId.
     */
    fun getMacAddress(shortId: String): String? {
        return nodes[shortId]?.macAddress
    }

    /**
     * Adresse d'un pair vu il y a moins de [withinMs] : au-delà, l'adresse a
     * pu changer (Bluetooth coupé puis rallumé) ou le pair est parti, et un
     * envoi direct échouerait.
     */
    fun adresseRecente(shortId: String, withinMs: Long = 30_000): String? =
        nodes[shortId]?.takeIf { System.currentTimeMillis() - it.lastSeenAt < withinMs }?.macAddress

    /** L'appareil connu à cette adresse, pour des journaux lisibles. */
    fun shortIdDe(macAddress: String): String? = nodes.values.firstOrNull {
        it.adresseBle == macAddress || it.adresseWifi == macAddress
    }?.shortId

    /**
     * Retourne tous les nœuds actifs récemment.
     */
    fun getActiveNodes(withinMs: Long = 120_000): List<NodeInfo> {
        val cutoff = System.currentTimeMillis() - withinMs
        return nodes.values.filter { it.lastSeenAt > cutoff }
    }

    /**
     * Nombre de nœuds actifs — affiché dans l'UI.
     */
    fun activeCount(): Int = getActiveNodes().size

    /**
     * Nettoie les nœuds qu'on n'a pas vus depuis 10 minutes.
     * Appelé périodiquement par MeshService.
     */
    fun prune() {
        val cutoff = System.currentTimeMillis() - 600_000
        val toRemove = nodes.filter { it.value.lastSeenAt < cutoff }.keys
        toRemove.forEach { nodes.remove(it) }
        if (toRemove.isNotEmpty()) {
            Log.d("NodeTracker", "Nœuds supprimés : ${toRemove.size}")
        }
    }
}