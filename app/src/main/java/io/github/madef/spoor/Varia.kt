package io.github.madef.spoor

import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Modes de la lumière arrière du radar Varia. [type] est l'octet de la commande Bluetooth
 * « 06 09 01 TT » (caractéristique 6a4e2f11), d'après les notes libres bike-radar-docs
 * (relevées sur un RearVue 820, à confirmer sur le RTL515).
 */
enum class LightMode(val label: String, val sub: String, val type: Int, val flash: Boolean = false) {
    SOLID("Fixe", "forte, sans clignoter", 0x11),
    PELOTON("Peloton", "modérée, pour rouler en groupe", 0x12),
    DAY_FLASH("Jour clignotant", "intensité maximale", 0x13, flash = true),
    NIGHT_FLASH("Nuit clignotant", "flash lent", 0x14, flash = true),
    OFF("Éteinte", "le radar reste actif", 0x1F);

    companion object {
        fun of(name: String?) = entries.firstOrNull { it.name == name }
        fun ofType(t: Int) = entries.firstOrNull { it.type == t }
    }
}

/** État du radar pour l'affichage : rien, route libre (vert bref), véhicule, véhicule rapide. */
enum class RadarState { NONE, CLEAR, APPROACH, FAST }

/** Événements qui méritent un bip, une vibration ou un réveil d'écran. */
enum class RadarEvent { VEHICLE, FAST, CLEAR, LOST }

/** Un véhicule suivi par le radar. */
class Vehicle(val id: Int, var distanceM: Int, var seenAt: Long) {
    /** Échantillons (temps, distance) récents pour la vitesse d'approche. */
    val samples = ArrayDeque<Pair<Long, Int>>()
    /** Vitesse d'approche relative au vélo, km/h (positive = se rapproche). */
    var closingKmh = 0.0
    var fast = false
}

/**
 * Radar et lumière Varia : suivi des véhicules (flux V1, caractéristique 6a4e3203) et
 * commande de la lumière. Partagé entre le service (connexion) et l'écran de sortie.
 */
object Varia {
    private const val TRACK_TIMEOUT_MS = 1500L
    private const val CLEAR_SHOW_MS = 3000L
    private const val SPEED_WINDOW_MS = 1500L

    @Volatile var fastKmh = 30
    @Volatile var connected = false

    private val tracks = LinkedHashMap<Int, Vehicle>()
    private var lastState = RadarState.NONE
    private var clearUntil = 0L

    private val listeners = CopyOnWriteArrayList<(RadarEvent) -> Unit>()
    fun addListener(l: (RadarEvent) -> Unit) = listeners.add(l)
    fun removeListener(l: (RadarEvent) -> Unit) = listeners.remove(l)
    private fun emit(e: RadarEvent) = listeners.forEach { it(e) }

    /** Véhicules suivis, le plus proche en premier. */
    @Synchronized
    fun vehicles(): List<Vehicle> {
        expire(SystemClock.elapsedRealtime())
        return tracks.values.sortedBy { it.distanceM }
    }

    @Synchronized
    fun state(): RadarState {
        val now = SystemClock.elapsedRealtime()
        expire(now)
        return when {
            !connected -> RadarState.NONE
            tracks.values.any { it.fast } -> RadarState.FAST
            tracks.isNotEmpty() -> RadarState.APPROACH
            now < clearUntil -> RadarState.CLEAR
            else -> RadarState.NONE
        }
    }

    /**
     * Trame du flux V1 : 1 octet (séquence, quartet bas = 2), puis 3 octets par véhicule :
     * identifiant (bit 7 = présent), distance en m, drapeau (sens inconnu, pas une vitesse).
     */
    @Synchronized
    fun onV1(v: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (v.isEmpty()) return
        if (v.size >= 4 && (v.size - 1) % 3 == 0 && (v[0].toInt() and 0x0F) == 0x02) {
            for (i in 0 until (v.size - 1) / 3) {
                val vid = v[1 + i * 3].toInt() and 0xFF
                val dist = v[2 + i * 3].toInt() and 0xFF
                if (vid < 0x80 || vid == 0xFD || vid == 0xFF || dist == 0xFF) continue
                val id = vid and 0x7F
                val t = tracks.getOrPut(id) { Vehicle(id, dist, now) }
                t.distanceM = dist
                t.seenAt = now
                t.samples.addLast(now to dist)
                while (t.samples.size > 2 && now - t.samples.first().first > SPEED_WINDOW_MS) t.samples.removeFirst()
                t.closingKmh = closing(t.samples)
                t.fast = t.closingKmh >= fastKmh
            }
        }
        // Battement seul (1 octet) : les véhicules non répétés expirent après 1,5 s,
        // pour ne pas clignoter si une trame se perd.
        expire(now)
        update(now)
    }

