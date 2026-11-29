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

    @Synchronized
    fun update(v: Double) {
        value = v
        at = SystemClock.elapsedRealtime()
        sum += v
        count++
    }

    @Synchronized
    fun average(): Double? = if (count == 0) null else sum / count

    /** Vrai si la valeur date de moins de 5 s. */
    val fresh: Boolean get() = value != null && SystemClock.elapsedRealtime() - at < 5000

    @Synchronized
    fun reset() {
        value = null; at = 0; sum = 0.0; count = 0
    }
}

/** État partagé entre le service et les écrans (même processus). */
object Hub {
    private val main = Handler(Looper.getMainLooper())

    val power = Metric()
    val cadence = Metric()
    val heartRate = Metric()
    val speed = Metric()

    @Volatile var radarSummary: String? = null
    @Volatile var radarAt: Long = 0
    @Volatile var radarVehicles = 0
    @Volatile var lastGesture: String = "aucun"

    @Volatile var serviceRunning = false

    /** Moment où le service a rallumé l'écran sur un geste (horloge elapsedRealtime). */
    @Volatile var wokeAt = 0L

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
        power.reset(); cadence.reset(); heartRate.reset(); speed.reset()
        radarSummary = null
        radarVehicles = 0
    }
}
