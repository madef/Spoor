package io.github.madef.spoor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

enum class Gesture(val label: String) {
    SINGLE("passage simple"),
    DOUBLE("double passage"),
    HOLD("main posée"),
}

/** Une valeur mesurée, avec sa moyenne depuis le début de la session. */
class Metric {
    @Volatile var value: Double? = null
        private set
    @Volatile var at: Long = 0
        private set
    private var sum = 0.0
    private var count = 0

    private val recent = ArrayDeque<Pair<Long, Double>>()

    @Synchronized
    fun update(v: Double) {
        value = v
        at = SystemClock.elapsedRealtime()
        // Les moyennes ignorent les pauses (zéros à l'arrêt).
        if (!Hub.paused) {
            sum += v
            count++
        }
        recent.addLast(at to v)
        while (recent.isNotEmpty() && at - recent.first().first > 10_000) recent.removeFirst()
    }

    /** Moyenne glissante sur les dernières [ms] millisecondes (ex. puissance 3 s). */
    @Synchronized
    fun rolling(ms: Long): Double? {
        val now = SystemClock.elapsedRealtime()
        val values = recent.filter { now - it.first <= ms }.map { it.second }
        return if (values.isEmpty()) null else values.average()
    }

    @Synchronized
    fun average(): Double? = if (count == 0) null else sum / count

    fun activeWithin(ms: Long): Boolean = value != null && SystemClock.elapsedRealtime() - at < ms

    /** Vrai si la valeur date de moins de 5 s. */
    val fresh: Boolean get() = value != null && SystemClock.elapsedRealtime() - at < 5000

    @Synchronized
    fun reset() {
        value = null; at = 0; sum = 0.0; count = 0; recent.clear()
    }
}

/** État partagé entre le service et les écrans (même processus). */
object Hub {
    private val main = Handler(Looper.getMainLooper())

    val power = Metric()
    val cadence = Metric()
    val heartRate = Metric()
    /** Puissance estimée (sans capteur de puissance). */
    val powerEst = Metric()

    /** Capteur adresse -> dernier moment où il a envoyé une mesure. */
    val sensorSeenAt = ConcurrentHashMap<String, Long>()
    fun activeSensors(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        return sensorSeenAt.filterValues { now - it < 60_000 }.keys
    }

    /** Capteurs connectés et abonnés (adresses), qu'ils émettent ou non. */
    val sensorConnected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile var activeBikeName: String? = null

    /** Vélo de la sortie en cours : fixé dès qu'un capteur d'un vélo émet, gardé jusqu'à la fin. */
    @Volatile var rideBikeId: String? = null

    /** Altitude barométrique (m), si le téléphone a un baromètre. */
    @Volatile var baroAltitude: Double? = null

    /** Vitesse du capteur de roue (prioritaire) et vitesse GPS. */
    val speed = Metric()
    val gpsSpeed = Metric()

    // GPS et session.
    @Volatile var sessionStart = 0L
    @Volatile var distanceM = 0.0
    @Volatile var movingMs = 0L
    @Volatile var elevationGainM = 0.0
    @Volatile var gpsFixAt = 0L
    @Volatile var gpsAccuracyM = 0f
    @Volatile var satsUsed = 0
    @Volatile var satsVisible = 0
    @Volatile var gpsEnabled = false

    /** Distances (m) des véhicules signalés par le radar, la plus proche en premier. */
    @Volatile var radarDistances: List<Int> = emptyList()
    @Volatile var radarConnected = false

    val gpsFresh: Boolean get() = SystemClock.elapsedRealtime() - gpsFixAt < 5000

    /** Vitesse à afficher : capteur de roue s'il émet, sinon GPS. */
    fun currentSpeed(): Double? = if (speed.fresh) speed.value else if (gpsSpeed.fresh) gpsSpeed.value else null

    /** Vitesse moyenne en mouvement, en km/h. */
    fun averageSpeed(): Double? = if (movingMs < 10_000) null else distanceM / (movingMs / 1000.0) * 3.6

    fun elapsedMs(): Long = if (sessionStart == 0L) 0 else SystemClock.elapsedRealtime() - sessionStart

    @Volatile var radarSummary: String? = null
    @Volatile var radarAt: Long = 0
    @Volatile var radarVehicles = 0
    @Volatile var lastGesture: String = "aucun"

    @Volatile var serviceRunning = false

    /** Une simulation de navigation a tourné pendant la sortie : pas d'envoi à Strava. */
    @Volatile var simulationUsed = false

    /** Pause automatique en cours (vitesse sous 3 km/h depuis plus de 5 s). */
    @Volatile var paused = false

    /** Résumé de la dernière sortie terminée (fichier GPX). */
    @Volatile var lastRide: String? = null

    /** Moment où le service a rallumé l'écran sur un geste (horloge elapsedRealtime). */
    @Volatile var wokeAt = 0L

    /** Écran à afficher quand un geste rallume l'écran. */
    @Volatile var wakeTarget: Class<*> = RideActivity::class.java

    /** Adresse du capteur -> état de connexion lisible. */
    val deviceStatus = ConcurrentHashMap<String, String>()

    private val logLines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.FRANCE)

    private val dataListeners = CopyOnWriteArrayList<() -> Unit>()
    private val gestureListeners = CopyOnWriteArrayList<(Gesture) -> Unit>()

    fun addDataListener(l: () -> Unit) = dataListeners.add(l)
    fun removeDataListener(l: () -> Unit) = dataListeners.remove(l)
    fun addGestureListener(l: (Gesture) -> Unit) = gestureListeners.add(l)
    fun removeGestureListener(l: (Gesture) -> Unit) = gestureListeners.remove(l)

    fun notifyData() {
        main.post { dataListeners.forEach { it() } }
    }

    fun gesture(g: Gesture) {
        main.post { gestureListeners.forEach { it(g) } }
    }

    fun log(message: String) {
        val line = "${timeFormat.format(Date())}  $message"
        synchronized(logLines) {
            logLines.addFirst(line)
            while (logLines.size > 150) logLines.removeLast()
        }
        notifyData()
    }

    fun logText(max: Int = 40): String = synchronized(logLines) { logLines.take(max).joinToString("\n") }

    fun resetSession() {
        power.reset(); cadence.reset(); heartRate.reset(); speed.reset(); gpsSpeed.reset(); powerEst.reset()
        radarSummary = null
        radarVehicles = 0
        radarDistances = emptyList()
        sessionStart = SystemClock.elapsedRealtime()
        distanceM = 0.0; movingMs = 0; elevationGainM = 0.0
        paused = false
        rideBikeId = null
    }
}
