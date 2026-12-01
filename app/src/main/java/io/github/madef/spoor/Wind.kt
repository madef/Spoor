package io.github.madef.spoor

import android.location.Location
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Vent réel via Open-Meteo (gratuit, sans clé), rafraîchi toutes les 10 min à partir
 * de la position arrondie (~1 km). Le vent relatif au cycliste se calcule avec le cap GPS.
 */
object Wind {
    @Volatile var speedKmh: Double? = null      // vent réel à 10 m
    @Volatile var gustKmh: Double? = null
    @Volatile var temperatureC: Double? = null  // météo, à 2 m
    @Volatile var sensorTemperatureC: Double? = null // capteur du téléphone, s'il existe
    @Volatile var fromDeg: Double? = null       // direction d'où vient le vent
    @Volatile var fetchedAt = 0L
    @Volatile var headingDeg: Double? = null    // cap du cycliste (GPS)
    @Volatile private var fetching = false
    @Volatile var lastError: String? = null

    /** Sortie qui attend sa prévision « au départ » : contexte et heure de départ. */
    @Volatile var plannedFor: Pair<android.content.Context, Long>? = null
    @Volatile private var plannedRetryAt = 0L

    fun onLocation(loc: Location) {
        if (System.currentTimeMillis() >= plannedRetryAt) plannedFor?.let { (c, start) ->
            plannedFor = null
            thread(name = "spoor-prevu") {
                try {
                    RideWeather.savePlanned(c, RideWeather.fetchPlanned(loc.latitude, loc.longitude).put("startMs", start))
                } catch (e: Exception) {
                    Hub.log("Prévision du départ indisponible : ${e.message}")
                    if (System.currentTimeMillis() - start < 30 * 60_000) { plannedRetryAt = System.currentTimeMillis() + 120_000; plannedFor = c to start }
                }
            }
        }
        if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 1.5f) headingDeg = loc.bearing.toDouble()
        val now = SystemClock.elapsedRealtime()
        if (fetching || (fetchedAt != 0L && now - fetchedAt < 10 * 60_000)) return
        fetching = true
        val lat = String.format(Locale.US, "%.2f", loc.latitude)
        val lon = String.format(Locale.US, "%.2f", loc.longitude)
        thread(name = "spoor-vent") {
            try {
                val url = URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,wind_speed_10m,wind_direction_10m,wind_gusts_10m&wind_speed_unit=kmh")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                try {
                    val current = JSONObject(conn.inputStream.bufferedReader().readText()).getJSONObject("current")
                    speedKmh = current.getDouble("wind_speed_10m")
                    fromDeg = current.getDouble("wind_direction_10m")
                    gustKmh = current.optDouble("wind_gusts_10m").takeIf { !it.isNaN() }
                    temperatureC = current.optDouble("temperature_2m").takeIf { !it.isNaN() }
                    fetchedAt = SystemClock.elapsedRealtime()
                    lastError = null
                    Hub.log("Vent : ${speedKmh?.toInt()} km/h venant de ${fromDeg?.toInt()}°")
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                lastError = e.message
                Hub.log("Vent indisponible : ${e.message}")
                fetchedAt = SystemClock.elapsedRealtime() - 8 * 60_000 // nouvel essai dans 2 min
            } finally {
                fetching = false
                Hub.notifyData()
            }
        }
    }

    /** Angle du vent par rapport au cycliste : 0 = de face, 90 = de droite, 180 = de dos. */
    fun relativeDeg(): Double? {
        val from = fromDeg ?: return null
        val heading = headingDeg ?: return null
        return ((from - heading) % 360 + 360) % 360
    }

    /** Composante de face (positive) ou de dos (négative), en km/h. */
    fun headwind(): Double? {
        val s = speedKmh ?: return null
        val rel = relativeDeg() ?: return null
        return s * cos(Math.toRadians(rel))
    }

    /** Vent ressenti par le cycliste : vent réel + vent dû à sa vitesse. */
    fun apparent(riderKmh: Double): Double? {
        val s = speedKmh ?: return null
        val rel = relativeDeg() ?: return null
        val along = riderKmh + s * cos(Math.toRadians(rel))
        val across = s * sin(Math.toRadians(rel))
        return sqrt(along * along + across * across)
    }

    fun sideLabel(): String? {
        val rel = relativeDeg() ?: return null
        val a = if (rel > 180) 360 - rel else rel
        return when {
            a < 30 -> "face"
            a < 70 -> "3/4 face"
            a < 110 -> "côté"
            a < 150 -> "3/4 dos"
            else -> "dos"
        }
    }
}