    /** Pente (m/s) des distances sur la fenêtre, convertie en km/h d'approche. */
    private fun closing(s: ArrayDeque<Pair<Long, Int>>): Double {
        if (s.size < 3) return 0.0
        val t0 = s.first().first
        val n = s.size.toDouble()
        val mx = s.sumOf { (it.first - t0) / 1000.0 } / n
        val my = s.sumOf { it.second.toDouble() } / n
        var num = 0.0; var den = 0.0
        for ((t, d) in s) {
            val x = (t - t0) / 1000.0 - mx
            num += x * (d - my); den += x * x
        }
        if (den < 0.05) return 0.0
        return -num / den * 3.6
    }

    private fun expire(now: Long) {
        val it = tracks.values.iterator()
        while (it.hasNext()) if (now - it.next().seenAt > TRACK_TIMEOUT_MS) it.remove()
    }

    /** Détecte les changements d'état pour les alertes. */
    @Synchronized
    fun tick() = update(SystemClock.elapsedRealtime())

    private fun update(now: Long) {
        expire(now)
        val st = when {
            tracks.values.any { it.fast } -> RadarState.FAST
            tracks.isNotEmpty() -> RadarState.APPROACH
            else -> RadarState.NONE
        }
        val prev = lastState
        lastState = st
        when {
            st == RadarState.FAST && prev != RadarState.FAST -> emit(RadarEvent.FAST)
            st == RadarState.APPROACH && prev == RadarState.NONE -> emit(RadarEvent.VEHICLE)
            st == RadarState.NONE && prev != RadarState.NONE -> { clearUntil = now + CLEAR_SHOW_MS; emit(RadarEvent.CLEAR) }
        }
    }

    @Synchronized
    fun onConnected(on: Boolean) {
        if (connected && !on) emit(RadarEvent.LOST)
        connected = on
        if (!on) { tracks.clear(); lastState = RadarState.NONE; clearUntil = 0 }
    }

    @Synchronized
    fun reset() {
        tracks.clear(); lastState = RadarState.NONE; clearUntil = 0
    }

    // ---- Lumière ----

    /** Envoi d'une commande à la lumière ; posé par la connexion Bluetooth du radar. */
    @Volatile var lightWriter: ((ByteArray) -> Unit)? = null

    /** La connexion du radar expose la commande de lumière (service 6a4e2f00). */
    val lightAvailable: Boolean get() = connected && lightWriter != null

    /** Mode voulu par Spoor pendant la sortie (renvoyé à chaque reconnexion). */
    @Volatile var desired: LightMode = LightMode.OFF

    /** Dernier mode signalé par le feu lui-même (bouton du feu). */
    @Volatile var reported: LightMode? = null

    val isOn: Boolean get() = desired != LightMode.OFF

    fun setLight(mode: LightMode) {
        desired = mode
        send()
    }

    /** Renvoie le mode voulu au feu (à la connexion, ou après un changement). */
    fun send() {
        val w = lightWriter ?: return
        val m = desired
        Hub.log("Lumière : ${m.label} (06 09 01 %02X)".format(m.type))
        w(byteArrayOf(0x06, 0x09, 0x01, m.type.toByte()))
    }

    /** Notification 6a4e2f14 « 01 [emplacement] ff [type] » : mode choisi au bouton du feu. */
    fun onModeState(v: ByteArray) {
        if (v.size == 4 && v[0].toInt() == 0x01 && (v[2].toInt() and 0xFF) == 0xFF) {
            val m = LightMode.ofType(v[3].toInt() and 0xFF)
            if (m != null && m != reported) {
                Hub.log("Lumière : le feu signale ${m.label}")
                // Le bouton du feu a changé le mode : on le suit pour ne pas le contredire.
                if (reported != null) desired = m
                reported = m
            }
        }
    }
}
