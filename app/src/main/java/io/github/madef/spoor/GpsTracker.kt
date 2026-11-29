package io.github.madef.spoor

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper

/**
 * GPS à 1 Hz par LocationManager (puce GNSS directe, sans services Google) :
 * vitesse, distance, temps en mouvement, dénivelé positif.
 */
@SuppressLint("MissingPermission")
class GpsTracker(context: Context, private val onFix: (Location) -> Unit = {}) : LocationListener {
    private val lm = context.getSystemService(LocationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var last: Location? = null
    private var refAltitude: Double? = null

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
            Hub.satsUsed = used
            Hub.satsVisible = status.satelliteCount
        }
    }

    fun start(): Boolean {
        val manager = lm ?: return false
        return try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            manager.registerGnssStatusCallback(gnssCallback, handler)
            Hub.gpsEnabled = true
            Hub.log("GPS démarré (1 Hz)")
            true
        } catch (e: Exception) {
            Hub.log("GPS indisponible : ${e.message}")
            false
        }
    }

    fun stop() {
        try {
            lm?.removeUpdates(this)
            lm?.unregisterGnssStatusCallback(gnssCallback)
        } catch (_: Exception) {
        }
        Hub.gpsEnabled = false
    }

    override fun onLocationChanged(loc: Location) {
        Hub.gpsFixAt = android.os.SystemClock.elapsedRealtime()
        Hub.gpsAccuracyM = loc.accuracy
        val kmh = if (loc.hasSpeed()) loc.speed * 3.6 else 0.0
        Hub.gpsSpeed.update(kmh)

        val prev = last
        if (loc.accuracy <= 25f) {
            if (prev != null) {
                val dtMs = (loc.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1_000_000
                // En mouvement au-dessus de 3 km/h (la vitesse Doppler est fiable, la position moins).
                if (kmh >= 3.0 && dtMs in 1..10_000) {
                    Hub.distanceM += prev.distanceTo(loc)
                    Hub.movingMs += dtMs
                }
            }
            last = loc
            // Dénivelé compté seulement en roulant : à l'arrêt, l'altitude GPS dérive.
            val alt = Hub.baroAltitude ?: if (loc.hasAltitude()) loc.altitude else null
            if (alt != null && kmh >= 3.0) updateElevation(alt)
            onFix(loc)
        }
        Hub.notifyData()
    }

    /** Dénivelé positif avec une hystérésis de 4 m pour filtrer le bruit de l'altitude GPS. */
    private fun updateElevation(alt: Double) {
        val ref = refAltitude
        if (ref == null) {
            refAltitude = alt
        } else if (alt > ref + 4) {
            Hub.elevationGainM += alt - ref
            refAltitude = alt
        } else if (alt < ref - 4) {
            refAltitude = alt
        }
    }

    @Deprecated("Requis sur Android 12")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) { Hub.log("GPS activé") }
    override fun onProviderDisabled(provider: String) { Hub.log("GPS désactivé dans les réglages Android") }
}
