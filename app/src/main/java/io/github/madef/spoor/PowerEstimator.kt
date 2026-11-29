package io.github.madef.spoor

import android.location.Location
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Puissance estimée sans capteur, par le bilan des forces :
 * pesanteur (pente), roulement, air (vitesse + vent de face, densité selon température
 * et altitude) et accélération. Une estimation : ±15 à 25 % selon la pente et le vent.
 */
class PowerEstimator(private val settings: Settings) {
    private val history = ArrayDeque<Pair<Double, Double>>() // (distance m, altitude m)
    private var grade = 0.0
    private var prevV = -1.0
    private var prevT = 0L
    private var accel = 0.0

    fun onFix(loc: Location) {
        val now = SystemClock.elapsedRealtime()
        val v = (Hub.currentSpeed() ?: 0.0) / 3.6
        val alt = Hub.baroAltitude ?: if (loc.hasAltitude()) loc.altitude else null

        // Pente sur les ~150 derniers mètres parcourus.
        if (alt != null && v > 1.0) {
            history.addLast(Hub.distanceM to alt)
            while (history.size > 2 && Hub.distanceM - history.first().first > 150) history.removeFirst()
            val (d0, a0) = history.first()
            val dd = Hub.distanceM - d0
            if (dd > 40) grade = ((alt - a0) / dd).coerceIn(-0.25, 0.25)
        }

        // Accélération lissée.
        if (prevV >= 0 && now > prevT) {
            val a = (v - prevV) / ((now - prevT) / 1000.0)
            accel = 0.7 * accel + 0.3 * a.coerceIn(-3.0, 3.0)
        }
        prevV = v
        prevT = now

        if (v < 1.0) {
            Hub.powerEst.update(0.0)
            return
        }
        val bike = Bikes.active(settings)
        val type = bike?.type ?: BikeType.GRAVEL
        val mass = settings.riderKg + (bike?.weightKg ?: 10.0)
        val tempC = Wind.sensorTemperatureC ?: Wind.temperatureC ?: 15.0
        val rho = 1.225 * (288.15 / (273.15 + tempC)) * exp(-(alt ?: 0.0) / 8434.0)
        val vAir = v + (Wind.headwind() ?: 0.0) / 3.6
        val norm = sqrt(1 + grade * grade)
        val force = mass * 9.81 * (type.crr / norm + grade / norm) +
            0.5 * rho * type.cda * vAir * abs(vAir) +
            mass * 1.05 * accel
        Hub.powerEst.update(max(0.0, force * v / 0.97))
    }
}
